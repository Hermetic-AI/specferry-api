package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.DocReleasePageResponse;
import io.specferry.apps.server.api.dto.DocReleaseResponse;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.DocService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：站点发布历史分页端点 {@code GET /api/v1/sites/{siteId}/releases}（P1-07）。
 */
@WebMvcTest(DocController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class DocReleasePageApiSliceTest {

    private static final String SITE_ID = ObjectId.newId().value();
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private DocService docService;

    private static DocReleaseResponse release(long rev) {
        return new DocReleaseResponse(ObjectId.newId().value(), SITE_ID, PROJECT_ID, LINE_ID, rev, "MEMBERS",
                "p0", null, "READY", null, ObjectId.newId().value());
    }

    @Test
    @WithMockUser
    void defaultPageAndSizeAreApplied() throws Exception {
        when(docService.listReleases(eq(SITE_ID), eq(0), eq(20), eq("user")))
                .thenReturn(new DocReleasePageResponse(List.of(release(3), release(2)), 5L, 0, 20));

        mvc.perform(get(DocController.PATH_RELEASES, SITE_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(5))
                .andExpect(jsonPath("$.items[0].rev").value(3))
                .andExpect(jsonPath("$.items[1].rev").value(2));
    }

    @Test
    @WithMockUser
    void explicitPageAndSizeAreForwarded() throws Exception {
        when(docService.listReleases(eq(SITE_ID), eq(1), eq(10), eq("user")))
                .thenReturn(new DocReleasePageResponse(List.of(release(1)), 11L, 1, 10));

        mvc.perform(get(DocController.PATH_RELEASES, SITE_ID).param("page", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(10))
                .andExpect(jsonPath("$.total").value(11))
                .andExpect(jsonPath("$.items[0].rev").value(1));
    }

    @Test
    @WithMockUser
    void invalidPaginationParametersAreMappedTo422() throws Exception {
        when(docService.listReleases(eq(SITE_ID), anyInt(), anyInt(), eq("user")))
                .thenThrow(new ChangeValidationException("page", "page 必须是非负整数"));

        mvc.perform(get(DocController.PATH_RELEASES, SITE_ID).param("page", "-1"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("page"));
    }
}
