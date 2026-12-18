package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.OutboxEventView;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.OutboxConflictException;
import io.specferry.apps.server.service.OutboxEventNotFoundException;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.SubjectType;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * outbox 运维入口（P1-02 / 09-B06）：按项目查询积压/失败事件，并支持重放 FAILED 事件。
 *
 * <p>仅具备项目 {@code audit.read} 的主体可访问；重放会重置 attempt/wait_attempt 并清空租约与
 * 错误摘要，随后由正常投递器重新派发。重放动作写审计（不含事件 payload）。
 */
@RestController
public class OutboxAdminController {

    public static final String PATH = "/api/v1/projects/{projectId}/outbox";
    public static final String PATH_RETRY = PATH + "/{eventId}/retry";

    private static final Set<String> STATES =
            Set.of("PENDING", "LEASED", "DISPATCHED", "OBSERVED", "FAILED");
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private static final String SELECT_EVENTS =
            "SELECT event_id, project_id, line_id, rev, type, state, attempt, wait_attempt,"
                    + " next_try, lease_until, handler_name, last_error"
                    + " FROM outbox WHERE project_id = ? ORDER BY rev DESC, event_id ASC LIMIT ?";
    private static final String SELECT_EVENTS_BY_STATE =
            "SELECT event_id, project_id, line_id, rev, type, state, attempt, wait_attempt,"
                    + " next_try, lease_until, handler_name, last_error"
                    + " FROM outbox WHERE project_id = ? AND state = ? ORDER BY rev DESC, event_id ASC LIMIT ?";
    private static final String SELECT_EVENT =
            "SELECT event_id, project_id, line_id, rev, type, state, attempt, wait_attempt,"
                    + " next_try, lease_until, handler_name, last_error"
                    + " FROM outbox WHERE project_id = ? AND event_id = ?";
    private static final String RETRY_EVENT =
            "UPDATE outbox SET state = 'PENDING', next_try = ?, lease_until = NULL, lease_token = NULL,"
                    + " wait_attempt = 0, attempt = 0, handler_name = NULL, last_error = NULL"
                    + " WHERE project_id = ? AND event_id = ? AND state = 'FAILED'";
    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    private final ObjectProvider<JdbcTemplate> jdbcProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<AuditSink> auditSinkProvider;

    public OutboxAdminController(ObjectProvider<JdbcTemplate> jdbcProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<AuditSink> auditSinkProvider) {
        this.jdbcProvider = jdbcProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.auditSinkProvider = auditSinkProvider;
    }

    @GetMapping(PATH)
    public List<OutboxEventView> list(
            @PathVariable String projectId,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            Authentication authentication) {
        ObjectId project = parseProject(projectId);
        authorize(project, authentication);
        String normalizedState = null;
        if (state != null && !state.isBlank()) {
            normalizedState = state.trim().toUpperCase(java.util.Locale.ROOT);
            if (!STATES.contains(normalizedState)) {
                throw new ChangeValidationException("state", "不支持的 outbox 状态: " + state);
            }
        }
        int effectiveLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        JdbcTemplate jdbc = jdbc();
        List<OutboxEventView> rows = normalizedState == null
                ? jdbc.query(SELECT_EVENTS, OutboxAdminController::mapEvent,
                        project.toBytes(), effectiveLimit)
                : jdbc.query(SELECT_EVENTS_BY_STATE, OutboxAdminController::mapEvent,
                        project.toBytes(), normalizedState, effectiveLimit);
        return List.copyOf(rows);
    }

    @PostMapping(PATH_RETRY)
    public OutboxEventView retry(
            @PathVariable String projectId,
            @PathVariable String eventId,
            Authentication authentication) {
        ObjectId project = parseProject(projectId);
        ObjectId event = parseEvent(eventId);
        ObjectId actorId = authorize(project, authentication);
        JdbcTemplate jdbc = jdbc();
        OutboxEventView current = findEvent(jdbc, project, event)
                .orElseThrow(() -> new OutboxEventNotFoundException("outbox 事件不存在: " + event.value()));
        if (!"FAILED".equals(current.state())) {
            throw new OutboxConflictException("只允许重放 FAILED 状态的 outbox 事件，当前状态: " + current.state());
        }
        int updated = jdbc.update(RETRY_EVENT, LocalDateTime.now(ZoneOffset.UTC),
                project.toBytes(), event.toBytes());
        if (updated != 1) {
            throw new OutboxConflictException("outbox 事件状态已变化，无法重放: " + event.value());
        }
        OutboxEventView after = findEvent(jdbc, project, event)
                .orElseThrow(() -> new OutboxEventNotFoundException("outbox 事件不存在: " + event.value()));
        recordAudit(project, actorId, event);
        return after;
    }

    private ObjectId authorize(ObjectId project, Authentication authentication) {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (directory == null || guard == null) {
            throw new IllegalStateException("身份/权限组件未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        ObjectId actorId = directory.requireByUsername(authentication.getName()).userId();
        guard.authorize(project, actorId, Action.AUDIT_READ);
        return actorId;
    }

    private void recordAudit(ObjectId project, ObjectId actorId, ObjectId eventId) {
        AuditSink sink = auditSinkProvider.getIfAvailable();
        JdbcTemplate jdbc = jdbcProvider.getIfAvailable();
        if (sink == null || jdbc == null) {
            return;
        }
        List<ObjectId> workspaces = jdbc.query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> ObjectId.fromBytes(rs.getBytes("workspace_id")), project.toBytes());
        if (workspaces.isEmpty()) {
            return;
        }
        sink.append(new AuditEvent(UUID.randomUUID(), workspaces.get(0), project, SubjectType.USER, actorId,
                "outbox.retry", "outbox", eventId, Effect.ALLOW, "OUTBOX_RETRY",
                MDC.get(TraceIdFilter.MDC_KEY), null, null, Instant.now()));
    }

    private static java.util.Optional<OutboxEventView> findEvent(JdbcTemplate jdbc, ObjectId project, ObjectId event) {
        List<OutboxEventView> rows = jdbc.query(SELECT_EVENT, OutboxAdminController::mapEvent,
                project.toBytes(), event.toBytes());
        return rows.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(rows.get(0));
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate jdbc = jdbcProvider.getIfAvailable();
        if (jdbc == null) {
            throw new IllegalStateException("JdbcTemplate 未装配（需要 MySQL 适配器）");
        }
        return jdbc;
    }

    private static ObjectId parseProject(String value) {
        try {
            return ObjectId.of(value);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException("projectId", "必须是规范形式的 UUID v4");
        }
    }

    private static ObjectId parseEvent(String value) {
        try {
            return ObjectId.of(value);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException("eventId", "必须是规范形式的 UUID v4");
        }
    }

    private static OutboxEventView mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxEventView(
                ObjectId.fromBytes(rs.getBytes("event_id")).value(),
                ObjectId.fromBytes(rs.getBytes("project_id")).value(),
                ObjectId.fromBytes(rs.getBytes("line_id")).value(),
                rs.getLong("rev"),
                rs.getString("type"),
                rs.getString("state"),
                rs.getInt("attempt"),
                rs.getInt("wait_attempt"),
                instantOf(rs.getObject("next_try", LocalDateTime.class)),
                instantOf(rs.getObject("lease_until", LocalDateTime.class)),
                rs.getString("handler_name"),
                rs.getString("last_error"));
    }

    private static Instant instantOf(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
