package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.DocCreateReleaseRequestDto;
import io.specferry.apps.server.api.dto.DocCreateSiteRequestDto;
import io.specferry.apps.server.api.dto.DocReleasePageResponse;
import io.specferry.apps.server.api.dto.DocReleaseResponse;
import io.specferry.apps.server.api.dto.DocRollbackRequestDto;
import io.specferry.apps.server.api.dto.DocSiteDetailResponse;
import io.specferry.apps.server.api.dto.DocSiteResponse;

import java.util.List;

/**
 * 文档发布服务（docs/03 §4.2「发布事务」）。
 *
 * <p>把 HTTP 请求翻译为 {@code DocStore} 调用：主体解析（docs/04 §3）、资源级鉴权
 * （发布 {@code docs.publish}、成员查看 {@code contract.read}）、受众与站点归属核对；
 * 建发布与回滚的乐观并发（CAS）由存储在单事务内完成。
 */
public interface DocService {

    /**
     * 创建文档站点（P0 成员站）。
     *
     * @throws io.specferry.apps.server.service.ChangeValidationException audience 非 MEMBERS（422）
     * @throws IllegalStateException                                      slug 冲突（409）
     */
    DocSiteResponse createSite(String projectId, DocCreateSiteRequestDto request, String principalName);

    /**
     * 创建文档站点（可选幂等键）：同键同体返回原站点，同键异体 409。
     * 无幂等键时默认委托旧方法保持兼容。
     */
    default DocSiteResponse createSite(String projectId, DocCreateSiteRequestDto request, String principalName,
            String idempotencyKey) {
        return createSite(projectId, request, principalName);
    }

    /**
     * 项目站点的全部列表。
     */
    List<DocSiteResponse> listSites(String projectId, String principalName);

    /**
     * 创建一次发布（QUEUED，等构建 worker 认领）。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException 站点不存在（404）
     * @throws IllegalStateException                                     lock_version 不匹配（409）
     */
    DocReleaseResponse createRelease(String siteId, DocCreateReleaseRequestDto request, String principalName);

    /**
     * 创建一次发布（可选幂等键）：同键同体返回原发布，同键异体 409。
     * 无幂等键时默认委托旧方法保持兼容。
     */
    default DocReleaseResponse createRelease(String siteId, DocCreateReleaseRequestDto request,
            String principalName, String idempotencyKey) {
        return createRelease(siteId, request, principalName);
    }

    /**
     * 站点详情：站点 + 全部发布。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException 站点不存在（404）
     */
    DocSiteDetailResponse siteDetail(String siteId, String principalName);

    /**
     * 站点发布历史分页（P1-07）：{@code page} 从 0 起，{@code size} 超过服务端上限时收敛到上限。
     * 站点详情 {@link #siteDetail} 保持返回全部发布的旧行为以兼容既有客户端。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException 站点不存在（404）
     * @throws io.specferry.apps.server.service.ChangeValidationException page/size 非法（422）
     */
    DocReleasePageResponse listReleases(String siteId, int page, int size, String principalName);

    /**
     * 回滚站点到历史 READY 发布。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException 站点不存在（404）
     * @throws IllegalStateException                                     目标非 READY 或 lock_version 不匹配（409）
     */
    DocSiteResponse rollback(String siteId, DocRollbackRequestDto request, String principalName);

    /**
     * 人工重试失败发布（P0-05 运维入口）：仅 FAILED 可重试，CAS 站点版本并重新入队。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException    站点不存在（404）
     * @throws io.specferry.apps.server.service.DocReleaseNotFoundException 发布不存在/不属于站点（404）
     * @throws IllegalStateException                                        状态或 lock_version 冲突（409）
     */
    default io.specferry.apps.server.api.dto.DocReleaseResponse retryRelease(String siteId, String releaseId,
            io.specferry.apps.server.api.dto.DocReleaseActionRequestDto request, String principalName) {
        throw new UnsupportedOperationException("retryRelease 未实现");
    }

    /**
     * 人工取消排队/构建中的发布（P0-05 运维入口）：CAS 站点版本并回退发布意图。
     *
     * @throws io.specferry.apps.server.service.DocSiteNotFoundException    站点不存在（404）
     * @throws io.specferry.apps.server.service.DocReleaseNotFoundException 发布不存在/不属于站点（404）
     * @throws IllegalStateException                                        状态或 lock_version 冲突（409）
     */
    default io.specferry.apps.server.api.dto.DocReleaseResponse cancelRelease(String siteId, String releaseId,
            io.specferry.apps.server.api.dto.DocReleaseActionRequestDto request, String principalName) {
        throw new UnsupportedOperationException("cancelRelease 未实现");
    }

    /**
     * 读取站点当前发布的 doc.json（成员站内容）。
     *
     * @throws io.specferry.apps.server.service.DocReleaseNotReadyException 未就绪（409）
     * @throws io.specferry.apps.server.service.DocContentNotFoundException 产物缺失（404）
     */
    byte[] content(String siteId, String principalName);

    /**
     * 读取站点当前发布的 index.html（整页 HTML）。
     *
     * @throws io.specferry.apps.server.service.DocReleaseNotReadyException 未就绪（409）
     * @throws io.specferry.apps.server.service.DocContentNotFoundException 产物缺失（404）
     */
    byte[] indexHtml(String siteId, String principalName);
}
