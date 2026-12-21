package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.api.dto.EffectivePermissionsResponse;
import io.specferry.apps.server.api.dto.MemberGrantRequestDto;
import io.specferry.apps.server.api.dto.MemberRemovalResponse;
import io.specferry.apps.server.api.dto.MemberRoleAssignment;
import io.specferry.apps.server.api.dto.MemberUpdateRequestDto;
import io.specferry.apps.server.api.dto.PermissionGrant;
import io.specferry.apps.server.api.dto.ProjectMemberView;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.AuthSessionRegistry;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LastAdminProtectedException;
import io.specferry.apps.server.service.MemberManagementService;
import io.specferry.apps.server.service.MemberNotFoundException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * 项目成员与角色绑定管理实现（P1-04）。
 *
 * <p>授权：成员列表/授权/调整/移除要求 {@code member.manage}；有效权限解释允许本人或具备
 * {@code member.manage} 的主体查询。绑定变更在单事务内完成「删除旧 project 作用域绑定 → 插入新绑定
 * → 最后一个管理员保护校验」，事务提交后再撤销受影响用户会话并写审计（先变更后审计，变更失败
 * 不会留下成功审计）。
 *
 * <p>最后一个管理员保护：删除/降级后若项目（workspace 作用域或本项目 project 作用域）失去最后一个
 * 拥有 {@code admin} 角色或 {@code member.manage} 的有效绑定（且操作前存在），抛
 * {@link LastAdminProtectedException}（409 LAST_ADMIN_PROTECTED）并回滚事务。移除成员只删除
 * project 作用域绑定，不触碰 workspace 作用域与其他项目的绑定；目标仅持有 workspace 作用域 admin
 * 时移除不会使其失去管理权限，保护逻辑不会误拒。
 *
 * <p>会话撤销：移除项目绑定统一撤销目标用户会话；角色调整/授予仅在有效权限集合发生收缩
 * （降级）时撤销会话，升级不打断已有会话。
 */
@Service
public class MemberManagementServiceImpl implements MemberManagementService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_USER_ID = "userId";
    private static final String FIELD_USERNAME = "username";
    private static final String FIELD_ROLE_CODE = "roleCode";
    private static final String FIELD_ACTION = "action";
    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final String STATE_ACTIVE = "ACTIVE";

    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    private static final String SELECT_WORKSPACE_MEMBERS =
            "SELECT u.id AS user_id, u.display_name, u.state AS user_state, wm.state AS member_state,"
                    + " (SELECT i.subject FROM identity i WHERE i.user_id = u.id AND i.issuer = ? LIMIT 1) AS username"
                    + " FROM workspace_member wm"
                    + " JOIN user_account u ON u.id = wm.user_id"
                    + " WHERE wm.workspace_id = ?"
                    + " ORDER BY u.display_name ASC, u.id ASC";

    /** 成员在 workspace 作用域（本空间）与 project 作用域（本项目）的生效角色绑定。 */
    private static final String SELECT_MEMBER_BINDINGS =
            "SELECT rb.subject_id, r.code AS role_code, rb.scope_type, rb.scope_id, rb.expires_at"
                    + " FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user'"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)"
                    + " ORDER BY rb.subject_id, r.code ASC, rb.scope_type ASC";

    /** 成员有效权限汇总（要求空间 ACTIVE 成员，口径与 PolicyProvider 一致）。 */
    private static final String SELECT_MEMBER_PERMISSIONS =
            "SELECT DISTINCT rb.subject_id, ra.action"
                    + " FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id"
                    + " JOIN workspace_member wm ON wm.workspace_id = rb.workspace_id"
                    + " AND wm.user_id = rb.subject_id AND wm.state = 'ACTIVE'"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user'"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)"
                    + " ORDER BY rb.subject_id, ra.action ASC";

    private static final String SELECT_USER_BY_USERNAME =
            "SELECT u.id, u.display_name, u.state, i.subject AS username"
                    + " FROM identity i JOIN user_account u ON u.id = i.user_id"
                    + " WHERE i.issuer = ? AND i.subject = ?";

    private static final String SELECT_USER_BY_ID =
            "SELECT u.id, u.display_name, u.state,"
                    + " (SELECT i.subject FROM identity i WHERE i.user_id = u.id AND i.issuer = ? LIMIT 1) AS username"
                    + " FROM user_account u WHERE u.id = ?";

    private static final String SELECT_ROLE_BY_CODE =
            "SELECT id, code FROM role WHERE workspace_id = ? AND code = ?";

    private static final String INSERT_OR_ACTIVATE_MEMBER =
            "INSERT INTO workspace_member(workspace_id, user_id, state, joined_at) VALUES (?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE state = VALUES(state)";

    private static final String SELECT_MEMBER_STATE =
            "SELECT state FROM workspace_member WHERE workspace_id = ? AND user_id = ?";

    private static final String DELETE_PROJECT_BINDINGS =
            "DELETE FROM role_binding WHERE workspace_id = ? AND subject_type = ? AND subject_id = ?"
                    + " AND scope_type = ? AND scope_id = ?";

    private static final String INSERT_PROJECT_BINDING =
            "INSERT INTO role_binding(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE expires_at = VALUES(expires_at)";

    private static final String COUNT_PROJECT_BINDINGS =
            "SELECT COUNT(*) FROM role_binding WHERE workspace_id = ? AND subject_type = ? AND subject_id = ?"
                    + " AND scope_type = ? AND scope_id = ?";

    /** 项目/空间管理权限持有者数量：workspace 作用域或本项目 project 作用域，未过期且为 ACTIVE 成员。 */
    private static final String COUNT_MANAGERS =
            "SELECT COUNT(DISTINCT rb.subject_id) FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN workspace_member wm ON wm.workspace_id = rb.workspace_id"
                    + " AND wm.user_id = rb.subject_id AND wm.state = 'ACTIVE'"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user'"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)"
                    + " AND (r.code = 'admin' OR EXISTS (SELECT 1 FROM role_action ra"
                    + " WHERE ra.role_id = rb.role_id AND ra.action = 'member.manage'))";

    /** 单用户有效权限动作（与 SELECT_MEMBER_PERMISSIONS 同口径）。 */
    private static final String SELECT_USER_ACTIONS =
            "SELECT DISTINCT ra.action FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id"
                    + " JOIN workspace_member wm ON wm.workspace_id = rb.workspace_id"
                    + " AND wm.user_id = rb.subject_id AND wm.state = 'ACTIVE'"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)";

    /** 单用户有效权限来源（动作 + 角色 + 作用域）；条件部分单独抽出便于按 action 追加过滤。 */
    private static final String SELECT_USER_GRANTS_BASE =
            "SELECT ra.action, r.id AS role_id, r.code AS role_code, rb.scope_type, rb.scope_id, rb.expires_at"
                    + " FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id"
                    + " JOIN workspace_member wm ON wm.workspace_id = rb.workspace_id"
                    + " AND wm.user_id = rb.subject_id AND wm.state = 'ACTIVE'"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)";

    private static final String SELECT_USER_GRANTS_ORDER =
            " ORDER BY ra.action ASC, r.code ASC, rb.scope_type ASC";

    private static final String SELECT_USER_GRANTS = SELECT_USER_GRANTS_BASE + SELECT_USER_GRANTS_ORDER;

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<AuditSink> auditSinkProvider;
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;
    private final ObjectProvider<AuthSessionRegistry> sessionRegistryProvider;

    // docs/24 §4.2：平台管理员可以管理任何项目的成员授权（管理面放行，数据面不经过这里）。
    private final ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> instanceAdminGuardProvider;

    public MemberManagementServiceImpl(ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<AuditSink> auditSinkProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectProvider<AuthSessionRegistry> sessionRegistryProvider,
            ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> instanceAdminGuardProvider) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.auditSinkProvider = auditSinkProvider;
        this.transactionManagerProvider = transactionManagerProvider;
        this.sessionRegistryProvider = sessionRegistryProvider;
        this.instanceAdminGuardProvider = instanceAdminGuardProvider;
    }

    @Override
    public List<GrantableRole> listRoles(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        authorizeMemberManage(project, requireActor(principalName));
        ObjectId workspaceId = requireProjectWorkspace(project);
        Map<String, List<String>> roles = new java.util.LinkedHashMap<>();
        jdbc().query("SELECT r.code, ra.action FROM role r LEFT JOIN role_action ra ON ra.role_id = r.id"
                + " WHERE r.workspace_id = ? ORDER BY r.code, ra.action", rs -> {
            List<String> actions = roles.computeIfAbsent(rs.getString("code"), ignored -> new ArrayList<>());
            String action = rs.getString("action");
            if (action != null) actions.add(action);
        }, workspaceId.toBytes());
        return roles.entrySet().stream()
                .map(entry -> new GrantableRole(entry.getKey(), List.copyOf(entry.getValue()))).toList();
    }

    @Override
    public List<ProjectMemberView> listMembers(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeMemberManage(project, actorId);
        ObjectId workspaceId = requireProjectWorkspace(project);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        List<MemberRow> memberRows = jdbc().query(SELECT_WORKSPACE_MEMBERS, (rs, rowNum) -> new MemberRow(
                ObjectId.fromBytes(rs.getBytes("user_id")),
                rs.getString("username"),
                rs.getString("display_name"),
                rs.getString("user_state"),
                rs.getString("member_state")), AuthSchema.ISSUER_LOCAL, workspaceId.toBytes());

        Map<ObjectId, List<MemberRoleAssignment>> rolesByUser = new HashMap<>();
        jdbc().query(SELECT_MEMBER_BINDINGS, rs -> {
            ObjectId userId = ObjectId.fromBytes(rs.getBytes("subject_id"));
            rolesByUser.computeIfAbsent(userId, key -> new ArrayList<>()).add(new MemberRoleAssignment(
                    rs.getString("role_code"),
                    rs.getString("scope_type"),
                    ObjectId.fromBytes(rs.getBytes("scope_id")).value(),
                    toInstant(rs.getObject("expires_at", LocalDateTime.class))));
        }, workspaceId.toBytes(), workspaceId.toBytes(), project.toBytes(), now);

        Map<ObjectId, List<String>> permissionsByUser = new HashMap<>();
        jdbc().query(SELECT_MEMBER_PERMISSIONS, rs -> {
            ObjectId userId = ObjectId.fromBytes(rs.getBytes("subject_id"));
            permissionsByUser.computeIfAbsent(userId, key -> new ArrayList<>()).add(rs.getString("action"));
        }, workspaceId.toBytes(), workspaceId.toBytes(), project.toBytes(), now);

        List<ProjectMemberView> members = new ArrayList<>(memberRows.size());
        for (MemberRow member : memberRows) {
            boolean active = STATE_ACTIVE.equals(member.userState()) && STATE_ACTIVE.equals(member.memberState());
            List<MemberRoleAssignment> roles = rolesByUser.getOrDefault(member.userId(), List.of());
            List<String> permissions = active ? permissionsByUser.getOrDefault(member.userId(), List.of()) : List.of();
            members.add(new ProjectMemberView(member.userId().value(), member.username(), member.displayName(),
                    member.userState(), roles, permissions));
        }
        return List.copyOf(members);
    }

    @Override
    public ProjectMemberView grantMember(String projectId, MemberGrantRequestDto request, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeMemberManage(project, actorId);
        ObjectId workspaceId = requireProjectWorkspace(project);
        String username = requireText(request == null ? null : request.username(), FIELD_USERNAME);
        String roleCode = requireText(request == null ? null : request.roleCode(), FIELD_ROLE_CODE);

        TargetUser target = requireUserByUsername(username);
        if (!STATE_ACTIVE.equals(target.state())) {
            throw new ChangeValidationException(FIELD_USERNAME, "目标用户已停用");
        }
        RoleRow role = requireRole(workspaceId, roleCode);
        LocalDateTime expiresAt = toUtc(request == null ? null : request.expiresAt());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        MemberChangeOutcome outcome = inTransaction(() -> {
            // 确保目标用户是空间 ACTIVE 成员（不存在则插入，存在则恢复 ACTIVE）
            jdbc().update(INSERT_OR_ACTIVATE_MEMBER, workspaceId.toBytes(), target.userId().toBytes(),
                    STATE_ACTIVE, now);
            boolean hadManager = countManagers(workspaceId, project, now) > 0;
            Set<String> beforeActions = effectiveActionCodes(workspaceId, project, target.userId(), now);
            // role_binding 主键包含 role_id：调整角色需先删旧 project 作用域绑定再插新绑定（同事务）
            jdbc().update(DELETE_PROJECT_BINDINGS, workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER,
                    target.userId().toBytes(), AuthSchema.SCOPE_TYPE_PROJECT, project.toBytes());
            insertProjectBinding(workspaceId, target.userId(), project, role.id(), expiresAt);
            if (hadManager && countManagers(workspaceId, project, now) == 0) {
                throw new LastAdminProtectedException("不能移除或降级项目/空间最后一个拥有管理权限的成员");
            }
            Set<String> afterActions = effectiveActionCodes(workspaceId, project, target.userId(), now);
            return new MemberChangeOutcome(!afterActions.containsAll(beforeActions));
        });

        if (outcome.revokeSessions()) {
            revokeUserSessions(target.userId());
        }
        ManagementAudit.record(auditSinkProvider, workspaceId, project, actorId,
                ManagementAudit.ACTION_MEMBER_GRANT, ManagementAudit.RESOURCE_MEMBER, target.userId(),
                "MEMBER_GRANTED");
        return buildMemberView(workspaceId, project, target.userId());
    }

    @Override
    public ProjectMemberView updateMember(String projectId, String userId, MemberUpdateRequestDto request,
            String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId targetUserId = parseObjectId(userId, FIELD_USER_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeMemberManage(project, actorId);
        ObjectId workspaceId = requireProjectWorkspace(project);
        String roleCode = requireText(request == null ? null : request.roleCode(), FIELD_ROLE_CODE);

        TargetUser target = findUserById(targetUserId);
        if (target == null) {
            throw new MemberNotFoundException("成员不存在");
        }
        if (!STATE_ACTIVE.equals(target.state())) {
            throw new ChangeValidationException(FIELD_USER_ID, "目标用户已停用");
        }
        if (!isActiveWorkspaceMember(workspaceId, targetUserId)) {
            throw new ChangeValidationException(FIELD_USER_ID, "目标用户不是空间有效成员");
        }
        RoleRow role = requireRole(workspaceId, roleCode);
        LocalDateTime expiresAt = toUtc(request == null ? null : request.expiresAt());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        MemberChangeOutcome outcome = inTransaction(() -> {
            boolean hadManager = countManagers(workspaceId, project, now) > 0;
            Set<String> beforeActions = effectiveActionCodes(workspaceId, project, targetUserId, now);
            jdbc().update(DELETE_PROJECT_BINDINGS, workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER,
                    targetUserId.toBytes(), AuthSchema.SCOPE_TYPE_PROJECT, project.toBytes());
            insertProjectBinding(workspaceId, targetUserId, project, role.id(), expiresAt);
            if (hadManager && countManagers(workspaceId, project, now) == 0) {
                throw new LastAdminProtectedException("不能移除或降级项目/空间最后一个拥有管理权限的成员");
            }
            Set<String> afterActions = effectiveActionCodes(workspaceId, project, targetUserId, now);
            return new MemberChangeOutcome(!afterActions.containsAll(beforeActions));
        });

        if (outcome.revokeSessions()) {
            revokeUserSessions(targetUserId);
        }
        ManagementAudit.record(auditSinkProvider, workspaceId, project, actorId,
                ManagementAudit.ACTION_MEMBER_ROLE_CHANGE, ManagementAudit.RESOURCE_MEMBER, targetUserId,
                "MEMBER_ROLE_CHANGED");
        return buildMemberView(workspaceId, project, targetUserId);
    }

    @Override
    public MemberRemovalResponse removeMember(String projectId, String userId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId targetUserId = parseObjectId(userId, FIELD_USER_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeMemberManage(project, actorId);
        ObjectId workspaceId = requireProjectWorkspace(project);

        if (findUserById(targetUserId) == null) {
            throw new MemberNotFoundException("成员不存在");
        }
        Long bindingCount = jdbc().queryForObject(COUNT_PROJECT_BINDINGS, Long.class,
                workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER, targetUserId.toBytes(),
                AuthSchema.SCOPE_TYPE_PROJECT, project.toBytes());
        if (bindingCount == null || bindingCount == 0) {
            // 目标只有 workspace 作用域绑定（或本无项目绑定）：只删 project 绑定的语义下无事发生，幂等返回
            return new MemberRemovalResponse(project.value(), targetUserId.value(), false);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        inTransaction(() -> {
            boolean hadManager = countManagers(workspaceId, project, now) > 0;
            // 只删除本项目 project 作用域绑定，不触碰 workspace 作用域与其他项目权限
            jdbc().update(DELETE_PROJECT_BINDINGS, workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER,
                    targetUserId.toBytes(), AuthSchema.SCOPE_TYPE_PROJECT, project.toBytes());
            if (hadManager && countManagers(workspaceId, project, now) == 0) {
                throw new LastAdminProtectedException("不能移除项目/空间最后一个拥有管理权限的成员");
            }
            return null;
        });

        // 移除项目绑定后统一撤销会话，保证已有会话行为一致（新请求按实时策略重新判定）
        revokeUserSessions(targetUserId);
        ManagementAudit.record(auditSinkProvider, workspaceId, project, actorId,
                ManagementAudit.ACTION_MEMBER_REMOVE, ManagementAudit.RESOURCE_MEMBER, targetUserId,
                "MEMBER_REMOVED");
        return new MemberRemovalResponse(project.value(), targetUserId.value(), true);
    }

    @Override
    public EffectivePermissionsResponse effectivePermissions(String projectId, String userId, String actionCode,
            String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId targetUserId = parseObjectId(userId, FIELD_USER_ID);
        ObjectId actorId = requireActor(principalName);
        ObjectId workspaceId = findProjectWorkspace(project);
        if (workspaceId == null) {
            if (!actorId.equals(targetUserId)) {
                authorizeMemberManage(project, actorId);
            }
            throw new AccessDeniedException("项目不存在或未登记");
        }
        // 允许本人查看自己的有效权限；查看他人要求 member.manage
        if (!actorId.equals(targetUserId)) {
            authorizeMemberManage(project, actorId);
        }
        String actionFilter = null;
        if (actionCode != null && !actionCode.isBlank()) {
            try {
                actionFilter = Action.fromCode(actionCode.trim()).code();
            } catch (IllegalArgumentException e) {
                throw new ChangeValidationException(FIELD_ACTION, "未登记的权限码: " + actionCode);
            }
        }
        TargetUser target = findUserById(targetUserId);
        if (target == null) {
            throw new MemberNotFoundException("成员不存在");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Set<String> actionSet = new LinkedHashSet<>();
        List<PermissionGrant> grants = new ArrayList<>();
        if (isActiveWorkspaceMember(workspaceId, targetUserId)) {
            String sql = actionFilter == null ? SELECT_USER_GRANTS
                    : SELECT_USER_GRANTS_BASE + " AND ra.action = ?" + SELECT_USER_GRANTS_ORDER;
            Object[] params = actionFilter == null
                    ? new Object[] {workspaceId.toBytes(), targetUserId.toBytes(), workspaceId.toBytes(),
                            project.toBytes(), now}
                    : new Object[] {workspaceId.toBytes(), targetUserId.toBytes(), workspaceId.toBytes(),
                            project.toBytes(), now, actionFilter};
            jdbc().query(sql, rs -> {
                String action = rs.getString("action");
                actionSet.add(action);
                grants.add(new PermissionGrant(
                        action,
                        rs.getString("role_code"),
                        ObjectId.fromBytes(rs.getBytes("role_id")).value(),
                        rs.getString("scope_type"),
                        ObjectId.fromBytes(rs.getBytes("scope_id")).value(),
                        toInstant(rs.getObject("expires_at", LocalDateTime.class))));
            }, params);
        }
        return new EffectivePermissionsResponse(project.value(), targetUserId.value(), target.username(),
                target.displayName(), target.state(), List.copyOf(actionSet), grants);
    }

    // ------------------------------------------------------------------
    // 内部辅助
    // ------------------------------------------------------------------

    private ProjectMemberView buildMemberView(ObjectId workspaceId, ObjectId project, ObjectId userId) {
        TargetUser user = findUserById(userId);
        if (user == null) {
            throw new MemberNotFoundException("成员不存在");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        boolean activeMember = isActiveWorkspaceMember(workspaceId, userId);
        List<MemberRoleAssignment> roles = new ArrayList<>();
        jdbc().query(SELECT_MEMBER_BINDINGS, rs -> {
            if (!userId.equals(ObjectId.fromBytes(rs.getBytes("subject_id")))) {
                return;
            }
            roles.add(new MemberRoleAssignment(
                    rs.getString("role_code"),
                    rs.getString("scope_type"),
                    ObjectId.fromBytes(rs.getBytes("scope_id")).value(),
                    toInstant(rs.getObject("expires_at", LocalDateTime.class))));
        }, workspaceId.toBytes(), workspaceId.toBytes(), project.toBytes(), now);
        List<String> permissions = activeMember
                ? List.copyOf(effectiveActionCodes(workspaceId, project, userId, now))
                : List.of();
        return new ProjectMemberView(userId.value(), user.username(), user.displayName(), user.state(),
                roles, permissions);
    }

    private Set<String> effectiveActionCodes(ObjectId workspaceId, ObjectId project, ObjectId userId,
            LocalDateTime now) {
        Set<String> actions = new TreeSet<>(jdbc().queryForList(SELECT_USER_ACTIONS, String.class,
                workspaceId.toBytes(), userId.toBytes(), workspaceId.toBytes(), project.toBytes(), now));
        return actions;
    }

    private long countManagers(ObjectId workspaceId, ObjectId project, LocalDateTime now) {
        Long count = jdbc().queryForObject(COUNT_MANAGERS, Long.class,
                workspaceId.toBytes(), workspaceId.toBytes(), project.toBytes(), now);
        return count == null ? 0L : count;
    }

    private void insertProjectBinding(ObjectId workspaceId, ObjectId userId, ObjectId project, ObjectId roleId,
            LocalDateTime expiresAt) {
        jdbc().update(INSERT_PROJECT_BINDING, workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER,
                userId.toBytes(), AuthSchema.SCOPE_TYPE_PROJECT, project.toBytes(), roleId.toBytes(), expiresAt);
    }

    private void authorizeMemberManage(ObjectId project, ObjectId actorId) {
        io.specferry.apps.server.auth.InstanceAdminGuard instanceAdmin = instanceAdminGuardProvider.getIfAvailable();
        if (instanceAdmin != null && instanceAdmin.isAdmin(actorId)) {
            return;
        }
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.authorize(project, actorId, Action.MEMBER_MANAGE);
        }
    }

    private ObjectId requireProjectWorkspace(ObjectId project) {
        ObjectId workspaceId = findProjectWorkspace(project);
        if (workspaceId == null) {
            throw new AccessDeniedException("项目不存在或未登记");
        }
        return workspaceId;
    }

    private ObjectId findProjectWorkspace(ObjectId project) {
        List<byte[]> rows = jdbc().query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), project.toBytes());
        return rows.isEmpty() ? null : ObjectId.fromBytes(rows.get(0));
    }

    private TargetUser requireUserByUsername(String username) {
        List<TargetUser> rows = jdbc().query(SELECT_USER_BY_USERNAME, (rs, rowNum) -> new TargetUser(
                ObjectId.fromBytes(rs.getBytes("id")),
                rs.getString("username"),
                rs.getString("display_name"),
                rs.getString("state")), AuthSchema.ISSUER_LOCAL, username);
        if (rows.isEmpty()) {
            throw new ChangeValidationException(FIELD_USERNAME, "目标用户不存在，请核对登录名或联系实例管理员开通账号");
        }
        return rows.get(0);
    }

    private TargetUser findUserById(ObjectId userId) {
        List<TargetUser> rows = jdbc().query(SELECT_USER_BY_ID, (rs, rowNum) -> new TargetUser(
                ObjectId.fromBytes(rs.getBytes("id")),
                rs.getString("username"),
                rs.getString("display_name"),
                rs.getString("state")), AuthSchema.ISSUER_LOCAL, userId.toBytes());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private RoleRow requireRole(ObjectId workspaceId, String roleCode) {
        List<RoleRow> rows = jdbc().query(SELECT_ROLE_BY_CODE, (rs, rowNum) -> new RoleRow(
                ObjectId.fromBytes(rs.getBytes("id")), rs.getString("code")),
                workspaceId.toBytes(), roleCode);
        if (rows.isEmpty()) {
            throw new ChangeValidationException(FIELD_ROLE_CODE, "空间内不存在该角色: " + roleCode);
        }
        return rows.get(0);
    }

    private boolean isActiveWorkspaceMember(ObjectId workspaceId, ObjectId userId) {
        List<String> rows = jdbc().query(SELECT_MEMBER_STATE,
                (rs, rowNum) -> rs.getString("state"), workspaceId.toBytes(), userId.toBytes());
        return !rows.isEmpty() && STATE_ACTIVE.equals(rows.get(0));
    }

    private void revokeUserSessions(ObjectId userId) {
        AuthSessionRegistry registry = sessionRegistryProvider.getIfAvailable();
        if (registry != null) {
            registry.revokeUser(userId);
        }
    }

    private <T> T inTransaction(Supplier<T> action) {
        PlatformTransactionManager transactionManager = transactionManagerProvider.getIfAvailable();
        if (transactionManager == null) {
            return action.get();
        }
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }

    private ObjectId requireActor(String principalName) {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory.requireByUsername(principalName).userId();
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return jdbcTemplate;
    }

    private static ObjectId parseObjectId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ChangeValidationException(field, MESSAGE_NOT_UUID);
        }
        try {
            return ObjectId.of(value);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, MESSAGE_NOT_UUID);
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ChangeValidationException(field, field + " 不能为空");
        }
        return value.trim();
    }

    private static LocalDateTime toUtc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    /** 成员变更结果：是否需要撤销目标用户会话。 */
    private record MemberChangeOutcome(boolean revokeSessions) {
    }

    /** 空间成员列表行。 */
    private record MemberRow(ObjectId userId, String username, String displayName, String userState,
            String memberState) {
    }

    /** 用户信息（账号 + 本地登录名）。 */
    private record TargetUser(ObjectId userId, String username, String displayName, String state) {
    }

    /** 空间内角色。 */
    private record RoleRow(ObjectId id, String code) {
    }
}
