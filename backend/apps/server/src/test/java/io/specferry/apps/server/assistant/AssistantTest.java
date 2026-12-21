package io.specferry.apps.server.assistant;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.SnapshotObject;
import io.specferry.apps.server.api.dto.SnapshotResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.ProjectQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AssistantTest {
    private final JsonMapper json = new JsonMapper();
    private final ProjectQueryService projects = mock(ProjectQueryService.class);
    private final Authentication auth = mock(Authentication.class);
    private final List<SnapshotObject> data = List.of(
        item("""
            {"id":"a","kind":"operation","parentId":"f","manual":{"summary":"订单详情","description":"token=PRIVATE"},
             "execution":{"token":"PRIVATE"},"contract":{"method":"GET","path":"/orders/{id}?secret=PRIVATE",
             "parameters":[{"in":"path","name":"id","required":true,"example":"PRIVATE"}],
             "responses":{"200":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Order"}}}}}}}
            """),
        item("""
            {"id":"b","kind":"schema","name":"Order","schema":{"properties":{"orderId":{"type":"string","default":"PRIVATE"}}}}
            """),
        item("""
            {"id":"f","kind":"folder","name":"交易"}
            """),
        item("""
            {"id":"e","kind":"environment","name":"PRIVATE"}
            """));

    SnapshotObject item(String value) {
        try { return new SnapshotObject("digest", (ObjectNode) json.readTree(value)); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    @SuppressWarnings("unchecked")
    AssistantController controller(ScopeAgent agent) {
        when(auth.getName()).thenReturn("alice");
        when(projects.listLines("p", "alice")).thenReturn(List.of(new LineView("main", "main", 7, "hash")));
        when(projects.snapshot("p", "main", 7L, "alice")).thenReturn(new SnapshotResponse("p", "main", 7, "hash", data));
        ObjectProvider<ProjectAccessGuard> guards = mock(ObjectProvider.class);
        when(guards.getIfAvailable()).thenReturn(mock(ProjectAccessGuard.class));
        return new AssistantController(projects, guards, agent);
    }

    @Test void readsOnlySafeFieldsAndResolvesBothDirections() {
        var files = new ContractFiles(data);
        var tools = new ContractTools(files, () -> {});
        assertThat(tools.search("交易 GET", null)).contains("订单详情").doesNotContain("PRIVATE");
        assertThat(tools.search("GET /orders/123", null)).contains("订单详情");
        assertThat(tools.search("PRIVATE", null)).contains("\"total\":0");
        assertThat(tools.read("e", null)).contains("未找到");
        assertThat(tools.references("a", null)).contains("Order");
        assertThat(tools.references("b", null)).contains("订单详情");
        assertThat(tools.read("a", 0)).contains("required", "Order").doesNotContain("PRIVATE");
        assertThat(tools.read("b", 0)).contains("orderId").doesNotContain("PRIVATE");
        assertThat(tools.sources()).extracting(ContractFiles.Source::id).containsExactly("a", "b");
    }

    @Test void duplicateSchemasRemainSearchableButAnAmbiguousNameIsNotABinding() {
        var snapshot = new java.util.ArrayList<>(data);
        snapshot.add(item("""
                {"id":"other","kind":"schema","name":"Order","schema":{"properties":{"secondOnly":{"type":"boolean"}}}}
                """));
        var files = new ContractFiles(snapshot);
        assertThat(files.search("secondOnly")).extracting(ContractFiles.Source::id).containsExactly("other");
        var tools = new ContractTools(files, () -> {});
        assertThat(tools.references("a", null)).contains("同名", "\"total\":0");
        assertThat(tools.references("other", null)).doesNotContain("订单详情");
    }

    @Test void noModelFallsBackAndInvalidScopeNeverRuns() {
        var controller = controller(new ScopeAgent("", "", "", ""));
        var ask = new AssistantController.Ask("订单", 7L, null, null);
        var result = controller.ask("p", "main", ask, auth);
        assertThat(result.mode()).isEqualTo("search");
        assertThat(result.sources()).hasSize(1);
        assertThatThrownBy(() -> controller.ask("p", "other", ask, auth)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.ask("p", "main", new AssistantController.Ask("x", 8L, null, null), auth))
                .isInstanceOf(ChangeValidationException.class);
        verify(projects, times(1)).snapshot(anyString(), anyString(), anyLong(), anyString());
    }

    @Test void focusedKeywordSearchDoesNotPretendAnUnrelatedQueryMatched() {
        var controller = controller(new ScopeAgent("", "", "", ""));
        var unmatched = controller.ask("p", "main", new AssistantController.Ask("orderId", 7L, "a", null), auth);
        assertThat(unmatched.sources()).isEmpty();
        assertThat(unmatched.answer()).contains("没有匹配项");
        var matched = controller.ask("p", "main", new AssistantController.Ask("GET /orders/123", 7L, "a", null), auth);
        assertThat(matched.sources()).extracting(ContractFiles.Source::id).containsExactly("a");
    }

    @Test void contextExamplesAndShorterQueriesHitOnlyReadableSavedDefinitions() {
        var controller = controller(new ScopeAgent("", "", "", ""));
        var context = controller.context("p", "main", 7, null, auth);
        assertThat(context.mode()).isEqualTo("search");
        assertThat(context.rev()).isEqualTo(7);
        assertThat(context.examples()).contains("订单详情", "GET /orders/{id}", "Order");
        assertThat(context.examples().toString()).doesNotContain("PRIVATE");
        for (var example : context.examples()) {
            var result = controller.ask("p", "main", new AssistantController.Ask(example, 7L, null, null), auth);
            assertThat(result.sources()).isNotEmpty();
        }
        var scoped = controller.context("p", "main", 7, "a", auth);
        assertThat(scoped.examples()).containsExactly("订单详情", "GET /orders/{id}");
        var query = new AssistantController.Ask("查询订单详情用哪个接口？", 7L, null, null);
        var missed = controller.ask("p", "main", query, auth);
        assertThat(missed.sources()).isEmpty();
        assertThat(missed.suggestions()).contains("订单");
        assertThat(controller.ask("p", "main",
                new AssistantController.Ask("哪些接口用到了 orderId？", 7L, null, null), auth).suggestions())
                .contains("orderId");
        assertThatThrownBy(() -> controller.context("p", "main", 7, "e", auth))
                .isInstanceOf(ChangeValidationException.class);
        assertThatThrownBy(() -> controller.context("p", "main", 8, null, auth))
                .isInstanceOf(ChangeValidationException.class);
        assertThatThrownBy(() -> controller.context("p", "other", 7, null, auth))
                .isInstanceOf(AccessDeniedException.class);
        when(projects.listLines("p", "alice")).thenThrow(new AccessDeniedException("revoked"));
        assertThatThrownBy(() -> controller.context("p", "main", 7, null, auth))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void searchIntentNeverCallsModelEvenIfTheProjectConfigurationChanges() {
        var agent = mock(ScopeAgent.class);
        var controller = controller(agent);
        when(agent.enabled("p")).thenReturn(true);
        assertThat(controller.context("p", "main", 7, null, auth).mode()).isEqualTo("agent");
        var ask = new AssistantController.Ask("订单", 7L, null, null, "search");
        assertThat(controller.ask("p", "main", ask, auth).mode()).isEqualTo("search");
        verify(agent, never()).reply(any(), anyString());
    }

    @Test void flowIncludesEnabledBindingsButNotConditionsTemplatesOrScripts() {
        var snapshot = new java.util.ArrayList<>(data);
        snapshot.add(item("""
                {"id":"create","kind":"operation","contract":{"method":"POST","path":"/orders"}}
                """));
        snapshot.add(item("""
                {"id":"flow","kind":"scenario","name":"下单","flowVersion":1,"steps":[
                  {"id":"s1","apiId":"create","script":"PRIVATE"},
                  {"id":"s2","apiId":"create","enabled":false},
                  {"id":"s3","apiId":"a","bindings":[
                    {"source":"s1","path":"$.orderId","target":"path","key":"id","format":"PRIVATE"},
                    {"source":"s1","path":"$.status","target":"equals","key":"PRIVATE"},
                    {"source":"s2","path":"$.PRIVATE","target":"query","key":"ignored"}]}]}
                """));
        var tools = new ContractTools(new ContractFiles(snapshot), () -> {});
        assertThat(tools.traceFlow("a", null)).contains("$.orderId", "path.id", "create", "下单")
                .doesNotContain("PRIVATE", "ignored");
        assertThat(tools.traceFlow("create", null)).contains("\"total\":1");
        assertThat(ContractFiles.question("GET /orders/123?key=PRIVATE")).isEqualTo("GET /orders/123");
    }

    @Test void revocationStopsReadsAndResult() {
        var agent = mock(ScopeAgent.class);
        var controller = controller(agent);
        when(agent.enabled("p")).thenReturn(true);
        when(agent.reply(any(), anyString())).thenAnswer(call -> {
            when(projects.listLines("p", "alice")).thenThrow(new AccessDeniedException("revoked"));
            return "old";
        });
        assertThatThrownBy(() -> controller.ask("p", "main", new AssistantController.Ask("详情", 7L, "a", null), auth))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void realAgentSearchesThenReadsThroughOpenAiProtocol() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = new CopyOnWriteArrayList<>();
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int n = requests.size();
            var response = json.createObjectNode().put("model", "test").put("id", "chat" + n).put("object", "chat.completion");
            var choice = response.putArray("choices").addObject().put("index", 0).put("finish_reason", n < 3 ? "tool_calls" : "stop");
            var msg = choice.putObject("message").put("role", "assistant");
            if (n < 3) {
                msg.putArray("tool_calls").addObject().put("id", "call" + n).put("type", "function").putObject("function")
                        .put("name", n == 1 ? "search" : "read").put("arguments", n == 1 ? "{\"query\":\"订单\"}" : "{\"id\":\"a\"}");
            } else msg.put("content", "订单详情使用 GET /orders/{id}");
            byte[] bytes = json.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var agent = new ScopeAgent("p", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "test", "test");
            assertThat(agent.enabled("another")).isFalse();
            var tools = new ContractTools(new ContractFiles(data), () -> {});
            assertThat(agent.reply(tools, "查询订单")).contains("GET /orders");
            assertThat(requests).hasSize(3);
            assertThat(requests.get(0)).contains("search", "read", "references", "trace_flow").doesNotContain("订单详情", "shell_command");
            assertThat(requests.get(1)).contains("订单详情");
            assertThat(requests.get(2)).contains("required").doesNotContain("PRIVATE");
            assertThat(tools.sources()).extracting(ContractFiles.Source::id).containsExactly("a");
        } finally {
            server.stop(0);
        }
    }
}
