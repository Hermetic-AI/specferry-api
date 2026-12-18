package io.specferry.apps.server;

import io.specferry.apps.server.api.ApiError;
import io.specferry.apps.server.api.GlobalExceptionHandler;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.web.MetaController;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：公开的 meta、未登录拒绝、校验失败 422、统一错误体与追踪 ID。不依赖数据库。
 */
@WebMvcTest(controllers = MetaController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class, MetaEndpointTest.TestBeans.class})
class MetaEndpointTest {

    private static final String TRACE_ID = "^[0-9a-f]{32}$";

    @Autowired
    private MockMvc mvc;

    @TestConfiguration
    static class TestBeans {

        @Bean
        BuildProperties buildProperties() {
            Properties properties = new Properties();
            properties.put("version", "9.9-test");
            return new BuildProperties(properties);
        }

        /** 仅用于验证校验失败与 CSRF 的路由，不属于产品接口。 */
        @RestController
        static class EchoEndpoint {

            @PostMapping("/test/echo")
            EchoRequest echo(@Valid @RequestBody EchoRequest request) {
                return request;
            }
        }
    }

    record EchoRequest(@NotBlank String name) {
    }

    @Test
    void metaIsPublicAndReportsVersion() throws Exception {
        mvc.perform(get(MetaController.PATH))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.name").value("SpecFerry"))
                .andExpect(jsonPath("$.version").value("9.9-test"))
                .andExpect(jsonPath("$.apiVersion").value("v1"));
    }

    @Test
    void protectedApiIsRejectedWithUnifiedErrorBody() throws Exception {
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED))
                .andExpect(jsonPath("$.traceId", matchesPattern(TRACE_ID)))
                .andExpect(header().string(TraceIdFilter.HEADER, matchesPattern(TRACE_ID)));
    }

    @Test
    @WithMockUser
    void validationFailureReturns422WithFieldErrors() throws Exception {
        mvc.perform(post("/test/echo")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("name"))
                .andExpect(jsonPath("$.errors[0].code").value("NotBlank"));
    }

    @Test
    void stateChangingRequestWithoutCsrfTokenIsRejected() throws Exception {
        mvc.perform(post("/test/echo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ok\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void inboundTraceIdIsNormalizedAndEchoed() throws Exception {
        MvcResult result = mvc.perform(get(MetaController.PATH)
                        .header(TraceIdFilter.HEADER, "114C65A9-E826-4240-BE44-10A729B04E17"))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getHeader(TraceIdFilter.HEADER))
                .isEqualTo("114c65a9e8264240be4410a729b04e17");
    }

    @Test
    void malformedInboundTraceIdIsReplaced() throws Exception {
        MvcResult result = mvc.perform(get(MetaController.PATH)
                        .header(TraceIdFilter.HEADER, "../../etc/passwd"))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getHeader(TraceIdFilter.HEADER))
                .matches(TRACE_ID).isNotEqualTo("../../etc/passwd");
    }
}
