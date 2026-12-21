package io.specferry.apps.server.service;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.specferry.apps.server.api.dto.DocShareRequest;
import io.specferry.apps.server.api.dto.DocShareSnapshot;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.core.policy.Action;
import jakarta.validation.Validator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/** 令牌只授予单个静态快照的读取权。创建和撤销始终重新解析账号和项目权限。 */
@Service
public class DocShareService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(8).maxNameLength(64).maxStringLength(DocShareSnapshot.MAX_DESCRIPTION)
                            .maxNumberLength(10).maxTokenCount(3_000_000).build())
                    .build())
            .defaultSetterInfo(JsonSetter.Value.forContentNulls(Nulls.FAIL))
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            .build();

    private final ObjectProvider<JdbcTemplate> jdbc;
    private final ObjectProvider<UserDirectory> users;
    private final ObjectProvider<ProjectAccessGuard> guard;
    private final ObjectProvider<RevisionStore> revisions;
    private final Validator validator;

    public DocShareService(ObjectProvider<JdbcTemplate> jdbc, ObjectProvider<UserDirectory> users,
            ObjectProvider<ProjectAccessGuard> guard, ObjectProvider<RevisionStore> revisions, Validator validator) {
        this.jdbc = jdbc;
        this.users = users;
        this.guard = guard;
        this.revisions = revisions;
        this.validator = validator;
    }

    public record ShareCreated(String id, String token) {
    }

    public record ShareSummary(String id, String title, int documentCount, Instant createdAt, String creator,
            DocShareRequest.Source source, Instant expiresAt) {
    }

    public List<ShareSummary> list(String projectId, String principal, boolean all) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        if (all) authorizeManagement(project, actor);
        // MySQL 的 <=> 同时匹配本地项目的 NULL；管理列表不读取快照或令牌。
        return jdbc.getObject().query("""
                SELECT s.id, s.title, s.document_count, s.created_at, u.display_name, s.source_json, s.expires_at
                FROM doc_share s JOIN user_account u ON u.id=s.created_by
                WHERE (s.created_by = ? OR ?) AND s.project_id <=> ? ORDER BY s.created_at DESC, s.id DESC
                """, (rs, row) -> {
            LocalDateTime expiry = rs.getObject("expires_at", LocalDateTime.class);
            String source = rs.getString("source_json");
            try {
                return new ShareSummary(ObjectId.fromBytes(rs.getBytes("id")).value(), rs.getString("title"),
                        rs.getInt("document_count"), rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getString("display_name"), source == null ? null : JSON.readValue(source, DocShareRequest.Source.class),
                        expiry == null ? null : expiry.toInstant(ZoneOffset.UTC));
            } catch (IOException e) {
                throw new IllegalStateException("分享来源无效", e);
            }
        }, actor.toBytes(), all, project == null ? null : project.toBytes());
    }

    public ShareCreated create(String projectId, String principal, byte[] body) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        DocShareRequest request = validatedSnapshot(body);
        if (request.source() != null) validateSource(project, actor, request);
        DocShareSnapshot snapshot = request.publicSnapshot();
        ObjectId id = ObjectId.newId();
        byte[] data;
        String source;
        try {
            // 仅序列化已验证、已过滤的 DTO，绝不保存原始请求。
            data = JSON.writeValueAsBytes(snapshot);
            source = request.source() == null ? null : JSON.writeValueAsString(request.source());
        } catch (IOException e) {
            throw new IllegalStateException("序列化分享文档失败", e);
        }
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String insert = """
                INSERT INTO doc_share (id, token_hash, created_by, created_at, title, document_count, snapshot_json,
                    source_json, expires_at, project_id)
                SELECT ?, ?, ?, UTC_TIMESTAMP(6), ?, ?, ?, ?, TIMESTAMPADD(DAY, ?, UTC_TIMESTAMP(6)),
                """;
        var values = new java.util.ArrayList<>(java.util.Arrays.asList(id.toBytes(), hash(token), actor.toBytes(),
                snapshot.title(), snapshot.documents().size(), data, source, request.validDays()));
        if (project == null) {
            insert += " NULL";
        } else {
            insert += " id FROM project WHERE id = ? AND state = 'ACTIVE'";
            values.add(project.toBytes());
        }
        if (jdbc.getObject().update(insert, values.toArray()) == 0 && project != null) {
            throw new ProjectArchivedException("归档项目不能创建分享");
        }
        return new ShareCreated(id.value(), token);
    }

    public DocShareSnapshot read(String token) {
        byte[] snapshot = jdbc.getObject().query("""
                SELECT s.snapshot_json, s.project_id, s.created_by FROM doc_share s
                LEFT JOIN project p ON p.id = s.project_id
                JOIN user_account u ON u.id = s.created_by AND u.state = 'ACTIVE'
                WHERE s.token_hash = ? AND (s.project_id IS NULL OR p.state = 'ACTIVE')
                AND (s.expires_at IS NULL OR s.expires_at > UTC_TIMESTAMP(6))
                """, (rs, row) -> {
            byte[] project = rs.getBytes("project_id");
            if (project != null) {
                try {
                    ObjectId owner = ObjectId.fromBytes(rs.getBytes("created_by"));
                    guard.getObject().authorize(ObjectId.fromBytes(project), owner, Action.DOCS_PUBLISH);
                    guard.getObject().checkContractRead(ObjectId.fromBytes(project), owner);
                } catch (AccessDeniedException e) {
                    throw notFound();
                }
            }
            return rs.getBytes("snapshot_json");
        }, hash(token)).stream().findFirst().orElseThrow(DocShareService::notFound);
        try {
            return JSON.readValue(snapshot, DocShareSnapshot.class);
        } catch (IOException e) {
            throw notFound();
        }
    }

    public void revoke(String projectId, String principal, String id, boolean all) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        if (all) authorizeManagement(project, actor);
        if (!ObjectId.isCanonical(id)) {
            throw notFound();
        }
        int count = jdbc.getObject().update("DELETE FROM doc_share WHERE id = ? AND (created_by = ? OR ?) AND project_id <=> ?",
                ObjectId.of(id).toBytes(), actor.toBytes(), all, project == null ? null : project.toBytes());
        if (count == 0) {
            throw notFound();
        }
    }

    private ObjectId authorize(String projectId, ObjectId actor) {
        if ("local".equals(projectId)) {
            return null;
        }
        if (!ObjectId.isCanonical(projectId)) {
            throw new ChangeValidationException("projectId", "项目标识无效");
        }
        ObjectId project = ObjectId.of(projectId);
        guard.getObject().authorize(project, actor, Action.DOCS_PUBLISH);
        return project;
    }

    private void authorizeManagement(ObjectId project, ObjectId actor) {
        if (project == null) throw new AccessDeniedException("本地快照仅创建者可管理");
        guard.getObject().authorize(project, actor, Action.MEMBER_MANAGE);
    }

    private void validateSource(ObjectId project, ObjectId actor, DocShareRequest request) {
        var source = request.source();
        if (project == null || !ObjectId.isCanonical(source.lineId())
                || source.objectIds().size() != request.documents().size()
                || source.objectDigests().size() != source.objectIds().size()) {
            throw new ChangeValidationException("source", "分享来源与项目或选集不符");
        }
        guard.getObject().checkContractRead(project, actor);
        ObjectId line = ObjectId.of(source.lineId());
        RevisionStore store = revisions.getObject();
        if (store.rootAtRevision(project, line, source.rev()).isEmpty()
                || !Boolean.TRUE.equals(jdbc.getObject().queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM project_line WHERE project_id=? AND line_id=? AND archived_at IS NULL)
                        """, Boolean.class, project.toBytes(), line.toBytes()))) {
            throw new ChangeValidationException("source", "协作线或版本不可用");
        }
        var operations = new HashMap<String, StoredObject>();
        for (var object : store.loadAtRevision(project, line, source.rev())) {
            if (object.kind() == ObjectKind.OPERATION) operations.put(object.id().value(), object);
        }
        for (int i = 0; i < request.documents().size(); i++) {
            var operation = operations.remove(source.objectIds().get(i));
            if (operation == null) throw new ChangeValidationException("source", "接口不在所选版本或重复勾选");
            var doc = request.documents().get(i);
            var contract = operation.payload().path("contract");
            String path = contract.path("path").asText("").split("[?#]", 2)[0];
            String summary = operation.payload().path("manual").path("summary").asText("");
            String digest = ObjectDigest.full(IrObject.of(operation.kind(), operation.id(), operation.parentId(),
                    operation.orderKey(), operation.payload())).toHex();
            if (!digest.equals(source.objectDigests().get(i))
                    || !doc.name().equals(summary.isEmpty() ? path : summary)
                    || !doc.method().equalsIgnoreCase(contract.path("method").asText())
                    || !doc.path().equals(path)) {
                throw new ChangeValidationException("source", "分享的接口与保存版本不一致");
            }
        }
    }

    private DocShareRequest validatedSnapshot(byte[] body) {
        try {
            DocShareRequest snapshot = JSON.readValue(body, DocShareRequest.class);
            if (snapshot == null) {
                throw new ChangeValidationException("documents", "缺少分享文档");
            }
            var errors = validator.validate(snapshot);
            if (!errors.isEmpty()) {
                var error = errors.iterator().next();
                throw new ChangeValidationException(error.getPropertyPath().toString(), error.getMessage());
            }
            return snapshot;
        } catch (IOException e) {
            throw new ChangeValidationException("documents", "分享文档格式无效或包含未允许的字段");
        }
    }

    private static byte[] hash(String token) {
        if (!TOKEN.matcher(token).matches()) {
            throw notFound();
        }
        return Sha256Digest.of(token.getBytes(StandardCharsets.US_ASCII)).bytes();
    }

    private static DocContentNotFoundException notFound() {
        return new DocContentNotFoundException("分享不存在或已撤销");
    }
}
