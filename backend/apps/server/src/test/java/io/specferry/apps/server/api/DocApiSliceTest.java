package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.DocCreateSiteRequestDto;
import io.specferry.apps.server.api.dto.DocReleaseResponse;
import io.specferry.apps.server.api.dto.DocSiteDetailResponse;
import io.specferry.apps.server.api.dto.DocSiteResponse;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.DocReleaseNotReadyException;
import io.specferry.apps.server.service.DocSiteNotFoundException;
import io.specferry.apps.server.service.DocService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：文档站点与发布入口（docs/03 §4.2）。覆盖认证、409 RELEASE_NOT_READY、404 站点不存在、
 * 422 受众白名单与必填校验、200 响应结构（site / release / 内容与 index.html），service 层 mock，
 * 不依赖数据库。
 */
@WebMvcTest(DocController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class DocApiSliceTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    /** 与项目无关的固定示例值，service 层被 mock，内容不参与校验。 */
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String SITE_ID = ObjectId.newId().value();
    private static final String RELEASE_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String MANIFEST_HASH = "ab".repeat(32);

    private static final String CREATE_SITE_BODY = "{\"slug\":\"team-docs\",\"audience\":\"MEMBERS\"}";
    private static final String CREATE_SITE_BAD_AUDIENCE_BODY = "{\"slug\":\"team-docs\",\"audience\":\"PUBLIC\"}";
    private static final String CREATE_RELEASE_BODY = "{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\""
            + LINE_ID + "\",\"rev\":3,\"expectedSiteVersion\":0}";
    private static final String ROLLBACK_BODY = "{\"releaseId\":\"" + RELEASE_ID
            + "\",\"expectedSiteVersion\":2}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private DocService docService;

    @Test
    void unauthenticatedPostIsRejectedWithTraceId() throws Exception {
        mvc.perform(post(DocController.PATH_PROJECT_SITES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_SITE_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void createSiteDelegatesToServiceAndReturnsSite() throws Exception {
        when(docService.createSite(eq(PROJECT_ID), any(DocCreateSiteRequestDto.class), eq("user")))
                .thenReturn(site());

        mvc.perform(post(DocController.PATH_PROJECT_SITES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_SITE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.siteId").value(SITE_ID))
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.slug").value("team-docs"))
                .andExpect(jsonPath("$.audience").value("MEMBERS"))
                .andExpect(jsonPath("$.currentReleaseId").doesNotExist())
                .andExpect(jsonPath("$.lockVersion").value(2));
    }

    @Test
    @WithMockUser
    void nonMembersAudienceIsMappedTo422() throws Exception {
        when(docService.createSite(eq(PROJECT_ID), any(DocCreateSiteRequestDto.class), any()))
                .thenThrow(new ChangeValidationException("audience", "P0 只支持 MEMBERS 受众"));

        mvc.perform(post(DocController.PATH_PROJECT_SITES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_SITE_BAD_AUDIENCE_BODY))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("audience"));
    }

    @Test
    @WithMockUser
    void createSiteWithoutSlugIs422ValidationFailed() throws Exception {
        mvc.perform(post(DocController.PATH_PROJECT_SITES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"audience\":\"MEMBERS\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("slug"));
    }

    @Test
    @WithMockUser
    void listSitesReturnsArray() throws Exception {
        when(docService.listSites(eq(PROJECT_ID), eq("user"))).thenReturn(List.of(site()));

        mvc.perform(get(DocController.PATH_PROJECT_SITES, PROJECT_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].siteId").value(SITE_ID))
                .andExpect(jsonPath("$[0].slug").value("team-docs"));
    }

    @Test
    @WithMockUser
    void createReleaseDelegatesToServiceAndReturnsRelease() throws Exception {
        when(docService.createRelease(eq(SITE_ID), any(), eq("user"))).thenReturn(release());

        mvc.perform(post(DocController.PATH_RELEASES, SITE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_RELEASE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.releaseId").value(RELEASE_ID))
                .andExpect(jsonPath("$.siteId").value(SITE_ID))
                .andExpect(jsonPath("$.rev").value(3))
                .andExpect(jsonPath("$.state").value("QUEUED"))
                .andExpect(jsonPath("$.themeVersion").value("p0"))
                .andExpect(jsonPath("$.manifestHash").doesNotExist());
    }

    @Test
    @WithMockUser
    void createReleaseWithIdempotencyKeyDelegatesToIdempotentOverload() throws Exception {
        String idempotencyKey = "11111111-1111-4111-8111-111111111111";
        when(docService.createRelease(eq(SITE_ID), any(), eq("user"), eq(idempotencyKey))).thenReturn(release());

        mvc.perform(post(DocController.PATH_RELEASES, SITE_ID)
                        .with(csrf())
                        .header(DocController.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_RELEASE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.releaseId").value(RELEASE_ID));
    }

    @Test
    @WithMockUser
    void siteDetailReturnsSiteAndReleases() throws Exception {
        when(docService.siteDetail(eq(SITE_ID), eq("user")))
                .thenReturn(new DocSiteDetailResponse(publishedSite(), List.of(release())));

        mvc.perform(get(DocController.PATH_SITE, SITE_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.site.siteId").value(SITE_ID))
                .andExpect(jsonPath("$.site.currentReleaseId").value(RELEASE_ID))
                .andExpect(jsonPath("$.releases[0].releaseId").value(RELEASE_ID))
                .andExpect(jsonPath("$.releases[0].state").value("QUEUED"));
    }

    @Test
    @WithMockUser
    void unknownSiteIsMappedTo404() throws Exception {
        when(docService.siteDetail(eq(SITE_ID), any()))
                .thenThrow(new DocSiteNotFoundException("文档站点不存在"));

        mvc.perform(get(DocController.PATH_SITE, SITE_ID).with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void rollbackDelegatesToServiceAndReturnsSite() throws Exception {
        when(docService.rollback(eq(SITE_ID), any(), eq("user")))
                .thenReturn(new DocSiteResponse(SITE_ID, PROJECT_ID, "team-docs", "MEMBERS",
                        RELEASE_ID, 3));

        mvc.perform(post(DocController.PATH_ROLLBACK, SITE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ROLLBACK_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.siteId").value(SITE_ID))
                .andExpect(jsonPath("$.currentReleaseId").value(RELEASE_ID))
                .andExpect(jsonPath("$.lockVersion").value(3));
    }

    @Test
    @WithMockUser
    void contentNotReadyIsMappedTo409ReleaseNotReady() throws Exception {
        when(docService.content(eq(SITE_ID), any()))
                .thenThrow(new DocReleaseNotReadyException("站点当前发布尚未就绪，请稍后再试"));

        mvc.perform(get(DocController.PATH_CONTENT, SITE_ID).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.RELEASE_NOT_READY));
    }

    @Test
    @WithMockUser
    void contentReturnsDocJson() throws Exception {
        byte[] docJson = "{\"title\":\"team-docs\",\"sourceRev\":\"3\",\"sections\":[]}"
                .getBytes(StandardCharsets.UTF_8);
        when(docService.content(eq(SITE_ID), eq("user"))).thenReturn(docJson);

        mvc.perform(get(DocController.PATH_CONTENT, SITE_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"title\":\"team-docs\",\"sourceRev\":\"3\",\"sections\":[]}"));
    }

    @Test
    @WithMockUser
    void indexHtmlReturnsHtmlContentType() throws Exception {
        String html = "<!DOCTYPE html>\n<html lang=\"zh-CN\"><body><h1>team-docs</h1></body></html>";
        when(docService.indexHtml(eq(SITE_ID), eq("user"))).thenReturn(html.getBytes(StandardCharsets.UTF_8));

        mvc.perform(get(DocController.PATH_INDEX_HTML, SITE_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("<!DOCTYPE html>")));
    }

    /** 未发布过的站点（currentReleaseId 为 null）。 */
    private static DocSiteResponse site() {
        return new DocSiteResponse(SITE_ID, PROJECT_ID, "team-docs", "MEMBERS", null, 2);
    }

    /** 已有生效发布的站点。 */
    private static DocSiteResponse publishedSite() {
        return new DocSiteResponse(SITE_ID, PROJECT_ID, "team-docs", "MEMBERS", RELEASE_ID, 2);
    }

    private static DocReleaseResponse release() {
        return new DocReleaseResponse(RELEASE_ID, SITE_ID, PROJECT_ID, LINE_ID, 3, "MEMBERS", "p0",
                null, "QUEUED", null, ObjectId.newId().value());
    }

}
