package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.api.dto.DocCreateReleaseRequestDto;
import io.specferry.apps.server.api.dto.DocReleaseActionRequestDto;
import io.specferry.apps.server.api.dto.DocCreateSiteRequestDto;
import io.specferry.apps.server.api.dto.DocReleasePageResponse;
import io.specferry.apps.server.api.dto.DocReleaseResponse;
import io.specferry.apps.server.api.dto.DocRollbackRequestDto;
import io.specferry.apps.server.api.dto.DocSiteDetailResponse;
import io.specferry.apps.server.api.dto.DocSiteResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.docs.DocReleaseLayout;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.DocContentNotFoundException;
import io.specferry.apps.server.service.DocReleaseNotReadyException;
import io.specferry.apps.server.service.DocReleaseNotFoundException;
import io.specferry.apps.server.service.DocService;
import io.specferry.apps.server.service.DocSiteNotFoundException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.apps.server.service.LineArchivedException;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.doc.DocConflictException;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocReleaseState;
import io.specferry.core.model.doc.DocSite;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.policy.Action;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 文档发布服务实现（docs/03 §4.2「发布事务」）。
 *
 * <p>提交主体与 RBAC（docs/04 §2–§3）：{@code principalName} 经 {@link UserDirectory} 解析为真实
 * 用户 ID，发布类操作授权 {@code docs.publish}，成员查看授权 {@code contract.read}。受众 P0 只接受
 * MEMBERS（其他值 422）；站点存在性在授权前核对（404）；建发布与回滚的 CAS 冲突由
 * {@link DocStore} 以 {@code IllegalStateException} 抛出，端点层映射 409。
 *
 * <p>发布前校验（P0-03）：建发布前经 {@link RevisionStore#head} 确认协作线存在且 rev 不超过水位，
 * rev=0 仅允许空线，历史 rev 经 {@link RevisionStore#rootAtRevision} 取真实根摘要并固定为
 * {@code sourceRootHash}；提供 {@code expectedRootHash} 时须与真实根一致（否则 409）。校验失败
 * 不进入存储，因此不会修改站点 lock_version 或插入发布行。
 *
 * <p>幂等（P1-08）：建站/建发布可带幂等键，服务层计算请求输入摘要，存储层以
 * {@code doc_request_receipt} 保证同键同体返回原结果、同键异体 409。
 *
 * <p>产物完整性（P2-01）：读取当前发布产物前校验 manifest.json 的 SHA-256 等于
 * {@code manifestHash} 且目标文件摘要与清单条目一致；回滚前校验目标 READY 发布的全部清单产物，
 * 损坏抛 {@link DocConflictException} 且不切站。
 *
 * <p>各协作者经 {@link ObjectProvider} 延迟解析——DocStore 缺席时按装配错误处理（与
 * SyncServiceImpl 的 SyncStore 口径一致：DocStore 与 JdbcTemplate 同条件装配）。
 */
@Service
public class DocServiceImpl implements DocService {

    private static final String FIELD_AUDIENCE = "audience";
    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_REV = "rev";
    private static final String FIELD_RELEASE_ID = "releaseId";
    private static final String FIELD_EXPECTED_ROOT_HASH = "expectedRootHash";
    private static final String FIELD_IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String FIELD_PAGE = "page";
    private static final String FIELD_SIZE = "size";

    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";
    private static final String MESSAGE_NOT_DIGEST = "必须是 64 位十六进制字符串";

    /** P0 唯一支持的受众（docs/03 §4.2 成员站）。 */
    private static final String AUDIENCE_MEMBERS = "MEMBERS";

    /** manifest.json 解析共用（只读 JSON 树，无需额外配置）。 */
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ObjectProvider<DocStore> docStoreProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final SpecFerryProperties properties;
    private final JdbcTemplate jdbc;

    @Autowired
    public DocServiceImpl(ObjectProvider<DocStore> docStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider,
            SpecFerryProperties properties, Optional<JdbcTemplate> jdbc) {
        this.docStoreProvider = docStoreProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.revisionStoreProvider = revisionStoreProvider;
        this.properties = properties;
        this.jdbc = jdbc.orElse(null);
    }

    public DocServiceImpl(ObjectProvider<DocStore> docStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider,
            SpecFerryProperties properties) {
        this(docStoreProvider, userDirectoryProvider, accessGuardProvider, revisionStoreProvider, properties,
                Optional.empty());
    }

    /** 兼容另一种参数顺序（properties 在 RevisionStore 之前），便于测试直接构造。 */
    public DocServiceImpl(ObjectProvider<DocStore> docStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            SpecFerryProperties properties,
            ObjectProvider<RevisionStore> revisionStoreProvider) {
        this(docStoreProvider, userDirectoryProvider, accessGuardProvider, revisionStoreProvider, properties);
    }

    /** 兼容旧构造（不注入 RevisionStore 时创建发布会按装配错误处理）。 */
    public DocServiceImpl(ObjectProvider<DocStore> docStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            SpecFerryProperties properties) {
        this(docStoreProvider, userDirectoryProvider, accessGuardProvider, null, properties);
    }

    @Override
    public DocSiteResponse createSite(String projectId, DocCreateSiteRequestDto request, String principalName) {
        return createSite(projectId, request, principalName, null);
    }

    @Override
    public DocSiteResponse createSite(String projectId, DocCreateSiteRequestDto request, String principalName,
            String idempotencyKey) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        requireAudienceMembers(request.audience());
        ObjectId actorId = requireActor(principalName);
        authorize(project, actorId, Action.DOCS_PUBLISH);
        if (idempotencyKey == null) {
            return toResponse(docStore().createSite(project, request.slug(), request.audience(), actorId));
        }
        UUID key = parseIdempotencyKey(idempotencyKey);
        Sha256Digest inputHash = siteInputHash(project, request.slug(), request.audience());
        return toResponse(docStore().createSite(project, request.slug(), request.audience(), actorId,
                key, inputHash));
    }

    @Override
    public List<DocSiteResponse> listSites(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        authorize(project, actorId, Action.CONTRACT_READ);
        return docStore().listSites(project).stream().map(DocServiceImpl::toResponse).toList();
    }

    @Override
    public DocReleaseResponse createRelease(String siteId, DocCreateReleaseRequestDto request,
            String principalName) {
        return createRelease(siteId, request, principalName, null);
    }

    @Override
    public DocReleaseResponse createRelease(String siteId, DocCreateReleaseRequestDto request,
            String principalName, String idempotencyKey) {
        ObjectId site = parseObjectId(siteId, "siteId");
        ObjectId project = parseObjectId(request.projectId(), FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(request.lineId(), FIELD_LINE_ID);
        long rev = requireRev(request.rev());
        ObjectId actorId = requireActor(principalName);
        authorize(project, actorId, Action.DOCS_PUBLISH);
        DocSite existing = requireSite(site);
        if (!existing.projectId().equals(project)) {
            throw new ChangeValidationException(FIELD_PROJECT_ID, "发布目标项目与站点归属项目不一致");
        }
        // P0-03：校验协作线/rev 真实存在并取得不可变版本的根摘要；拒绝时不触碰存储
        if (jdbc != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM project_line WHERE project_id=? AND line_id=? AND archived_at IS NOT NULL)
                """, Boolean.class, project.toBytes(), line.toBytes()))) {
            throw new LineArchivedException("已归档协作线不能发布");
        }
        Sha256Digest sourceRootHash = resolveRevisionRoot(project, line, rev);
        Sha256Digest expectedRootHash = parseExpectedRootHash(request.expectedRootHash());
        if (expectedRootHash != null && !expectedRootHash.equals(sourceRootHash)) {
            throw new DocConflictException("目标 revision 的实际根摘要与 expectedRootHash 不一致");
        }
        if (idempotencyKey == null) {
            DocRelease release = docStore().createRelease(site, project, line, rev,
                    existing.audience(), actorId, request.expectedSiteVersion(),
                    sourceRootHash, null, null);
            return toResponse(release);
        }
        UUID key = parseIdempotencyKey(idempotencyKey);
        Sha256Digest inputHash = releaseInputHash(site, project, line, rev,
                request.expectedSiteVersion(), expectedRootHash);
        DocRelease release = docStore().createRelease(site, project, line, rev,
                existing.audience(), actorId, request.expectedSiteVersion(),
                sourceRootHash, key, inputHash);
        return toResponse(release);
    }

    @Override
    public DocSiteDetailResponse siteDetail(String siteId, String principalName) {
        ObjectId site = parseObjectId(siteId, "siteId");
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.CONTRACT_READ);
        List<DocReleaseResponse> releases = docStore().listReleases(site).stream()
                .map(DocServiceImpl::toResponse)
                .toList();
        return new DocSiteDetailResponse(toResponse(existing), releases);
    }

    @Override
    public DocReleasePageResponse listReleases(String siteId, int page, int size, String principalName) {
        if (page < 0) {
            throw new ChangeValidationException(FIELD_PAGE, "page 必须是非负整数");
        }
        if (size < 1) {
            throw new ChangeValidationException(FIELD_SIZE, "size 必须是正整数");
        }
        int maxPageSize = properties == null || properties.limits() == null
                ? SpecFerryProperties.Limits.DEFAULT_MAX_PAGE_SIZE
                : properties.limits().maxPageSize();
        // 超过服务端上限时收敛到上限，避免一次拉取过多发布记录
        int effectiveSize = Math.min(size, maxPageSize);
        ObjectId site = parseObjectId(siteId, "siteId");
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.CONTRACT_READ);
        // 暂用 listReleases 全量后切片：不修改 JdbcDocStore 降低冲突，后续可下推为 SQL LIMIT/OFFSET
        List<DocRelease> all = docStore().listReleases(site);
        long total = all.size();
        long offset = (long) page * effectiveSize;
        int from = offset >= total ? all.size() : (int) offset;
        int to = Math.min(all.size(), from + effectiveSize);
        List<DocReleaseResponse> items = all.subList(from, to).stream()
                .map(DocServiceImpl::toResponse)
                .toList();
        return new DocReleasePageResponse(items, total, page, effectiveSize);
    }

    @Override
    public DocSiteResponse rollback(String siteId, DocRollbackRequestDto request, String principalName) {
        ObjectId site = parseObjectId(siteId, "siteId");
        ObjectId releaseId = parseObjectId(request.releaseId(), FIELD_RELEASE_ID);
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.DOCS_PUBLISH);
        DocStore store = docStore();
        // P2-01：回滚前校验目标 READY 发布产物完整，损坏则禁止切站
        DocRelease release = store.findRelease(releaseId)
                .orElseThrow(() -> new DocReleaseNotFoundException("目标发布不存在: " + releaseId.value()));
        if (!release.siteId().equals(site)) {
            throw new DocReleaseNotFoundException("目标发布不存在: " + releaseId.value());
        }
        if (release.state() == DocReleaseState.READY) {
            verifyReleaseIntegrity(release);
        }
        return toResponse(store.rollback(site, releaseId, request.expectedSiteVersion()));
    }

    @Override
    public DocReleaseResponse retryRelease(String siteId, String releaseId,
            DocReleaseActionRequestDto request, String principalName) {
        ObjectId site = parseObjectId(siteId, "siteId");
        ObjectId target = parseObjectId(releaseId, FIELD_RELEASE_ID);
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.DOCS_PUBLISH);
        DocRelease release = docStore().findRelease(target)
                .orElseThrow(() -> new DocReleaseNotFoundException("目标发布不存在: " + target.value()));
        if (!release.siteId().equals(site)) {
            throw new DocReleaseNotFoundException("目标发布不存在: " + target.value());
        }
        return toResponse(docStore().retryRelease(site, target, request.expectedSiteVersion()));
    }

    @Override
    public DocReleaseResponse cancelRelease(String siteId, String releaseId,
            DocReleaseActionRequestDto request, String principalName) {
        ObjectId site = parseObjectId(siteId, "siteId");
        ObjectId target = parseObjectId(releaseId, FIELD_RELEASE_ID);
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.DOCS_PUBLISH);
        DocRelease release = docStore().findRelease(target)
                .orElseThrow(() -> new DocReleaseNotFoundException("目标发布不存在: " + target.value()));
        if (!release.siteId().equals(site)) {
            throw new DocReleaseNotFoundException("目标发布不存在: " + target.value());
        }
        return toResponse(docStore().cancelRelease(site, target, request.expectedSiteVersion()));
    }

    @Override
    public byte[] content(String siteId, String principalName) {
        return readCurrentReleaseFile(siteId, principalName, DocReleaseLayout.FILE_DOC_JSON);
    }

    @Override
    public byte[] indexHtml(String siteId, String principalName) {
        return readCurrentReleaseFile(siteId, principalName, DocReleaseLayout.FILE_INDEX_HTML);
    }

    // ------------------------------------------------------------------
    // 发布前版本校验（P0-03）
    // ------------------------------------------------------------------

    /**
     * 解析目标 revision 的真实根摘要：协作线不存在、rev 超水位、rev=0 但线非空、
     * 历史 rev 无根摘要均按 422 拒绝。
     */
    private Sha256Digest resolveRevisionRoot(ObjectId project, ObjectId line, long rev) {
        RevisionStore revisionStore = revisionStore();
        LineHead head = revisionStore.head(project, line)
                .orElseThrow(() -> new ChangeValidationException(FIELD_LINE_ID, "协作线不存在"));
        if (rev > head.rev()) {
            throw new ChangeValidationException(FIELD_REV, "目标 revision 超过协作线当前水位: " + head.rev());
        }
        if (rev == 0) {
            if (head.rev() != 0) {
                throw new ChangeValidationException(FIELD_REV, "rev=0 仅允许空协作线");
            }
            return head.rootHash() == null ? ObjectDigest.emptyRoot() : head.rootHash();
        }
        Optional<Sha256Digest> root = revisionStore.rootAtRevision(project, line, rev);
        if (root.isPresent()) {
            return root.get();
        }
        // 当前水位版本可由 head 直接提供根摘要（历史版本必须由 rootAtRevision 证明存在）
        if (rev == head.rev()) {
            return head.rootHash() == null ? ObjectDigest.emptyRoot() : head.rootHash();
        }
        throw new ChangeValidationException(FIELD_REV, "目标 revision 不存在: " + rev);
    }

    private static Sha256Digest parseExpectedRootHash(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Sha256Digest.ofHex(value.trim());
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(FIELD_EXPECTED_ROOT_HASH, MESSAGE_NOT_DIGEST);
        }
    }

    private static UUID parseIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是 UUID");
        }
        try {
            return UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是合法的 UUID");
        }
    }

    /** 建站请求的语义输入摘要：同键重试须请求体一致。 */
    private static Sha256Digest siteInputHash(ObjectId project, String slug, String audience) {
        String canonical = "site\n" + project.value() + "\n" + slug + "\n" + audience;
        return Sha256Digest.of(canonical.getBytes(StandardCharsets.UTF_8));
    }

    /** 创建发布请求的语义输入摘要：包含站点、目标版本与期望站点版本/根摘要。 */
    private static Sha256Digest releaseInputHash(ObjectId site, ObjectId project, ObjectId line, long rev,
            long expectedSiteVersion, Sha256Digest expectedRootHash) {
        String canonical = "release\n" + site.value() + "\n" + project.value() + "\n" + line.value()
                + "\n" + rev + "\n" + expectedSiteVersion + "\n"
                + (expectedRootHash == null ? "-" : expectedRootHash.toHex());
        return Sha256Digest.of(canonical.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 主体解析、授权与站点核对
    // ------------------------------------------------------------------

    private ObjectId requireActor(String principalName) {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory.requireByUsername(principalName).userId();
    }

    private void authorize(ObjectId projectId, ObjectId actorId, Action action) {
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.authorize(projectId, actorId, action);
        }
        if (jdbc != null && !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM project WHERE id = ? AND state = 'ACTIVE')",
                Boolean.class, projectId.toBytes()))) {
            throw new ProjectArchivedException("归档期间成员站暂停访问和发布");
        }
    }

    private DocSite requireSite(ObjectId siteId) {
        return docStore().findSite(siteId)
                .orElseThrow(() -> new DocSiteNotFoundException("文档站点不存在"));
    }

    private DocStore docStore() {
        DocStore store = docStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("DocStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return store;
    }

    private RevisionStore revisionStore() {
        RevisionStore store = revisionStoreProvider == null ? null : revisionStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return store;
    }

    /** P0 受众白名单：只接受 MEMBERS，其余值 422（docs/03 §4.2 成员站）。 */
    private static void requireAudienceMembers(String audience) {
        if (!AUDIENCE_MEMBERS.equals(audience)) {
            throw new ChangeValidationException(FIELD_AUDIENCE, "P0 只支持 MEMBERS 受众");
        }
    }

    private static long requireRev(Long rev) {
        if (rev == null || rev < 0) {
            throw new ChangeValidationException(FIELD_REV, "必须是正整数或 0");
        }
        return rev;
    }

    // ------------------------------------------------------------------
    // 产物读取与完整性校验（P2-01）：当前发布必须 READY，清单与文件摘要须一致
    // ------------------------------------------------------------------

    private byte[] readCurrentReleaseFile(String siteId, String principalName, String fileName) {
        ObjectId site = parseObjectId(siteId, "siteId");
        DocSite existing = requireSite(site);
        authorize(existing.projectId(), requireActor(principalName), Action.CONTRACT_READ);
        ObjectId releaseId = existing.currentReleaseId();
        if (releaseId == null) {
            throw new DocReleaseNotReadyException("站点尚未有成功发布的版本，请稍后再试");
        }
        DocRelease release = docStore().findRelease(releaseId)
                .orElseThrow(() -> new DocReleaseNotReadyException("站点当前发布不存在，请稍后再试"));
        if (release.state() != DocReleaseState.READY) {
            throw new DocReleaseNotReadyException("站点当前发布尚未就绪（" + release.state() + "），请稍后再试");
        }
        Path releaseDir = DocReleaseLayout.artifactDirectory(properties.dataDir(), releaseId, release.artifactId());
        try {
            List<ManifestEntry> entries = readManifestEntries(release, releaseDir);
            ManifestEntry entry = entries.stream()
                    .filter(e -> e.path().equals(fileName))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("发布产物清单未登记文件: " + fileName));
            Path file = releaseDir.resolve(fileName).normalize();
            if (!Files.isRegularFile(file)) {
                throw new DocContentNotFoundException("站点发布产物缺失: " + fileName);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (!Sha256Digest.of(bytes).toHex().equalsIgnoreCase(entry.sha256())) {
                throw new IllegalArgumentException("发布产物完整性校验失败: " + fileName);
            }
            return bytes;
        } catch (IllegalArgumentException e) {
            // 清单缺失/摘要不匹配/文件条目不一致统一按产物不可用 404 处理，不返回损坏内容
            throw new DocContentNotFoundException(e.getMessage());
        } catch (IOException e) {
            throw new UncheckedIOException("读取发布产物失败: " + fileName, e);
        }
    }

    /** 回滚前校验目标发布全部清单产物完整；损坏抛 409 语义冲突且不切站。 */
    private void verifyReleaseIntegrity(DocRelease release) {
        Path releaseDir = DocReleaseLayout.artifactDirectory(properties.dataDir(), release.releaseId(), release.artifactId());
        try {
            List<ManifestEntry> entries = readManifestEntries(release, releaseDir);
            boolean hasDoc = entries.stream().anyMatch(e -> e.path().equals(DocReleaseLayout.FILE_DOC_JSON));
            boolean hasHtml = entries.stream().anyMatch(e -> e.path().equals(DocReleaseLayout.FILE_INDEX_HTML));
            if (!hasDoc || !hasHtml) {
                throw new IllegalArgumentException("产物清单缺少关键文件");
            }
            for (ManifestEntry entry : entries) {
                Path file = releaseDir.resolve(entry.path()).normalize();
                if (!Files.isRegularFile(file)) {
                    throw new IllegalArgumentException("发布产物缺失: " + entry.path());
                }
                byte[] bytes = Files.readAllBytes(file);
                if (!Sha256Digest.of(bytes).toHex().equalsIgnoreCase(entry.sha256())) {
                    throw new IllegalArgumentException("发布产物完整性校验失败: " + entry.path());
                }
            }
        } catch (IllegalArgumentException | IOException e) {
            throw new DocConflictException("目标发布产物不完整或已损坏，禁止回滚: " + e.getMessage());
        }
    }

    /**
     * 读取并校验 manifest.json：文件必须存在、SHA-256 等于发布记录的 manifestHash，
     * 且内容为合法路径的条目数组。
     */
    private static List<ManifestEntry> readManifestEntries(DocRelease release, Path releaseDir) throws IOException {
        if (release.manifestHash() == null) {
            throw new IllegalArgumentException("发布缺少产物清单摘要");
        }
        Path manifestPath = releaseDir.resolve(DocReleaseLayout.FILE_MANIFEST_JSON);
        if (!Files.isRegularFile(manifestPath)) {
            throw new IllegalArgumentException("发布产物清单缺失");
        }
        byte[] manifestBytes = Files.readAllBytes(manifestPath);
        if (!Sha256Digest.of(manifestBytes).equals(release.manifestHash())) {
            throw new IllegalArgumentException("发布产物清单摘要不匹配");
        }
        JsonNode root;
        try {
            root = JSON.readTree(manifestBytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("发布产物清单格式非法", e);
        }
        if (root == null || !root.isArray()) {
            throw new IllegalArgumentException("发布产物清单格式非法");
        }
        Path normalizedDir = releaseDir.normalize();
        List<ManifestEntry> entries = new ArrayList<>();
        for (JsonNode node : root) {
            if (!node.isObject() || !node.path("path").isTextual() || !node.path("sha256").isTextual()) {
                throw new IllegalArgumentException("发布产物清单条目格式非法");
            }
            String path = node.get("path").textValue();
            if (path == null || path.isBlank() || path.contains("..")) {
                throw new IllegalArgumentException("发布产物清单包含非法路径");
            }
            Path resolved = normalizedDir.resolve(path).normalize();
            if (!resolved.startsWith(normalizedDir)) {
                throw new IllegalArgumentException("发布产物清单包含越界路径");
            }
            entries.add(new ManifestEntry(path, node.get("sha256").textValue()));
        }
        return entries;
    }

    // ------------------------------------------------------------------
    // 视图映射
    // ------------------------------------------------------------------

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

    private static DocSiteResponse toResponse(DocSite site) {
        return new DocSiteResponse(site.siteId().value(), site.projectId().value(), site.slug(),
                site.audience(), site.currentReleaseId() == null ? null : site.currentReleaseId().value(),
                site.lockVersion());
    }

    private static DocReleaseResponse toResponse(DocRelease release) {
        return new DocReleaseResponse(release.releaseId().value(), release.siteId().value(),
                release.projectId().value(), release.lineId().value(), release.rev(), release.audience(),
                release.themeVersion(), release.manifestHash() == null ? null : release.manifestHash().toHex(),
                release.state().name(), release.error(), release.creator().value(),
                release.sourceRootHash() == null ? null : release.sourceRootHash().toHex(),
                release.publishSeq(), release.notDeployedReason(), release.buildAttempt());
    }

    /** 产物清单条目（path + 逐文件 SHA-256）。 */
    private record ManifestEntry(String path, String sha256) {
    }
}
