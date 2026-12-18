package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.AuditEventView;
import io.specferry.apps.server.api.dto.AuditPageResponse;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.AuditQueryService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 审计查询入口 HTTP 契约（P1-04）：认证、分页响应形状、查询参数绑定（含 ISO Instant 时间区间）
 * 与参数校验错误映射。service 层 mock，不依赖数据库。
 */
@WebMvcTest(AuditController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class AuditApiSliceTest {

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String WORKSPACE_ID = ObjectId.newId().value();
    private static final String EVENT_ID = ObjectId.newId().value();
    private static final String ACTOR_ID = ObjectId.newId().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private AuditQueryService auditQueryService;

    @Test
    void unauthenticatedAuditQueryIsRejected() throws Exception {
        mvc.perform(get(AuditController.PATH_AUDITS))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    @WithMockUser
    void listAuditsReturnsPageShape() throws Exception {
        Instant createdAt = Instant.parse("2026-12-17T01:02:03Z");
        when(auditQueryService.query(any(AuditQueryService.AuditFilter.class), eq("user")))
                .thenReturn(new AuditPageResponse(List.of(new AuditEventView(
                        EVENT_ID, WORKSPACE_ID, PROJECT_ID, ACTOR_ID, "project.create", "project",
                        PROJECT_ID, "ALLOW", "PROJECT_CREATED", "trace-1", createdAt)), 1L, 0, 20));

        mvc.perform(get(AuditController.PATH_AUDITS).param("projectId", PROJECT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.items[0].eventId").value(EVENT_ID))
                .andExpect(jsonPath("$.items[0].workspaceId").value(WORKSPACE_ID))
                .andExpect(jsonPath("$.items[0].projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.items[0].actorId").value(ACTOR_ID))
                .andExpect(jsonPath("$.items[0].action").value("project.create"))
                .andExpect(jsonPath("$.items[0].resourceType").value("project"))
                .andExpect(jsonPath("$.items[0].decision").value("ALLOW"))
                .andExpect(jsonPath("$.items[0].reasonCode").value("PROJECT_CREATED"))
                .andExpect(jsonPath("$.items[0].traceId").value("trace-1"));
    }

    @Test
    @WithMockUser
    void listAuditsBindsAllFilters() throws Exception {
        when(auditQueryService.query(any(AuditQueryService.AuditFilter.class), eq("user")))
                .thenReturn(new AuditPageResponse(List.of(), 0L, 1, 50));

        mvc.perform(get(AuditController.PATH_AUDITS)
                        .param("projectId", PROJECT_ID)
                        .param("workspaceId", WORKSPACE_ID)
                        .param("actorId", ACTOR_ID)
                        .param("action", "member.grant")
                        .param("resourceType", "member")
                        .param("resourceId", ACTOR_ID)
                        .param("traceId", "trace-1")
                        .param("from", "2026-01-01T00:00:00Z")
                        .param("to", "2026-12-31T23:59:59Z")
                        .param("page", "1")
                        .param("size", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(50));

        ArgumentCaptor<AuditQueryService.AuditFilter> captor =
                ArgumentCaptor.forClass(AuditQueryService.AuditFilter.class);
        verify(auditQueryService).query(captor.capture(), eq("user"));
        AuditQueryService.AuditFilter filter = captor.getValue();
        assertThat(filter.projectId()).isEqualTo(PROJECT_ID);
        assertThat(filter.workspaceId()).isEqualTo(WORKSPACE_ID);
        assertThat(filter.actorId()).isEqualTo(ACTOR_ID);
        assertThat(filter.action()).isEqualTo("member.grant");
        assertThat(filter.resourceType()).isEqualTo("member");
        assertThat(filter.resourceId()).isEqualTo(ACTOR_ID);
        assertThat(filter.traceId()).isEqualTo("trace-1");
        assertThat(filter.from()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(filter.to()).isEqualTo(Instant.parse("2026-12-31T23:59:59Z"));
        assertThat(filter.page()).isEqualTo(1);
        assertThat(filter.size()).isEqualTo(50);
    }

    @Test
    @WithMockUser
    void invalidFromFormatMapsTo422WithField() throws Exception {
        mvc.perform(get(AuditController.PATH_AUDITS).param("from", "not-a-time"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("from"));
    }

    @Test
    @WithMockUser
    void invalidSizeMapsTo422WithField() throws Exception {
        when(auditQueryService.query(any(AuditQueryService.AuditFilter.class), eq("user")))
                .thenThrow(new ChangeValidationException("size", "size 不能超过 100"));

        mvc.perform(get(AuditController.PATH_AUDITS).param("size", "200"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("size"));
    }
}
