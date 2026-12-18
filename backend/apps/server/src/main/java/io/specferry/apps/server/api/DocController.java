package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.DocCreateReleaseRequestDto;
import io.specferry.apps.server.api.dto.DocReleaseActionRequestDto;
import io.specferry.apps.server.api.dto.DocCreateSiteRequestDto;
import io.specferry.apps.server.api.dto.DocReleasePageResponse;
import io.specferry.apps.server.api.dto.DocReleaseResponse;
import io.specferry.apps.server.api.dto.DocRollbackRequestDto;
import io.specferry.apps.server.api.dto.DocSiteDetailResponse;
import io.specferry.apps.server.api.dto.DocSiteResponse;
import io.specferry.apps.server.service.DocService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 文档站点与发布入口（docs/03 §4.2「发布事务」，P0 成员站）。
 *
 * <p>只做 HTTP 形态适配：请求体经 Bean Validation 校验后交给 {@link DocService}；鉴权
 * （发布 {@code docs.publish}、成员查看 {@code contract.read}）、受众白名单、CAS 并发与
 * 产物读取核对都在 service 与存储中完成。内容端点原样回吐数据目录里的产物文件。
 */
@RestController
public class DocController {

    public static final String PATH_PROJECT_SITES = "/api/v1/projects/{projectId}/sites";

    public static final String PATH_SITE = "/api/v1/sites/{siteId}";

    public static final String PATH_RELEASES = "/api/v1/sites/{siteId}/releases";

    public static final String PATH_ROLLBACK = "/api/v1/sites/{siteId}/rollback";

    public static final String PATH_RELEASE_RETRY = "/api/v1/sites/{siteId}/releases/{releaseId}/retry";

    public static final String PATH_RELEASE_CANCEL = "/api/v1/sites/{siteId}/releases/{releaseId}/cancel";

    public static final String PATH_CONTENT = "/api/v1/sites/{siteId}/content";

    public static final String PATH_INDEX_HTML = "/api/v1/sites/{siteId}/index.html";

    /** 可选幂等键请求头（UUID），建站与创建发布共用。 */
    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private final DocService docService;

    public DocController(DocService docService) {
        this.docService = docService;
    }

    /**
     * 创建文档站点（P0 只收 MEMBERS 受众，其他值 422）。
     *
     * @param projectId      项目 ID
     * @param request        请求体（slug 与受众）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 站点视图（lockVersion 从 0 起）；slug 冲突 409
     */
    @PostMapping(PATH_PROJECT_SITES)
    public DocSiteResponse createSite(
            @PathVariable String projectId,
            @Valid @RequestBody DocCreateSiteRequestDto request,
            @RequestHeader(value = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            Authentication authentication) {
        if (idempotencyKey == null) {
            return docService.createSite(projectId, request, authentication.getName());
        }
        return docService.createSite(projectId, request, authentication.getName(), idempotencyKey);
    }

    /**
     * 项目的站点列表。
     *
     * @param projectId      项目 ID
     * @param authentication 已认证主体（安全链保证存在）
     * @return 站点视图列表，创建时间升序
     */
    @GetMapping(PATH_PROJECT_SITES)
    public List<DocSiteResponse> listSites(@PathVariable String projectId, Authentication authentication) {
        return docService.listSites(projectId, authentication.getName());
    }

    /**
     * 创建一次发布（QUEUED，等待构建 worker 认领）。
     *
     * @param siteId         站点 ID
     * @param request        请求体（项目、协作线、固定 revision 与站点版本）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 发布视图；站点不存在 404，lock_version 不匹配 409
     */
    @PostMapping(PATH_RELEASES)
    public DocReleaseResponse createRelease(
            @PathVariable String siteId,
            @Valid @RequestBody DocCreateReleaseRequestDto request,
            @RequestHeader(value = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            Authentication authentication) {
        if (idempotencyKey == null) {
            return docService.createRelease(siteId, request, authentication.getName());
        }
        return docService.createRelease(siteId, request, authentication.getName(), idempotencyKey);
    }

    /**
     * 站点详情：站点与其全部发布。
     *
     * <p>为兼容既有客户端保持返回全部发布；发布较多时推荐使用分页端点
     * {@code GET /api/v1/sites/{siteId}/releases?page&size}。
     *
     * @param siteId         站点 ID
     * @param authentication 已认证主体（安全链保证存在）
     * @return 站点 + 发布列表；站点不存在 404
     */
    @GetMapping(PATH_SITE)
    public DocSiteDetailResponse siteDetail(@PathVariable String siteId, Authentication authentication) {
        return docService.siteDetail(siteId, authentication.getName());
    }

    /**
     * 站点发布历史分页（P1-07）。
     *
     * @param siteId         站点 ID
     * @param page           页码，从 0 起，默认 0
     * @param size           页大小，默认 20，超过服务端上限（默认 100）时收敛到上限
     * @param authentication 已认证主体（安全链保证存在）
     * @return {items,total,page,size}；站点不存在 404，page/size 非法 422
     */
    @GetMapping(PATH_RELEASES)
    public DocReleasePageResponse listReleases(
            @PathVariable String siteId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            Authentication authentication) {
        return docService.listReleases(siteId, page, size, authentication.getName());
    }

    /**
     * 回滚站点到历史 READY 发布。
     *
     * @param siteId         站点 ID
     * @param request        请求体（目标发布与站点版本）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 切换后的站点视图；目标非 READY 或版本不匹配 409
     */
    @PostMapping(PATH_ROLLBACK)
    public DocSiteResponse rollback(
            @PathVariable String siteId,
            @Valid @RequestBody DocRollbackRequestDto request,
            Authentication authentication) {
        return docService.rollback(siteId, request, authentication.getName());
    }

    /** 人工重试 FAILED 发布（P0-05 运维入口）。 */
    @PostMapping(PATH_RELEASE_RETRY)
    public DocReleaseResponse retryRelease(
            @PathVariable String siteId,
            @PathVariable String releaseId,
            @Valid @RequestBody DocReleaseActionRequestDto request,
            Authentication authentication) {
        return docService.retryRelease(siteId, releaseId, request, authentication.getName());
    }

    /** 人工取消 QUEUED/BUILDING 发布（P0-05 运维入口）。 */
    @PostMapping(PATH_RELEASE_CANCEL)
    public DocReleaseResponse cancelRelease(
            @PathVariable String siteId,
            @PathVariable String releaseId,
            @Valid @RequestBody DocReleaseActionRequestDto request,
            Authentication authentication) {
        return docService.cancelRelease(siteId, releaseId, request, authentication.getName());
    }

    /**
     * 读取站点当前发布的 doc.json（成员站内容）。
     *
     * @param siteId         站点 ID
     * @param authentication 已认证主体（安全链保证存在）
     * @return doc.json 原文；未就绪 409 RELEASE_NOT_READY，产物缺失 404
     */
    @GetMapping(PATH_CONTENT)
    public ResponseEntity<byte[]> content(@PathVariable String siteId, Authentication authentication) {
        byte[] body = docService.content(siteId, authentication.getName());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /**
     * 读取站点当前发布的整页 HTML。
     *
     * @param siteId         站点 ID
     * @param authentication 已认证主体（安全链保证存在）
     * @return index.html 原文（text/html）；未就绪 409 RELEASE_NOT_READY，产物缺失 404
     */
    @GetMapping(PATH_INDEX_HTML)
    public ResponseEntity<byte[]> indexHtml(@PathVariable String siteId, Authentication authentication) {
        byte[] body = docService.indexHtml(siteId, authentication.getName());
        // 渲染产物固定 UTF-8，显式声明避免浏览器按平台缺省字符集解码
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .body(body);
    }
}
