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
import io.specferry.apps.server.api.dto.DocShareSnapshot;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.policy.Action;
import jakarta.validation.Validator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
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
    private final Validator validator;

    public DocShareService(ObjectProvider<JdbcTemplate> jdbc, ObjectProvider<UserDirectory> users,
            ObjectProvider<ProjectAccessGuard> guard, Validator validator) {
        this.jdbc = jdbc;
        this.users = users;
        this.guard = guard;
        this.validator = validator;
    }

    public record ShareCreated(String id, String token) {
    }

    public record ShareSummary(String id, String title, int documentCount, Instant createdAt) {
    }

    public List<ShareSummary> list(String projectId, String principal) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        // MySQL 的 <=> 同时匹配本地项目的 NULL；管理列表不读取快照或令牌。
        return jdbc.getObject().query("""
                SELECT id, title, document_count, created_at FROM doc_share
                WHERE created_by = ? AND project_id <=> ? ORDER BY created_at DESC, id DESC
                """, (rs, row) -> new ShareSummary(ObjectId.fromBytes(rs.getBytes("id")).value(),
                rs.getString("title"), rs.getInt("document_count"),
                rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                actor.toBytes(), project == null ? null : project.toBytes());
    }

    public ShareCreated create(String projectId, String principal, byte[] body) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        DocShareSnapshot snapshot = validatedSnapshot(body);
        ObjectId id = ObjectId.newId();
        byte[] data;
        try {
            // 仅序列化已验证、已过滤的 DTO，绝不保存原始请求。
            data = JSON.writeValueAsBytes(snapshot);
        } catch (IOException e) {
            throw new IllegalStateException("序列化分享文档失败", e);
        }
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        if (project == null) {
            jdbc.getObject().update("""
                    INSERT INTO doc_share (id, token_hash, project_id, created_by, created_at, title, document_count, snapshot_json)
                    VALUES (?, ?, NULL, ?, UTC_TIMESTAMP(6), ?, ?, ?)
                    """, id.toBytes(), hash(token), actor.toBytes(), snapshot.title(), snapshot.documents().size(), data);
        } else {
            int count = jdbc.getObject().update("""
                    INSERT INTO doc_share (id, token_hash, project_id, created_by, created_at, title, document_count, snapshot_json)
                    SELECT ?, ?, id, ?, UTC_TIMESTAMP(6), ?, ?, ? FROM project WHERE id = ? AND state = 'ACTIVE'
                    """, id.toBytes(), hash(token), actor.toBytes(), snapshot.title(), snapshot.documents().size(),
                    data, project.toBytes());
            if (count == 0) {
                throw new ProjectArchivedException("归档项目不能创建分享");
            }
        }
        return new ShareCreated(id.value(), token);
    }

    public DocShareSnapshot read(String token) {
        byte[] snapshot = jdbc.getObject().queryForList("""
                SELECT s.snapshot_json FROM doc_share s
                LEFT JOIN project p ON p.id = s.project_id
                WHERE s.token_hash = ? AND (s.project_id IS NULL OR p.state = 'ACTIVE')
                """, byte[].class, hash(token)).stream().findFirst().orElseThrow(DocShareService::notFound);
        try {
            return JSON.readValue(snapshot, DocShareSnapshot.class);
        } catch (IOException e) {
            throw notFound();
        }
    }

    public void revoke(String projectId, String principal, String id) {
        ObjectId actor = users.getObject().requireByUsername(principal).userId();
        ObjectId project = authorize(projectId, actor);
        if (!ObjectId.isCanonical(id)) {
            throw notFound();
        }
        int count = jdbc.getObject().update("DELETE FROM doc_share WHERE id = ? AND created_by = ? AND project_id <=> ?",
                ObjectId.of(id).toBytes(), actor.toBytes(), project == null ? null : project.toBytes());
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

    private DocShareSnapshot validatedSnapshot(byte[] body) {
        try {
            DocShareSnapshot snapshot = JSON.readValue(body, DocShareSnapshot.class);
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
