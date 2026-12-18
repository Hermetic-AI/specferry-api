package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.RevisionConflict;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：变更提交入口（docs/01 §4）。覆盖认证、CSRF、请求体校验、幂等键缺失与冲突映射，
 * service 层 mock，不依赖数据库。
 */
@WebMvcTest(ChangeController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class ChangeApiSliceTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    /** 与项目无关的固定示例值，service 层被 mock，内容不参与校验。 */
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String IDEMPOTENCY_KEY = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";
    private static final String ROOT_HASH = "ab".repeat(32);
    private static final String VALID_BODY = "{\"expectedRev\":7,\"changes\":[{\"op\":\"upsert\",\"object\":"
            + "{\"irVersion\":1,\"id\":\"3b241101-e2bb-4255-8caf-4136c566a962\",\"kind\":\"document\","
            + "\"parentId\":null,\"orderKey\":\"0001\",\"title\":\"文档\"}}]}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ChangeService changeService;

    @Test
    void unauthenticatedPostIsRejectedWithTraceId() throws Exception {
        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void submitDelegatesToServiceAndReturnsResponse() throws Exception {
        when(changeService.submit(eq(PROJECT_ID), eq(LINE_ID), eq(IDEMPOTENCY_KEY), any(ChangeRequestDto.class),
                eq("user")))
                .thenReturn(new ChangeResponse(42L, ROOT_HASH, false));

        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(42))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.replay").value(false));
    }

    @Test
    @WithMockUser
    void revisionConflictIsMappedTo409WithCurrentRev() throws Exception {
        when(changeService.submit(any(), any(), any(), any(), any()))
                .thenThrow(new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, 41));

        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.EXPECTED_REV_MISMATCH))
                .andExpect(jsonPath("$.message", containsString("41")));
    }

    @Test
    @WithMockUser
    void missingIdempotencyKeyHeaderReturns422MalformedRequest() throws Exception {
        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.MALFORMED_REQUEST));
    }

    @Test
    @WithMockUser
    void missingExpectedRevReturns422ValidationFailed() throws Exception {
        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changes\":[{\"op\":\"upsert\"}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("expectedRev"))
                .andExpect(jsonPath("$.errors[0].code").value("NotNull"));
    }

    @Test
    @WithMockUser
    void postWithoutCsrfTokenIsForbidden() throws Exception {
        mvc.perform(post(ChangeController.PATH, PROJECT_ID, LINE_ID)
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isForbidden());
    }
}
