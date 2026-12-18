package io.specferry.adapters.mysql;

import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.doc.DocConflictException;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocReleaseState;
import io.specferry.core.model.doc.DocSite;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.StoredObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link DocStore} 的 JDBC 实现（docs/03 §4.2「发布事务」）。
 *
 * <p>站点 {@code lock_version} 是全部写路径的乐观并发闸：{@link #createRelease} 以
 * 「{@code UPDATE … WHERE lock_version = ?}」影响行数为 1 才插入 QUEUED 发布，并在同一语句中
 * 推进 {@code publish_seq}、设置 {@code target_release_id}；{@link #claimNext} 在单事务内回收
 * 过期租约并以 {@code FOR UPDATE SKIP LOCKED} 认领一条 QUEUED（同站点已有 BUILDING 时跳过）；
 * {@link #finishBuild} 以 {@code release_id + state='BUILDING' + worker_id + build_attempt}
 * 为条件回填，成功时仅在站点 {@code target_release_id/publish_seq} 仍指向本次发布时才条件切站；
 * {@link #rollback} 只允许切到 READY，并推进 {@code publish_seq} 令在途旧构建失去资格。
 * 所有冲突以 {@link DocConflictException}（{@code IllegalStateException} 语义）表达。
 *
 * <p>建站/建发布可携带幂等回执（{@code doc_request_receipt}）：同一 (scope, actor, idemKey)
 * 同输入摘要返回原结果，异摘要抛 409 语义冲突；回执与业务写入在同一事务内提交或回滚。
 *
 * <p>全部时间列使用 UTC（{@link LocalDateTime} 写 DATETIME(6)）；ID 以 BINARY(16) 存小写规范
 * UUID v4 的大端字节。本类不做组件扫描注册，由 {@link SpecFerryMysqlAutoConfiguration} 装配。
 */
public class JdbcDocStore implements DocStore {

    /** 主题版本的 P0 固定取值（docs/03 §4.2）。 */
    public static final String THEME_VERSION_P0 = "p0";

    /** 幂等回执作用域：建站与创建发布。 */
    static final String RECEIPT_SCOPE_SITE = "site";
    static final String RECEIPT_SCOPE_RELEASE = "release";

    /** 默认最大构建尝试次数（与 worker 配置缺省一致）。 */
    static final int DEFAULT_MAX_BUILD_ATTEMPTS = 3;

    /** 构建成功但被更新发布或回滚取代时的未上线原因。 */
    static final String NOT_DEPLOYED_SUPERSEDED = "已被更新的发布或回滚取代";

    /** 租约过期且超过最大尝试次数的失败摘要。 */
    static final String ERROR_LEASE_EXHAUSTED = "构建租约已过期且超过最大尝试次数，标记失败";

    /** QUEUED 行已无剩余尝试次数时的失败摘要。 */
    static final String ERROR_ATTEMPTS_EXHAUSTED = "构建尝试次数已达上限，标记失败";

    private static final String STATE_QUEUED = "QUEUED";
    private static final String STATE_BUILDING = "BUILDING";
    private static final String STATE_READY = "READY";
    private static final String STATE_FAILED = "FAILED";

    private static final String SITE_COLUMNS =
            "site_id, project_id, slug, audience, current_release_id, lock_version, publish_seq, target_release_id";

    private static final String RELEASE_COLUMNS =
            "release_id, site_id, project_id, line_id, rev, audience, theme_version, manifest_hash,"
                    + " state, error, creator, source_root_hash, publish_seq, build_attempt,"
                    + " lease_until, worker_id, not_deployed_reason, artifact_id";

    private static final String SELECT_SITE =
            "SELECT " + SITE_COLUMNS + " FROM doc_site WHERE site_id = ?";

    private static final String SELECT_SITES_BY_PROJECT =
            "SELECT " + SITE_COLUMNS + " FROM doc_site WHERE project_id = ?"
                    + " ORDER BY created_at ASC, site_id ASC";

    private static final String INSERT_SITE =
            "INSERT INTO doc_site(site_id, project_id, slug, audience, current_release_id,"
                    + " lock_version, publish_seq, target_release_id, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, NULL, 0, 0, NULL, ?, ?)";

    /** createRelease 的 CAS：版本号匹配才 +1，并推进发布序号、把站点意图指向新发布。 */
    private static final String CAS_CREATE_RELEASE_SITE =
            "UPDATE doc_site SET lock_version = lock_version + 1, publish_seq = publish_seq + 1,"
                    + " target_release_id = ?, updated_at = ?"
                    + " WHERE site_id = ? AND lock_version = ?";

    private static final String SELECT_SITE_PUBLISH_SEQ =
            "SELECT publish_seq FROM doc_site WHERE site_id = ?";

    private static final String INSERT_RELEASE =
            "INSERT INTO doc_release(release_id, site_id, project_id, line_id, rev, audience,"
                    + " theme_version, manifest_hash, state, error, creator, source_root_hash,"
                    + " publish_seq, build_attempt, lease_until, worker_id, not_deployed_reason,"
                    + " created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, NULL, ?, ?, ?, 0, NULL, NULL, NULL, ?, ?)";

    private static final String SELECT_RELEASE =
            "SELECT " + RELEASE_COLUMNS + " FROM doc_release WHERE release_id = ?";

    private static final String SELECT_RELEASES_BY_SITE =
            "SELECT " + RELEASE_COLUMNS + " FROM doc_release WHERE site_id = ?"
                    + " ORDER BY created_at ASC, release_id ASC";

    /** 幂等回执写入：主键 (scope, actor_id, idem_key) 冲突即命中已有回执。 */
    private static final String INSERT_REQUEST_RECEIPT =
            "INSERT INTO doc_request_receipt(scope, actor_id, idem_key, input_hash, result_id, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?)";

    private static final String SELECT_REQUEST_RECEIPT_FOR_UPDATE =
            "SELECT input_hash, result_id FROM doc_request_receipt"
                    + " WHERE scope = ? AND actor_id = ? AND idem_key = ? FOR UPDATE";

    /** 租约过期且尝试次数已达上限的 BUILDING：直接标记 FAILED。 */
    private static final String FAIL_EXPIRED_BUILDING_MAX_ATTEMPTS =
            "UPDATE doc_release SET state = '" + STATE_FAILED + "', error = ?, lease_until = NULL,"
                    + " next_build_at = NULL, updated_at = ?"
                    + " WHERE state = '" + STATE_BUILDING + "'"
                    + " AND (lease_until IS NULL OR lease_until < ?)"
                    + " AND build_attempt >= ?";

    /** 租约过期但仍有尝试预算的 BUILDING：回收为 QUEUED 并立即允许重新认领。 */
    private static final String RECOVER_EXPIRED_BUILDING =
            "UPDATE doc_release SET state = '" + STATE_QUEUED + "', worker_id = NULL, lease_until = NULL,"
                    + " next_build_at = ?, updated_at = ?"
                    + " WHERE state = '" + STATE_BUILDING + "'"
                    + " AND (lease_until IS NULL OR lease_until < ?)"
                    + " AND build_attempt < ?";

    /** QUEUED 行已无剩余尝试次数（异常遗留）：直接标记 FAILED。 */
    private static final String FAIL_EXHAUSTED_QUEUED =
            "UPDATE doc_release SET state = '" + STATE_FAILED + "', error = ?, lease_until = NULL,"
                    + " next_build_at = NULL, updated_at = ?"
                    + " WHERE state = '" + STATE_QUEUED + "' AND build_attempt >= ?";

    /**
     * worker 认领：SKIP LOCKED 允许多实例并行 poll 互不阻塞；同站点已有 BUILDING 时跳过
     * （同站点保序、跨站点并行）；next_build_at 未到期的失败重试不阻塞其他站点；created_at 升序。
     */
    private static final String SELECT_NEXT_QUEUED_FOR_UPDATE =
            "SELECT r." + RELEASE_COLUMNS.replace(", ", ", r.") + " FROM doc_release r"
                    + " WHERE r.state = '" + STATE_QUEUED + "' AND r.build_attempt < ?"
                    + " AND (r.next_build_at IS NULL OR r.next_build_at <= ?)"
                    + " AND NOT EXISTS (SELECT 1 FROM doc_release b"
                    + " WHERE b.site_id = r.site_id AND b.state = '" + STATE_BUILDING + "')"
                    + " ORDER BY r.created_at ASC, r.release_id ASC LIMIT 1 FOR UPDATE SKIP LOCKED";

    private static final String CLAIM_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_BUILDING + "', worker_id = ?,"
                    + " build_attempt = build_attempt + 1, lease_until = ?, next_build_at = NULL, updated_at = ?"
                    + " WHERE release_id = ? AND state = '" + STATE_QUEUED + "'";

    /** 构建成功回填：必须匹配执行者与尝试次数，重复回填/迟到 worker 影响 0 行。 */
    private static final String FINISH_SUCCESS_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_READY + "', manifest_hash = ?, artifact_id = ?, error = NULL,"
                    + " not_deployed_reason = NULL, lease_until = NULL, updated_at = ?"
                    + " WHERE release_id = ? AND state = '" + STATE_BUILDING + "'"
                    + " AND worker_id = ? AND build_attempt = ?";

    /** 构建失败但仍有尝试预算：回 QUEUED 并设置退避时间，不阻塞其他站点。 */
    private static final String FINISH_FAILED_RETRY_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_QUEUED + "', manifest_hash = NULL, error = ?,"
                    + " not_deployed_reason = NULL, worker_id = NULL, lease_until = NULL,"
                    + " next_build_at = ?, updated_at = ?"
                    + " WHERE release_id = ? AND state = '" + STATE_BUILDING + "'"
                    + " AND worker_id = ? AND build_attempt = ?";

    /** 构建失败且达到尝试上限：终态 FAILED，同样校验执行者与尝试次数。 */
    private static final String FINISH_FAILED_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_FAILED + "', manifest_hash = NULL, error = ?,"
                    + " not_deployed_reason = NULL, lease_until = NULL, next_build_at = NULL, updated_at = ?"
                    + " WHERE release_id = ? AND state = '" + STATE_BUILDING + "'"
                    + " AND worker_id = ? AND build_attempt = ?";

    /** 条件切站：仅当站点意图仍指向本次发布且发布序号一致时才切换并 +1。 */
    private static final String SWITCH_SITE_IF_TARGET =
            "UPDATE doc_site SET current_release_id = ?, lock_version = lock_version + 1, updated_at = ?"
                    + " WHERE site_id = ? AND target_release_id = ? AND publish_seq = ?";

    private static final String MARK_RELEASE_NOT_DEPLOYED =
            "UPDATE doc_release SET not_deployed_reason = ?, updated_at = ?"
                    + " WHERE release_id = ? AND state = '" + STATE_READY + "'";

    /** 回滚切站：CAS 匹配 lock_version 才切换，并推进 publish_seq、改写目标发布令旧构建失效。 */
    private static final String CAS_ROLLBACK_SITE =
            "UPDATE doc_site SET current_release_id = ?, publish_seq = publish_seq + 1,"
                    + " target_release_id = ?, lock_version = lock_version + 1, updated_at = ?"
                    + " WHERE site_id = ? AND lock_version = ?";

    /** 回滚成功切到目标发布后清除其历史未上线原因（此时已成为当前发布）。 */
    private static final String CLEAR_RELEASE_NOT_DEPLOYED =
            "UPDATE doc_release SET not_deployed_reason = NULL, updated_at = ?"
                    + " WHERE release_id = ? AND not_deployed_reason IS NOT NULL";

    /** 人工重试：推进站点发布意图（CAS lock_version），目标指向被重试的发布。 */
    private static final String CAS_RETRY_SITE =
            "UPDATE doc_site SET lock_version = lock_version + 1, publish_seq = publish_seq + 1,"
                    + " target_release_id = ?, updated_at = ?"
                    + " WHERE site_id = ? AND lock_version = ?";

    /** 人工重试：仅 FAILED 可重置为 QUEUED，清空错误/租约/尝试次数并绑定新发布序号。 */
    private static final String RETRY_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_QUEUED + "', error = NULL, manifest_hash = NULL,"
                    + " not_deployed_reason = NULL, worker_id = NULL, lease_until = NULL, next_build_at = NULL,"
                    + " build_attempt = 0, publish_seq = ?, updated_at = ?"
                    + " WHERE release_id = ? AND site_id = ? AND state = '" + STATE_FAILED + "'";

    /** 人工取消：推进发布序号并清空目标意图（回退到当前发布），令在途构建失去上线资格。 */
    private static final String CAS_CANCEL_SITE =
            "UPDATE doc_site SET lock_version = lock_version + 1, publish_seq = publish_seq + 1,"
                    + " target_release_id = current_release_id, updated_at = ?"
                    + " WHERE site_id = ? AND lock_version = ?";

    /** 人工取消：QUEUED/BUILDING 置 FAILED，迟到 worker 因状态不匹配无法回填。 */
    private static final String CANCEL_RELEASE =
            "UPDATE doc_release SET state = '" + STATE_FAILED + "', error = ?, manifest_hash = NULL,"
                    + " not_deployed_reason = NULL, worker_id = NULL, lease_until = NULL, next_build_at = NULL,"
                    + " updated_at = ?"
                    + " WHERE release_id = ? AND site_id = ? AND state IN ('" + STATE_QUEUED + "', '"
                    + STATE_BUILDING + "')";

    private static final String INSERT_RELEASE_RESOURCE =
            "INSERT INTO release_resource(release_id, object_id, object_rev, asset_key, digest)"
                    + " VALUES (?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE object_rev = VALUES(object_rev), digest = VALUES(digest)";

    /** 默认最大构建尝试次数；Spring 装配时由配置键覆盖，直接构造时保持默认 3。 */
    @Value("${specferry.docs.max-build-attempts:3}")
    private int maxBuildAttempts = DEFAULT_MAX_BUILD_ATTEMPTS;

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactions;

    /**
     * 构造存储实例。事务边界由调用方注入的 {@link TransactionTemplate} 决定，通常基于
     * {@link org.springframework.transaction.PlatformTransactionManager} 构造
     * （见 {@link SpecFerryMysqlAutoConfiguration}）。
     */
    public JdbcDocStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactions) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
    }

    /**
     * 覆盖最大构建尝试次数（worker 注入同一配置键后同步到存储；至少为 1）。
     */
    public void setMaxBuildAttempts(int maxBuildAttempts) {
        this.maxBuildAttempts = Math.max(1, maxBuildAttempts);
    }

    // ------------------------------------------------------------------
    // 站点
    // ------------------------------------------------------------------

    @Override
    public DocSite createSite(ObjectId projectId, String slug, String audience, ObjectId creator) {
        return createSite(projectId, slug, audience, creator, null, null);
    }

    @Override
    public DocSite createSite(ObjectId projectId, String slug, String audience, ObjectId creator,
            UUID idempotencyKey, Sha256Digest inputHash) {
        Objects.requireNonNull(slug, "slug must not be null");
        if (idempotencyKey == null) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            ObjectId siteId = ObjectId.newId();
            insertSiteOrConflict(siteId, projectId, slug, audience, now);
            return new DocSite(siteId, projectId, slug, audience, null, 0L, 0L, null);
        }
        Objects.requireNonNull(inputHash, "带幂等键时必须提供 inputHash");
        return transactions.execute(status -> {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            ObjectId siteId = ObjectId.newId();
            try {
                jdbcTemplate.update(INSERT_REQUEST_RECEIPT, RECEIPT_SCOPE_SITE, creator.toBytes(),
                        uuidBytes(idempotencyKey), inputHash.bytes(), siteId.toBytes(), now);
            } catch (DuplicateKeyException e) {
                // 同键重试：读取已提交回执，同摘要返回原站点，异摘要 409
                Receipt receipt = requireReceiptForUpdate(RECEIPT_SCOPE_SITE, creator, idempotencyKey);
                if (!Arrays.equals(receipt.inputHash().bytes(), inputHash.bytes())) {
                    throw new DocConflictException("该幂等键已用于不同的建站请求内容，请更换幂等键后重试");
                }
                return findSite(receipt.resultId()).orElseThrow(
                        () -> new DocConflictException("幂等回执指向的站点不存在: " + receipt.resultId().value()));
            }
            insertSiteOrConflict(siteId, projectId, slug, audience, now);
            return new DocSite(siteId, projectId, slug, audience, null, 0L, 0L, null);
        });
    }

    private void insertSiteOrConflict(ObjectId siteId, ObjectId projectId, String slug, String audience,
            LocalDateTime now) {
        try {
            jdbcTemplate.update(INSERT_SITE, siteId.toBytes(), projectId.toBytes(), slug, audience, now, now);
        } catch (DuplicateKeyException e) {
            // unique(project_id, slug) 冲突：契约要求 IllegalStateException（409 语义）
            throw new DocConflictException("站点 slug 已存在: " + slug);
        }
    }

    @Override
    public Optional<DocSite> findSite(ObjectId siteId) {
        return querySite(SELECT_SITE, siteId.toBytes());
    }

    @Override
    public List<DocSite> listSites(ObjectId projectId) {
        List<DocSite> sites = jdbcTemplate.query(SELECT_SITES_BY_PROJECT,
                JdbcDocStore::mapSite, projectId.toBytes());
        return List.copyOf(sites);
    }

    // ------------------------------------------------------------------
    // 发布
    // ------------------------------------------------------------------

    @Override
    public DocRelease createRelease(ObjectId siteId, ObjectId projectId, ObjectId lineId, long rev,
            String audience, ObjectId creator, long expectedSiteVersion) {
        return createRelease(siteId, projectId, lineId, rev, audience, creator, expectedSiteVersion,
                null, null, null);
    }

    @Override
    public DocRelease createRelease(ObjectId siteId, ObjectId projectId, ObjectId lineId, long rev,
            String audience, ObjectId creator, long expectedSiteVersion,
            Sha256Digest sourceRootHash, UUID idempotencyKey, Sha256Digest inputHash) {
        if (idempotencyKey != null) {
            Objects.requireNonNull(inputHash, "带幂等键时必须提供 inputHash");
        }
        return transactions.execute(status -> {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            ObjectId releaseId = ObjectId.newId();
            if (idempotencyKey != null) {
                try {
                    jdbcTemplate.update(INSERT_REQUEST_RECEIPT, RECEIPT_SCOPE_RELEASE, creator.toBytes(),
                            uuidBytes(idempotencyKey), inputHash.bytes(), releaseId.toBytes(), now);
                } catch (DuplicateKeyException e) {
                    // 同键重试：读取已提交回执，同摘要返回原发布，异摘要 409
                    Receipt receipt = requireReceiptForUpdate(RECEIPT_SCOPE_RELEASE, creator, idempotencyKey);
                    if (!Arrays.equals(receipt.inputHash().bytes(), inputHash.bytes())) {
                        throw new DocConflictException("该幂等键已用于不同的发布请求内容，请更换幂等键后重试");
                    }
                    return findRelease(receipt.resultId()).orElseThrow(
                            () -> new DocConflictException("幂等回执指向的发布不存在: " + receipt.resultId().value()));
                }
            }
            // CAS：lock_version 匹配才 +1，同时推进 publish_seq 并把站点意图指向新发布（docs/03 §4.2）
            int updated = jdbcTemplate.update(CAS_CREATE_RELEASE_SITE, releaseId.toBytes(), now,
                    siteId.toBytes(), expectedSiteVersion);
            if (updated != 1) {
                throw new DocConflictException("站点状态已被并发修改（lock_version 不匹配），请刷新后重试");
            }
            Long publishSeq = jdbcTemplate.queryForObject(SELECT_SITE_PUBLISH_SEQ, Long.class, siteId.toBytes());
            jdbcTemplate.update(INSERT_RELEASE, releaseId.toBytes(), siteId.toBytes(), projectId.toBytes(),
                    lineId.toBytes(), rev, audience, THEME_VERSION_P0, STATE_QUEUED,
                    creator.toBytes(), sourceRootHash == null ? null : sourceRootHash.bytes(),
                    publishSeq == null ? 0L : publishSeq, now, now);
            return findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布行插入后不可见（事务异常）"));
        });
    }

    @Override
    public Optional<DocRelease> findRelease(ObjectId releaseId) {
        return queryRelease(SELECT_RELEASE, releaseId.toBytes());
    }

    @Override
    public List<DocRelease> listReleases(ObjectId siteId) {
        List<DocRelease> releases = jdbcTemplate.query(SELECT_RELEASES_BY_SITE,
                JdbcDocStore::mapRelease, siteId.toBytes());
        return List.copyOf(releases);
    }

    // ------------------------------------------------------------------
    // worker 认领与回填
    // ------------------------------------------------------------------

    @Override
    public Optional<DocRelease> claimNext(String workerId, long leaseSeconds) {
        return claimNext(workerId, leaseSeconds, Math.max(1, maxBuildAttempts));
    }

    @Override
    public Optional<DocRelease> claimNext(String workerId, long leaseSeconds, int maxAttempts) {
        Objects.requireNonNull(workerId, "workerId must not be null");
        if (leaseSeconds <= 0) {
            throw new IllegalArgumentException("leaseSeconds 必须为正数: " + leaseSeconds);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts 必须为正数: " + maxAttempts);
        }
        // 多 worker 并发认领时，过期租约回收/失败扫描的范围 UPDATE 可能与下一轮认领形成 InnoDB
        // 间隙锁死锁；每个事务独立，捕获并发失败后短暂退避重试（最多 3 次）即可安全恢复。
        for (int attempt = 1; ; attempt++) {
            try {
                return claimNextOnce(workerId, leaseSeconds, maxAttempts);
            } catch (ConcurrencyFailureException e) {
                if (attempt >= 3) {
                    throw e;
                }
                try {
                    Thread.sleep(25L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private Optional<DocRelease> claimNextOnce(String workerId, long leaseSeconds, int maxAttempts) {
        return transactions.execute(status -> {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            // 1) 回收过期租约：超上限直接 FAILED，否则置回 QUEUED（保留 build_attempt）
            jdbcTemplate.update(FAIL_EXPIRED_BUILDING_MAX_ATTEMPTS, ERROR_LEASE_EXHAUSTED, now, now, maxAttempts);
            jdbcTemplate.update(RECOVER_EXPIRED_BUILDING, now, now, now, maxAttempts);
            // 2) 异常遗留的无剩余尝试次数 QUEUED 行直接 FAILED
            jdbcTemplate.update(FAIL_EXHAUSTED_QUEUED, ERROR_ATTEMPTS_EXHAUSTED, now, maxAttempts);

            // 3) SKIP LOCKED 认领一条 QUEUED（排除已有 BUILDING 的站点与未到退避时间的重试）
            List<ObjectId> claimed = jdbcTemplate.query(SELECT_NEXT_QUEUED_FOR_UPDATE,
                    (rs, rowNum) -> ObjectId.fromBytes(rs.getBytes("release_id")), maxAttempts, now);
            if (claimed.isEmpty()) {
                return Optional.<DocRelease>empty();
            }
            ObjectId releaseId = claimed.get(0);
            LocalDateTime leaseUntil = now.plusSeconds(leaseSeconds);
            int updated = jdbcTemplate.update(CLAIM_RELEASE, workerId, leaseUntil, now, releaseId.toBytes());
            if (updated != 1) {
                // 极端竞态：候选行刚被其他执行者改动，本轮不再认领
                return Optional.<DocRelease>empty();
            }
            return findRelease(releaseId);
        });
    }

    @Override
    public DocRelease finishBuild(ObjectId releaseId, Sha256Digest manifestHash, boolean success, String error,
            String workerId, int buildAttempt) {
        return finish(releaseId, manifestHash, success, error, workerId, buildAttempt, null, List.of());
    }

    @Override
    public DocRelease publishBuild(ObjectId releaseId, Sha256Digest manifestHash, String workerId,
            int buildAttempt, ObjectId artifactId, List<StoredObject> objects) {
        return finish(releaseId, manifestHash, true, null, workerId, buildAttempt,
                Objects.requireNonNull(artifactId), objects);
    }

    private DocRelease finish(ObjectId releaseId, Sha256Digest manifestHash, boolean success, String error,
            String workerId, int buildAttempt, ObjectId artifactId, List<StoredObject> objects) {
        if (!success) {
            Objects.requireNonNull(error, "失败回填必须携带 error 摘要");
        } else {
            Objects.requireNonNull(manifestHash, "成功回填必须携带 manifestHash");
        }
        Objects.requireNonNull(workerId, "workerId must not be null");
        return transactions.execute(status -> {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            if (!success) {
                int updated;
                if (buildAttempt < maxBuildAttempts) {
                    // P2-06：未达上限的构建失败回 QUEUED，按尝试次数指数退避（5s/10s/...，封顶 60s）
                    long backoffSeconds = Math.min(60L, 5L * buildAttempt);
                    updated = jdbcTemplate.update(FINISH_FAILED_RETRY_RELEASE, error,
                            now.plusSeconds(backoffSeconds), now, releaseId.toBytes(), workerId, buildAttempt);
                } else {
                    updated = jdbcTemplate.update(FINISH_FAILED_RELEASE, error, now,
                            releaseId.toBytes(), workerId, buildAttempt);
                }
                if (updated != 1) {
                    throw new DocConflictException("发布不处于 BUILDING 状态或执行者/尝试次数不匹配，"
                            + "无法回填失败结果: " + releaseId.value());
                }
                return findRelease(releaseId).orElseThrow(
                        () -> new DocConflictException("发布行不可见: " + releaseId.value()));
            }
            int updated = jdbcTemplate.update(FINISH_SUCCESS_RELEASE, manifestHash.bytes(),
                    artifactId == null ? null : artifactId.toBytes(), now,
                    releaseId.toBytes(), workerId, buildAttempt);
            if (updated != 1) {
                throw new DocConflictException("发布不处于 BUILDING 状态或执行者/尝试次数不匹配，"
                        + "无法回填构建结果: " + releaseId.value());
            }
            DocRelease release = findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布行不可见: " + releaseId.value()));
            recordReleaseResources(releaseId, release.rev(), objects);
            // 条件切站：站点意图仍指向本次发布且发布序号一致才切换；否则保持 READY 并记录未上线原因
            int switched = jdbcTemplate.update(SWITCH_SITE_IF_TARGET, releaseId.toBytes(), now,
                    release.siteId().toBytes(), releaseId.toBytes(), release.publishSeq());
            if (switched != 1) {
                jdbcTemplate.update(MARK_RELEASE_NOT_DEPLOYED, NOT_DEPLOYED_SUPERSEDED, now, releaseId.toBytes());
            }
            return findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布行不可见: " + releaseId.value()));
        });
    }

    @Override
    public DocSite rollback(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion) {
        return transactions.execute(status -> {
            DocRelease release = findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("目标发布不存在，无法回滚"));
            if (!release.siteId().equals(siteId)) {
                throw new DocConflictException("目标发布不属于该站点，无法回滚");
            }
            if (release.state() != DocReleaseState.READY) {
                throw new DocConflictException("只允许回滚到 READY 状态的发布，当前状态: " + release.state());
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            // 回滚同样推进 publish_seq 并改写 target_release_id，令在途旧构建失去上线资格
            int updated = jdbcTemplate.update(CAS_ROLLBACK_SITE, releaseId.toBytes(), releaseId.toBytes(), now,
                    siteId.toBytes(), expectedSiteVersion);
            if (updated != 1) {
                throw new DocConflictException("站点状态已被并发修改（lock_version 不匹配），请刷新后重试");
            }
            jdbcTemplate.update(CLEAR_RELEASE_NOT_DEPLOYED, now, releaseId.toBytes());
            return findSite(siteId).orElseThrow(() -> new DocConflictException("站点行不可见: " + siteId.value()));
        });
    }

    @Override
    public DocRelease retryRelease(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion) {
        return transactions.execute(status -> {
            DocRelease release = findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布不存在，无法重试: " + releaseId.value()));
            if (!release.siteId().equals(siteId)) {
                throw new DocConflictException("发布不属于该站点，无法重试: " + releaseId.value());
            }
            if (release.state() != DocReleaseState.FAILED) {
                throw new DocConflictException("只允许重试 FAILED 状态的发布，当前状态: " + release.state());
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            int updatedSite = jdbcTemplate.update(CAS_RETRY_SITE, releaseId.toBytes(), now,
                    siteId.toBytes(), expectedSiteVersion);
            if (updatedSite != 1) {
                throw new DocConflictException("站点状态已被并发修改（lock_version 不匹配），请刷新后重试");
            }
            Long publishSeq = jdbcTemplate.queryForObject(SELECT_SITE_PUBLISH_SEQ, Long.class, siteId.toBytes());
            int updated = jdbcTemplate.update(RETRY_RELEASE, publishSeq == null ? 0L : publishSeq, now,
                    releaseId.toBytes(), siteId.toBytes());
            if (updated != 1) {
                throw new DocConflictException("发布状态已变化，无法重试: " + releaseId.value());
            }
            return findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布行不可见: " + releaseId.value()));
        });
    }

    @Override
    public DocRelease cancelRelease(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion) {
        return transactions.execute(status -> {
            DocRelease release = findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布不存在，无法取消: " + releaseId.value()));
            if (!release.siteId().equals(siteId)) {
                throw new DocConflictException("发布不属于该站点，无法取消: " + releaseId.value());
            }
            if (release.state() != DocReleaseState.QUEUED && release.state() != DocReleaseState.BUILDING) {
                throw new DocConflictException("只允许取消 QUEUED/BUILDING 状态的发布，当前状态: " + release.state());
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            int updatedSite = jdbcTemplate.update(CAS_CANCEL_SITE, now, siteId.toBytes(), expectedSiteVersion);
            if (updatedSite != 1) {
                throw new DocConflictException("站点状态已被并发修改（lock_version 不匹配），请刷新后重试");
            }
            int updated = jdbcTemplate.update(CANCEL_RELEASE, "人工取消", now, releaseId.toBytes(), siteId.toBytes());
            if (updated != 1) {
                throw new DocConflictException("发布状态已变化，无法取消: " + releaseId.value());
            }
            return findRelease(releaseId).orElseThrow(
                    () -> new DocConflictException("发布行不可见: " + releaseId.value()));
        });
    }

    // ------------------------------------------------------------------
    // worker 产物登记（不入端口契约：构建资源清单只有 JDBC 实现与 worker 使用）
    // ------------------------------------------------------------------

    /**
     * 登记本次构建参与的对象版本（release_resource）：{@code object_rev} 统一为发布 rev，
     * {@code asset_key} 为对象 ID 字符串，{@code digest} 为对象摘要（docs/03 §4.2 产物追溯）。
     * 幂等：同主键重复登记按最新摘要更新，不产生重复行（与 attempt 无关，重试安全）。
     */
    private void recordReleaseResources(ObjectId releaseId, long rev, List<StoredObject> objects) {
        Objects.requireNonNull(releaseId, "releaseId must not be null");
        Objects.requireNonNull(objects, "objects must not be null");
        for (StoredObject object : objects) {
            jdbcTemplate.update(INSERT_RELEASE_RESOURCE, releaseId.toBytes(), object.id().toBytes(),
                    rev, object.id().value(), digestOf(object).bytes());
        }
    }

    // ------------------------------------------------------------------
    // 幂等回执辅助
    // ------------------------------------------------------------------

    private Receipt requireReceiptForUpdate(String scope, ObjectId actorId, UUID idempotencyKey) {
        List<Receipt> rows = jdbcTemplate.query(SELECT_REQUEST_RECEIPT_FOR_UPDATE,
                (rs, rowNum) -> new Receipt(digestOf(rs, "input_hash"),
                        ObjectId.fromBytes(rs.getBytes("result_id"))),
                scope, actorId.toBytes(), uuidBytes(idempotencyKey));
        if (rows.isEmpty()) {
            throw new DocConflictException("幂等回执不可见（事务异常）");
        }
        return rows.get(0);
    }

    // ------------------------------------------------------------------
    // 行映射
    // ------------------------------------------------------------------

    private Optional<DocSite> querySite(String sql, byte[] siteId) {
        List<DocSite> rows = jdbcTemplate.query(sql, JdbcDocStore::mapSite, siteId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private Optional<DocRelease> queryRelease(String sql, byte[] releaseId) {
        List<DocRelease> rows = jdbcTemplate.query(sql, JdbcDocStore::mapRelease, releaseId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static DocSite mapSite(ResultSet rs, int rowNum) throws SQLException {
        return new DocSite(
                ObjectId.fromBytes(rs.getBytes("site_id")),
                ObjectId.fromBytes(rs.getBytes("project_id")),
                rs.getString("slug"),
                rs.getString("audience"),
                optionalIdOf(rs, "current_release_id"),
                rs.getLong("lock_version"),
                rs.getLong("publish_seq"),
                optionalIdOf(rs, "target_release_id"));
    }

    private static DocRelease mapRelease(ResultSet rs, int rowNum) throws SQLException {
        return new DocRelease(
                ObjectId.fromBytes(rs.getBytes("release_id")),
                ObjectId.fromBytes(rs.getBytes("site_id")),
                ObjectId.fromBytes(rs.getBytes("project_id")),
                ObjectId.fromBytes(rs.getBytes("line_id")),
                rs.getLong("rev"),
                rs.getString("audience"),
                rs.getString("theme_version"),
                digestOrNullOf(rs, "manifest_hash"),
                DocReleaseState.valueOf(rs.getString("state")),
                rs.getString("error"),
                ObjectId.fromBytes(rs.getBytes("creator")),
                digestOrNullOf(rs, "source_root_hash"),
                rs.getLong("publish_seq"),
                rs.getInt("build_attempt"),
                rs.getObject("lease_until", LocalDateTime.class),
                rs.getString("worker_id"),
                rs.getString("not_deployed_reason"), optionalIdOf(rs, "artifact_id"));
    }

    /** 站点列可为 NULL（从未成功发布/无发布意图）。 */
    private static ObjectId optionalIdOf(ResultSet rs, String column) throws SQLException {
        byte[] value = rs.getBytes(column);
        return value == null ? null : ObjectId.fromBytes(value);
    }

    /** 摘要列可为 NULL（未构建成功或未固定来源摘要）。 */
    private static Sha256Digest digestOrNullOf(ResultSet rs, String column) throws SQLException {
        byte[] value = rs.getBytes(column);
        return value == null ? null : new Sha256Digest(value);
    }

    private static Sha256Digest digestOf(ResultSet rs, String column) throws SQLException {
        return new Sha256Digest(rs.getBytes(column));
    }

    /** 供 {@link #recordReleaseResources} 计算对象摘要（组装 IrObject 后按 docs/01 §2 口径）。 */
    private static Sha256Digest digestOf(StoredObject object) {
        return ObjectDigest.full(IrObject.of(
                object.kind(), object.id(), object.parentId(), object.orderKey(), object.payload()));
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 幂等回执行：输入摘要与原结果 ID。 */
    private record Receipt(Sha256Digest inputHash, ObjectId resultId) {
    }
}
