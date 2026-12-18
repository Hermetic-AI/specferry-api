package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.SyncApplyRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingResponse;
import io.specferry.apps.server.api.dto.SyncBindingUpdateRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanResponse;
import io.specferry.apps.server.api.dto.SyncRunResponse;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.SyncBindingNotFoundException;
import io.specferry.apps.server.service.SyncRunNotFoundException;
import io.specferry.apps.server.service.SyncService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.sync.SyncConflictException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：Git 双向同步入口（docs/01 §5）。覆盖认证、409 BASE_EXPIRED、404 绑定/run 不存在、
 * 422 非法对象与 200 响应结构，service 层 mock，不依赖数据库。
 */
@WebMvcTest(SyncController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class SyncApiSliceTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    /** 与项目无关的固定示例值，service 层被 mock，内容不参与校验。 */
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String RUN_ID = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";
    private static final String ROOT_HASH = "ab".repeat(32);
    private static final String PLAN_TOKEN = "cd".repeat(32);
    private static final String BINDING_ID = ObjectId.newId().value();
    private static final String BINDING_BODY = "{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\""
            + LINE_ID + "\",\"ref\":\"refs/heads/main\",\"subdir\":\"\"}";
    private static final String PLAN_BODY = "{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\""
            + LINE_ID + "\"}";
    private static final String APPLY_BODY = "{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\""
            + LINE_ID + "\",\"runId\":\"" + RUN_ID + "\",\"baseRev\":1,\"expectedRev\":2,"
            + "\"planToken\":\"" + PLAN_TOKEN + "\",\"generation\":3,\"localHead\":\"3e4a\","
            + "\"resultRoot\":\"" + ROOT_HASH + "\","
            + "\"changes\":[{\"op\":\"delete\",\"id\":\""
            + ObjectId.newId().value() + "\"}]}";
    private static final String ACK_BODY = "{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\""
            + LINE_ID + "\",\"runId\":\"" + RUN_ID + "\",\"resultHead\":\"c1\",\"rev\":2,"
            + "\"rootHash\":\"" + ROOT_HASH + "\"}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SyncService syncService;

    @Test
    void unauthenticatedPostIsRejectedWithTraceId() throws Exception {
        mvc.perform(post(SyncController.PATH_PLAN)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(PLAN_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void bindDelegatesToServiceAndReturnsBinding() throws Exception {
        when(syncService.createBinding(any(), eq("user"))).thenReturn(binding());

        mvc.perform(post(SyncController.PATH_BINDINGS)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BINDING_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.lineId").value(LINE_ID))
                .andExpect(jsonPath("$.ref").value("refs/heads/main"))
                .andExpect(jsonPath("$.baseRev").value(1))
                .andExpect(jsonPath("$.generation").value(3));
    }

    @Test
    @WithMockUser
    void planDelegatesToServiceAndReturnsPlan() throws Exception {
        SyncPlanResponse plan = new SyncPlanResponse(BINDING_ID, PLAN_TOKEN, 1, ROOT_HASH, 2, ROOT_HASH, 3,
                List.of());
        when(syncService.plan(any(SyncPlanRequestDto.class), eq("user"))).thenReturn(plan);

        mvc.perform(post(SyncController.PATH_PLAN)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(PLAN_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planToken").value(PLAN_TOKEN))
                .andExpect(jsonPath("$.baseRev").value(1))
                .andExpect(jsonPath("$.remoteRev").value(2))
                .andExpect(jsonPath("$.generation").value(3))
                .andExpect(jsonPath("$.changes").isArray());
    }

    @Test
    @WithMockUser
    void applyDelegatesToServiceAndReturnsResult() throws Exception {
        when(syncService.apply(any(SyncApplyRequestDto.class), eq("user")))
                .thenReturn(new ChangeResponse(4L, ROOT_HASH, false));

        mvc.perform(post(SyncController.PATH_APPLY)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(APPLY_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(4))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.replay").value(false));
    }

    @Test
    @WithMockUser
    void baseExpiredIsMappedTo409() throws Exception {
        when(syncService.apply(any(SyncApplyRequestDto.class), any()))
                .thenThrow(new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "绑定基线已推进，请重新 plan"));

        mvc.perform(post(SyncController.PATH_APPLY)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(APPLY_BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED))
                .andExpect(jsonPath("$.message", containsString("重新 plan")));
    }

    @Test
    @WithMockUser
    void missingBindingOnPlanIsMappedTo404() throws Exception {
        when(syncService.plan(any(SyncPlanRequestDto.class), any()))
                .thenThrow(new SyncBindingNotFoundException("同步绑定不存在，请先建立绑定"));

        mvc.perform(post(SyncController.PATH_PLAN)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(PLAN_BODY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void invalidObjectInApplyIsMappedTo422WithFieldError() throws Exception {
        when(syncService.apply(any(SyncApplyRequestDto.class), any()))
                .thenThrow(new ChangeValidationException("changes[0].object.irVersion", "只接受 1"));

        mvc.perform(post(SyncController.PATH_APPLY)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(APPLY_BODY))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("changes[0].object.irVersion"));
    }

    @Test
    @WithMockUser
    void applyWithoutRequiredFieldsIs422ValidationFailed() throws Exception {
        mvc.perform(post(SyncController.PATH_APPLY)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + PROJECT_ID + "\",\"lineId\":\"" + LINE_ID + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[*].field",
                        containsInAnyOrder("runId", "baseRev", "expectedRev", "planToken",
                                "generation", "changes")));
    }

    @Test
    @WithMockUser
    void ackDelegatesToServiceAndReturnsAdvancedBinding() throws Exception {
        when(syncService.ack(any(), eq("user"))).thenReturn(binding());

        mvc.perform(post(SyncController.PATH_ACK)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ACK_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseRev").value(1))
                .andExpect(jsonPath("$.baseRoot").value(ROOT_HASH))
                .andExpect(jsonPath("$.generation").value(3));
    }

    @Test
    @WithMockUser
    void runViewIsReturnedForKnownRun() throws Exception {
        SyncRunResponse view = new SyncRunResponse(RUN_ID, "ACKED", 2, "3e4a", 3L, ROOT_HASH,
                "c1", null);
        when(syncService.run(eq(RUN_ID), eq("user"))).thenReturn(view);

        mvc.perform(get(SyncController.PATH_RUN, RUN_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(RUN_ID))
                .andExpect(jsonPath("$.state").value("ACKED"))
                .andExpect(jsonPath("$.expectedRev").value(2))
                .andExpect(jsonPath("$.resultRev").value(3))
                .andExpect(jsonPath("$.resultRoot").value(ROOT_HASH))
                .andExpect(jsonPath("$.resultHead").value("c1"));
    }

    @Test
    @WithMockUser
    void unknownRunIsMappedTo404() throws Exception {
        when(syncService.run(eq(RUN_ID), any())).thenThrow(new SyncRunNotFoundException("同步 run 不存在"));

        mvc.perform(get(SyncController.PATH_RUN, RUN_ID).with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void listBindingsReturnsBindingsForLine() throws Exception {
        when(syncService.listBindings(eq(PROJECT_ID), eq(LINE_ID), eq("user")))
                .thenReturn(List.of(binding()));

        mvc.perform(get(SyncController.PATH_BINDINGS)
                        .param("projectId", PROJECT_ID)
                        .param("lineId", LINE_ID)
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$[0].lineId").value(LINE_ID))
                .andExpect(jsonPath("$[0].bindingId").value(BINDING_ID))
                .andExpect(jsonPath("$[0].disabled").value(false));
    }

    @Test
    @WithMockUser
    void getBindingReturnsDetail() throws Exception {
        when(syncService.getBinding(eq(BINDING_ID), eq("user"))).thenReturn(binding());

        mvc.perform(get(SyncController.PATH_BINDING, BINDING_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bindingId").value(BINDING_ID))
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.lineId").value(LINE_ID))
                .andExpect(jsonPath("$.ref").value("refs/heads/main"))
                .andExpect(jsonPath("$.subdir").value(""))
                .andExpect(jsonPath("$.disabled").value(false));
    }

    @Test
    @WithMockUser
    void getUnknownBindingIsMappedTo404() throws Exception {
        when(syncService.getBinding(eq(BINDING_ID), any()))
                .thenThrow(new SyncBindingNotFoundException("同步绑定不存在"));

        mvc.perform(get(SyncController.PATH_BINDING, BINDING_ID).with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void patchBindingDelegatesToServiceAndReturnsUpdatedBinding() throws Exception {
        SyncBindingResponse updated = new SyncBindingResponse(PROJECT_ID, LINE_ID,
                "refs/heads/release", "docs", 1L, "c1", ROOT_HASH, 3L, BINDING_ID, false);
        when(syncService.updateBinding(eq(BINDING_ID), any(SyncBindingUpdateRequestDto.class), eq("user")))
                .thenReturn(updated);

        mvc.perform(patch(SyncController.PATH_BINDING, BINDING_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"refs/heads/release\",\"subdir\":\"docs\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value("refs/heads/release"))
                .andExpect(jsonPath("$.subdir").value("docs"))
                .andExpect(jsonPath("$.baseRev").value(1))
                .andExpect(jsonPath("$.generation").value(3))
                .andExpect(jsonPath("$.disabled").value(false));

        ArgumentCaptor<SyncBindingUpdateRequestDto> captor =
                ArgumentCaptor.forClass(SyncBindingUpdateRequestDto.class);
        verify(syncService).updateBinding(eq(BINDING_ID), captor.capture(), eq("user"));
        assertThat(captor.getValue().ref()).isEqualTo("refs/heads/release");
        assertThat(captor.getValue().subdir()).isEqualTo("docs");
    }

    @Test
    @WithMockUser
    void patchBindingWithoutFieldsIsMappedTo422() throws Exception {
        when(syncService.updateBinding(eq(BINDING_ID), any(SyncBindingUpdateRequestDto.class), any()))
                .thenThrow(new ChangeValidationException("ref", "至少需要提供 ref 或 subdir 之一"));

        mvc.perform(patch(SyncController.PATH_BINDING, BINDING_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("ref"));
    }

    @Test
    @WithMockUser
    void patchDisabledBindingIsMappedTo409() throws Exception {
        when(syncService.updateBinding(eq(BINDING_ID), any(SyncBindingUpdateRequestDto.class), any()))
                .thenThrow(new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "同步绑定已禁用，无法更新绑定，请重新绑定后再试"));

        mvc.perform(patch(SyncController.PATH_BINDING, BINDING_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"refs/heads/release\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED))
                .andExpect(jsonPath("$.message", containsString("禁用")));
    }

    @Test
    @WithMockUser
    void deleteBindingDisablesIt() throws Exception {
        when(syncService.disableBinding(eq(BINDING_ID), eq("user"))).thenReturn(disabledBinding());

        mvc.perform(delete(SyncController.PATH_BINDING, BINDING_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bindingId").value(BINDING_ID))
                .andExpect(jsonPath("$.disabled").value(true));
    }

    @Test
    @WithMockUser
    void postBindingDisableDisablesIt() throws Exception {
        when(syncService.disableBinding(eq(BINDING_ID), eq("user"))).thenReturn(disabledBinding());

        mvc.perform(post(SyncController.PATH_BINDING_DISABLE, BINDING_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bindingId").value(BINDING_ID))
                .andExpect(jsonPath("$.disabled").value(true));
    }

    @Test
    @WithMockUser
    void abandonRunReturnsAbandonedViewWithMessage() throws Exception {
        SyncRunResponse view = new SyncRunResponse(RUN_ID, "ABANDONED", 2, "3e4a", 3L, ROOT_HASH,
                null, "abandoned by user", "run 已放弃，请重新 plan 并使用新的 runId");
        when(syncService.abandonRun(eq(RUN_ID), eq("user"))).thenReturn(view);

        mvc.perform(post(SyncController.PATH_RUN_ABANDON, RUN_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(RUN_ID))
                .andExpect(jsonPath("$.state").value("ABANDONED"))
                .andExpect(jsonPath("$.message", containsString("重新 plan")));
    }

    private SyncBindingResponse binding() {
        return new SyncBindingResponse(PROJECT_ID, LINE_ID, "refs/heads/main", "", 1L, "c1",
                ROOT_HASH, 3L, BINDING_ID, false);
    }

    private SyncBindingResponse disabledBinding() {
        return new SyncBindingResponse(PROJECT_ID, LINE_ID, "refs/heads/main", "", 1L, "c1",
                ROOT_HASH, 3L, BINDING_ID, true);
    }
}
