package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.api.dto.LossView;
import io.specferry.apps.server.api.dto.OpenApiExportFile;
import io.specferry.apps.server.api.dto.OpenApiExportPreview;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ImportExportService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.tooling.formats.ImportLoss;
import io.specferry.tooling.formats.OpenApiParseException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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
 * HTTP 契约：OpenAPI 导入导出入口。覆盖认证、解析失败映射（422 带 pointer）、导入响应结构、
 * 导出 403（RBAC 拒绝语义经 service 传播）与 format=yaml 的 Content-Type；service 层 mock，
 * 不依赖数据库。
 */
@WebMvcTest(ImportExportController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class ImportExportSliceTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    /** 与项目无关的固定示例值，service 层被 mock，内容不参与校验。 */
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String IDEMPOTENCY_KEY = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";
    private static final String ROOT_HASH = "ab".repeat(32);
    private static final byte[] DOCUMENT_BYTES = "{\"openapi\":\"3.0.3\"}".getBytes();

    /** Content-Disposition 请求导出附件时的响应头名。 */
    private static final String HEADER_CONTENT_DISPOSITION = "Content-Disposition";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ImportExportService importExportService;

    @Test
    void unauthenticatedImportIsRejectedWithTraceId() throws Exception {
        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void cannotImportWithoutReview() throws Exception {
        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(DOCUMENT_BYTES))
                .andExpect(status().isUnprocessableEntity());
        org.mockito.Mockito.verifyNoInteractions(importExportService);
    }

    @Test
    @WithMockUser
    void importReturnsRevisionCountsAndLosses() throws Exception {
        ImportOpenApiResponse response = new ImportOpenApiResponse(42L, ROOT_HASH, false,
                new ImportOpenApiResponse.Counts(3, 1, 2, true),
                List.of(new LossView(ImportLoss.SEVERITY_WARNING, null, "/webhooks",
                        "WEBHOOKS_UNSUPPORTED", "webhooks 段不在 P0 转换范围")),
                null);
        when(importExportService.importOpenApi(eq(PROJECT_ID), eq(LINE_ID), eq(IDEMPOTENCY_KEY),
                any(), eq("user"), eq(false), eq(0L), eq("preview"))).thenReturn(response);

        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(42))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.replay").value(false))
                .andExpect(jsonPath("$.counts.operations").value(3))
                .andExpect(jsonPath("$.counts.schemas").value(1))
                .andExpect(jsonPath("$.counts.folders").value(2))
                .andExpect(jsonPath("$.counts.hasSettings").value(true))
                .andExpect(jsonPath("$.losses[0].severity").value(ImportLoss.SEVERITY_WARNING))
                .andExpect(jsonPath("$.losses[0].pointer").value("/webhooks"))
                .andExpect(jsonPath("$.warning").doesNotExist());
    }

    @Test
    @WithMockUser
    void importWithBlockedLossesCarriesWarning() throws Exception {
        ImportOpenApiResponse response = new ImportOpenApiResponse(1L, ROOT_HASH, false,
                new ImportOpenApiResponse.Counts(2, 0, 0, true),
                List.of(new LossView(ImportLoss.SEVERITY_BLOCKED, "3b241101-e2bb-4255-8caf-4136c566a962",
                        "", "DUPLICATE_PATH_METHOD", "相同 path+method 变体须选取或拆分")),
                "文档包含 1 条阻断级损失");
        when(importExportService.importOpenApi(any(), any(), any(), any(), any(), anyBoolean(), eq(0L), eq("preview")))
                .thenReturn(response);

        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.warning", containsString("阻断级损失")))
                .andExpect(jsonPath("$.losses[0].severity").value(ImportLoss.SEVERITY_BLOCKED));
    }

    @Test
    @WithMockUser
    void parseFailureMapsTo422WithPointerInMessage() throws Exception {
        when(importExportService.importOpenApi(any(), any(), any(), any(), any(), anyBoolean(), eq(0L), eq("preview")))
                .thenThrow(new OpenApiParseException("/paths", "缺少 paths 字段（OpenAPI 3.x 必需）"));

        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.MALFORMED_REQUEST))
                .andExpect(jsonPath("$.message", containsString("/paths")));
    }

    @Test
    @WithMockUser
    void importAllowLossyQueryParamIsForwarded() throws Exception {
        ImportOpenApiResponse response = new ImportOpenApiResponse(2L, ROOT_HASH, false,
                new ImportOpenApiResponse.Counts(1, 0, 0, true), List.of(), null, false);
        when(importExportService.importOpenApi(eq(PROJECT_ID), eq(LINE_ID), eq(IDEMPOTENCY_KEY),
                any(), eq("user"), eq(true), eq(0L), eq("preview"))).thenReturn(response);

        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .param("allowLossy", "true")
                        .with(csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(2))
                .andExpect(jsonPath("$.noop").value(false));
    }

    @Test
    @WithMockUser
    void previewReturnsBaseRevChangesConflictsAndLosses() throws Exception {
        ImportOpenApiResponse.Preview preview = new ImportOpenApiResponse.Preview(3L, ROOT_HASH,
                List.of(new ImportOpenApiResponse.PreviewChange("add", ObjectId.newId().value(),
                        "operation", "key=GET /orders")),
                List.of(),
                List.of(new LossView(ImportLoss.SEVERITY_WARNING, null, "/webhooks",
                        "WEBHOOKS_UNSUPPORTED", "webhooks 段不在 P0 转换范围")),
                null);
        when(importExportService.previewOpenApi(eq(PROJECT_ID), eq(LINE_ID), any(), eq("user")))
                .thenReturn(preview);

        mvc.perform(post(ImportExportController.PATH_IMPORT_PREVIEW, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseRev").value(3))
                .andExpect(jsonPath("$.baseRootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.changes[0].action").value("add"))
                .andExpect(jsonPath("$.conflicts").isArray())
                .andExpect(jsonPath("$.losses[0].reason").value("WEBHOOKS_UNSUPPORTED"));
    }

    @Test
    @WithMockUser
    void missingIdempotencyKeyHeaderReturns422MalformedRequest() throws Exception {
        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.MALFORMED_REQUEST));
    }

    @Test
    @WithMockUser
    void importWithoutCsrfTokenIsForbidden() throws Exception {
        mvc.perform(post(ImportExportController.PATH_IMPORT, PROJECT_ID, LINE_ID)
                        .queryParam("expectedRev", "0").queryParam("planToken", "preview")
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(DOCUMENT_BYTES))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser
    void exportDeniedByGuardMapsTo403() throws Exception {
        // RBAC 拒绝（ProjectAccessGuard 抛 AccessDeniedException）经 service 直接向上传播
        when(importExportService.exportOpenApi(any(), any(), any(), any()))
                .thenThrow(new AccessDeniedException("没有执行该操作的权限"));

        mvc.perform(get(ImportExportController.PATH_EXPORT, PROJECT_ID, LINE_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));
    }

    @Test
    void exportPreviewDoesNotRevealObjectNamesToAnonymousUsers() throws Exception {
        mvc.perform(get(ImportExportController.PATH_EXPORT + "/preview", PROJECT_ID, LINE_ID))
                .andExpect(status().isUnauthorized());
        org.mockito.Mockito.verifyNoInteractions(importExportService);
    }

    @Test
    @WithMockUser
    void previewAndDownloadForwardTheReviewedRevisionAndObjectIdentity() throws Exception {
        String path = ImportExportController.PATH_EXPORT;
        String id = ObjectId.newId().value();
        var selection = new OpenApiExportPreview.Selection(7L, List.of(id));
        String body = "{\"expectedRev\":7,\"keep\":[\"" + id + "\"]}";
        var candidates = List.of(new OpenApiExportPreview.Candidate(id, "同名"),
                new OpenApiExportPreview.Candidate(ObjectId.newId().value(), "同名"));
        var conflicts = List.of(new OpenApiExportPreview.Conflict("GET", "/orders", candidates));
        when(importExportService.previewExport(PROJECT_ID, LINE_ID, "user", null))
                .thenReturn(new OpenApiExportPreview(7L, conflicts, List.of(
                        new LossView("blocked", null, "", "DUPLICATE_PATH_METHOD", "选择保留项"))));
        mvc.perform(get(path + "/preview", PROJECT_ID, LINE_ID))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(7))
                .andExpect(jsonPath("$.conflicts[0].candidates[0].id").value(id))
                .andExpect(jsonPath("$.losses[0].severity").value("blocked"));
        when(importExportService.previewExport(PROJECT_ID, LINE_ID, "user", selection))
                .thenReturn(new OpenApiExportPreview(7L, conflicts, List.of(
                        new LossView("warning", candidates.get(1).id(), "", "DUPLICATE_PATH_METHOD", "未导出"))));
        mvc.perform(post(path + "/preview", PROJECT_ID, LINE_ID).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.losses[0].objectId").value(candidates.get(1).id()));
        when(importExportService.exportOpenApi(PROJECT_ID, LINE_ID, "yaml", "user", selection))
                .thenReturn(new OpenApiExportFile("openapi: 3.1.0", "application/yaml", "openapi.yaml", 1));
        mvc.perform(post(path, PROJECT_ID, LINE_ID).param("format", "yaml").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(header().string(ImportExportController.EXPORT_WARNINGS_HEADER, "1"))
                .andExpect(content().string("openapi: 3.1.0"));
    }

    @Test
    @WithMockUser
    void exportJsonReturnsAttachmentWithWarningsHeader() throws Exception {
        when(importExportService.exportOpenApi(eq(PROJECT_ID), eq(LINE_ID), eq("json"), eq("user")))
                .thenReturn(new OpenApiExportFile("{\"openapi\":\"3.0.3\"}",
                        MediaType.APPLICATION_JSON_VALUE, "openapi.json", 2));

        mvc.perform(get(ImportExportController.PATH_EXPORT, PROJECT_ID, LINE_ID))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string(HEADER_CONTENT_DISPOSITION, containsString("openapi.json")))
                .andExpect(header().string(ImportExportController.EXPORT_WARNINGS_HEADER, "2"))
                .andExpect(content().string("{\"openapi\":\"3.0.3\"}"));
    }

    @Test
    @WithMockUser
    void exportYamlReturnsYamlContentType() throws Exception {
        when(importExportService.exportOpenApi(eq(PROJECT_ID), eq(LINE_ID), eq("yaml"), eq("user")))
                .thenReturn(new OpenApiExportFile("openapi: 3.0.3",
                        "application/yaml", "openapi.yaml", 0));

        mvc.perform(get(ImportExportController.PATH_EXPORT, PROJECT_ID, LINE_ID)
                        .param("format", "yaml"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/yaml"))
                .andExpect(header().string(HEADER_CONTENT_DISPOSITION, containsString("openapi.yaml")))
                .andExpect(header().doesNotExist(ImportExportController.EXPORT_WARNINGS_HEADER))
                .andExpect(content().string("openapi: 3.0.3"));
    }
}
