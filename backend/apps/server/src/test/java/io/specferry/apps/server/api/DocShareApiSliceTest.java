package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.SessionLifecycleFilter;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.DocShareService;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(DocShareController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class, DocShareService.class})
class DocShareApiSliceTest {
    private static final String LOCAL = "/api/v1/projects/local/doc-shares";
    private static final String TOKEN = "t".repeat(43);
    private static final String VALID = """
            {"title":"接口","documents":[{"name":"详情","method":"GET","path":"/items","description":"",
              "sections":[{"title":"响应","fields":[{"name":"id","description":"","type":"string",
              "depth":0,"required":true}]}]}]}
            """;

    @Autowired MockMvc mvc;
    @MockitoBean UserDirectory users;
    @MockitoBean ProjectAccessGuard guard;
    @MockitoBean JdbcTemplate jdbc;

    private final ObjectId actor = ObjectId.newId();

    @Test
    void longDescriptionsCanBePublishedAndReadWithoutTruncation() throws Exception {
        String text = "说明".repeat(65000);
        String body = VALID.replaceFirst("\"description\":\"\"", "\"description\":\"" + text + "\"");
        mvc.perform(post(LOCAL).with(user("user")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isCreated());
        var saved = org.mockito.ArgumentCaptor.forClass(byte[].class);
        org.mockito.Mockito.verify(jdbc).update(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), saved.capture(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        when(jdbc.query(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<byte[]>>any(),
                org.mockito.ArgumentMatchers.any(byte[].class))).thenReturn(List.of(saved.getValue()));
        mvc.perform(get(DocShareController.PUBLIC_SHARE, TOKEN)).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.documents[0].description").value(text));
    }

    @BeforeEach
    void actor() {
        when(users.requireByUsername("user")).thenReturn(new UserDirectory.UserRecord(actor, "用户", false));
    }

    @Test
    void anonymousOnlyGetsOneShareAndWritesNeedCsrf() throws Exception {
        mvc.perform(get(DocShareController.PUBLIC_SHARE, "invalid")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/public/doc-shares")).andExpect(status().isUnauthorized());
        mvc.perform(get(LOCAL)).andExpect(status().isUnauthorized());
        mvc.perform(delete(DocShareController.PUBLIC_SHARE, TOKEN).with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post(LOCAL).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete(LOCAL + "/" + TOKEN).with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post(LOCAL).with(user("user")).contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isForbidden());
        mvc.perform(delete(LOCAL + "/" + TOKEN).with(user("user"))).andExpect(status().isForbidden());
        verifyNoInteractions(jdbc, guard);
    }

    @Test
    void nonAdminCannotListOrRevokeOtherPublishersShares() throws Exception {
        ObjectId project = ObjectId.newId();
        doThrow(new AccessDeniedException("无管理权限")).when(guard).authorize(project, actor, Action.MEMBER_MANAGE);
        mvc.perform(get(DocShareController.PROJECT_SHARES, project.value()).param("all", "true")
                .with(user("user"))).andExpect(status().isForbidden());
        mvc.perform(delete(DocShareController.PROJECT_SHARES + "/" + ObjectId.newId().value(), project.value())
                .param("all", "true").with(user("user")).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(jdbc);
    }

    @Test
    void acceptsBoundedExpiryAndRejectsLocalSourceClaims() throws Exception {
        for (String options : List.of("\"validDays\":-1", "\"validDays\":400",
                "\"source\":{\"lineId\":\"main\",\"rev\":1,\"objectIds\":[\"a\"]}")) {
            mvc.perform(post(LOCAL).with(user("user")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{" + options + "," + VALID.substring(1))).andExpect(status().isUnprocessableEntity());
        }
        mvc.perform(post(LOCAL).with(user("user")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"validDays\":7," + VALID.substring(1))).andExpect(status().isCreated());
    }

    @Test
    void publicReadIgnoresExpiredWorkspaceSession() throws Exception {
        var session = new MockHttpSession();
        session.setAttribute(SessionLifecycleFilter.ATTR_LOGIN_AT, Instant.EPOCH);
        mvc.perform(get(DocShareController.PUBLIC_SHARE, TOKEN).session(session)).andExpect(status().isNotFound());
        mvc.perform(get(LOCAL).session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void projectPublishingPermissionRequiredForBothWrites() throws Exception {
        ObjectId project = ObjectId.newId();
        doThrow(new AccessDeniedException("只读")).when(guard).authorize(project, actor, Action.DOCS_PUBLISH);
        mvc.perform(post(DocShareController.PROJECT_SHARES, project.value()).with(user("user")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isForbidden());
        mvc.perform(delete(DocShareController.PROJECT_SHARES + "/" + TOKEN, project.value())
                        .with(user("user")).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsExtraDataMalformedDocumentsAndOversizedBodiesBeforePersistence() throws Exception {
        for (String body : List.of("null", VALID + "{}", "{\"title\":\"a\",\"documents\":[]}",
                VALID.replace("\"title\":\"接口\"", "\"title\":\"a\",\"title\":\"b\""),
                VALID.replace("\"id\"", "\"id\",\"rawBody\":\"private\""),
                VALID.replace("/items", "/items?key=private"),
                VALID.replace("/items", "https://internal.example/"),
                VALID.replace("/items", "//internal.example/"),
                VALID.replace("/items", "/items\\n"),
                VALID.replace("true", "\"true\""),
                VALID.replace("\"depth\":0", "\"depth\":65"),
                VALID.replace("\"depth\":0", "\"depth\":0.2"),
                VALID.replace("\"id\"", "123"))) {
            mvc.perform(post(LOCAL).with(user("user")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                            .content(body)).andExpect(status().isUnprocessableEntity());
        }
        mvc.perform(post(LOCAL).with(user("user")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(new byte[DocShareController.MAX_BYTES + 1]))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(jdbc, guard);
    }
}
