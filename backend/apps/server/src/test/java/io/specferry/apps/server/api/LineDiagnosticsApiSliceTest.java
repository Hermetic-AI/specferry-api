package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.DuplicateSettingsConflict;
import io.specferry.apps.server.api.dto.LineDiagnosticsResponse;
import io.specferry.apps.server.api.dto.RepairDuplicateSettingsRequestDto;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LineDiagnosticsService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.RevisionConflict;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：协作线诊断与重复 SETTINGS 修复入口（09-B01/10-B01）。
 *
 * <p>覆盖认证、GET 诊断响应结构与 404/403 映射、POST 幂等键缺失/请求体校验/CSRF/409 冲突映射；
 * service 层 mock，不依赖数据库。
 */
@WebMvcTest(LineDiagnosticsController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class LineDiagnosticsApiSliceTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String KEEP_OBJECT_ID = ObjectId.newId().value();
    private static final String IDEMPOTENCY_KEY = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";
    private static final String ROOT_HASH = "ab".repeat(32);
    private static final String REPAIR_BODY = "{\"keepObjectId\":\"" + KEEP_OBJECT_ID + "\",\"expectedRev\":5}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private LineDiagnosticsService lineDiagnosticsService;

    @Test
    void unauthenticatedDiagnoseIsRejectedWithTraceId() throws Exception {
        mvc.perform(get(LineDiagnosticsController.PATH, PROJECT_ID, LINE_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void diagnoseDelegatesToServiceAndReturnsDiagnostics() throws Exception {
        DuplicateSettingsConflict conflict = DuplicateSettingsConflict.duplicateSettings(
                "发现 2 个活动的 SETTINGS 对象",
                List.of(new DuplicateSettingsConflict.Candidate(KEEP_OBJECT_ID, 5L, "保留项", true),
                        new DuplicateSettingsConflict.Candidate(ObjectId.newId().value(), 3L, "重复项", false)));
        LineDiagnosticsResponse response = new LineDiagnosticsResponse(PROJECT_ID, LINE_ID, 7L, ROOT_HASH, false,
                List.of(conflict), "/api/v1/projects/" + PROJECT_ID + "/lines/" + LINE_ID
                        + "/diagnostics/repair-duplicate-settings", "确认要保留的 SETTINGS 后调用修复端点");
        when(lineDiagnosticsService.diagnose(PROJECT_ID, LINE_ID, "user")).thenReturn(response);

        mvc.perform(get(LineDiagnosticsController.PATH, PROJECT_ID, LINE_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.lineId").value(LINE_ID))
                .andExpect(jsonPath("$.headRev").value(7))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.healthy").value(false))
                .andExpect(jsonPath("$.conflicts[0].type").value(DuplicateSettingsConflict.TYPE_DUPLICATE_SETTINGS))
                .andExpect(jsonPath("$.conflicts[0].message", containsString("SETTINGS")))
                .andExpect(jsonPath("$.conflicts[0].candidates[0].objectId").value(KEEP_OBJECT_ID))
                .andExpect(jsonPath("$.conflicts[0].candidates[0].rev").value(5))
                .andExpect(jsonPath("$.conflicts[0].candidates[0].title").value("保留项"))
                .andExpect(jsonPath("$.conflicts[0].candidates[0].recommendedKeep").value(true))
                .andExpect(jsonPath("$.repairEndpoint", containsString("repair-duplicate-settings")))
                .andExpect(jsonPath("$.repairHint", containsString("SETTINGS")));
    }

    @Test
    @WithMockUser
    void diagnoseMissingLineMapsTo404() throws Exception {
        when(lineDiagnosticsService.diagnose(eq(PROJECT_ID), eq(LINE_ID), eq("user")))
                .thenThrow(new LineNotFoundException(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)));

        mvc.perform(get(LineDiagnosticsController.PATH, PROJECT_ID, LINE_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void diagnoseDeniedMapsTo403() throws Exception {
        when(lineDiagnosticsService.diagnose(any(), any(), any()))
                .thenThrow(new AccessDeniedException("没有执行该操作的权限"));

        mvc.perform(get(LineDiagnosticsController.PATH, PROJECT_ID, LINE_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));
    }

    @Test
    void unauthenticatedRepairIsRejectedWithTraceId() throws Exception {
        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void repairDelegatesToServiceAndReturnsChangeResponse() throws Exception {
        when(lineDiagnosticsService.repairDuplicateSettings(eq(PROJECT_ID), eq(LINE_ID), eq(IDEMPOTENCY_KEY),
                any(RepairDuplicateSettingsRequestDto.class), eq("user")))
                .thenReturn(new ChangeResponse(6L, ROOT_HASH, false, 6L, ROOT_HASH));

        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(6))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.replay").value(false))
                .andExpect(jsonPath("$.currentRev").value(6))
                .andExpect(jsonPath("$.currentRootHash").value(ROOT_HASH));

        ArgumentCaptor<RepairDuplicateSettingsRequestDto> captor =
                ArgumentCaptor.forClass(RepairDuplicateSettingsRequestDto.class);
        verify(lineDiagnosticsService).repairDuplicateSettings(eq(PROJECT_ID), eq(LINE_ID),
                eq(IDEMPOTENCY_KEY), captor.capture(), eq("user"));
        assertThat(captor.getValue().keepObjectId()).isEqualTo(KEEP_OBJECT_ID);
        assertThat(captor.getValue().expectedRev()).isEqualTo(5L);
    }

    @Test
    @WithMockUser
    void repairMissingIdempotencyKeyHeaderReturns422MalformedRequest() throws Exception {
        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.MALFORMED_REQUEST));
    }

    @Test
    @WithMockUser
    void repairMissingKeepObjectIdReturns422ValidationFailed() throws Exception {
        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRev\":5}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("keepObjectId"))
                .andExpect(jsonPath("$.errors[0].code").value("NotBlank"));
    }

    @Test
    @WithMockUser
    void repairMissingExpectedRevReturns422ValidationFailed() throws Exception {
        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"keepObjectId\":\"" + KEEP_OBJECT_ID + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("expectedRev"))
                .andExpect(jsonPath("$.errors[0].code").value("NotNull"));
    }

    @Test
    @WithMockUser
    void repairWithoutCsrfTokenIsForbidden() throws Exception {
        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser
    void repairValidationFailureMapsTo422() throws Exception {
        when(lineDiagnosticsService.repairDuplicateSettings(any(), any(), any(), any(), any()))
                .thenThrow(new ChangeValidationException("keepObjectId", "keepObjectId 不在当前活动 SETTINGS 中"));

        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("keepObjectId"));
    }

    @Test
    @WithMockUser
    void repairExpectedRevMismatchMapsTo409() throws Exception {
        when(lineDiagnosticsService.repairDuplicateSettings(any(), any(), any(), any(), any()))
                .thenThrow(new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, 8L));

        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.EXPECTED_REV_MISMATCH))
                .andExpect(jsonPath("$.message", containsString("8")));
    }

    @Test
    @WithMockUser
    void repairDeniedMapsTo403() throws Exception {
        when(lineDiagnosticsService.repairDuplicateSettings(any(), any(), any(), any(), any()))
                .thenThrow(new AccessDeniedException("没有执行该操作的权限"));

        mvc.perform(post(LineDiagnosticsController.PATH_REPAIR_DUPLICATE_SETTINGS, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(LineDiagnosticsController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(REPAIR_BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));
    }
}
