package io.specferry.tooling.formats;

import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiSelectionTest {
    private static final String DOC = """
            openapi: "3.1.0"
            info: {title: Catalog, version: "1"}
            components:
              parameters:
                Q: {name: q, in: query, description: base}
              responses:
                Ok: {description: ok, content: {application/json: {schema: {type: integer}}}}
            paths:
              /orders:
                parameters:
                - {$ref: '#/components/parameters/Q'}
                get:
                  operationId: findOrders
                  security: []
                  parameters:
                  - {name: q, in: query, description: override}
                  responses: {'200': {$ref: '#/components/responses/Ok'}}
                post:
                  responses: {'202': {description: accepted}}
            """;

    @Test
    void preservesOperationIdentityAndParameterOverrideAndResolvesResponse() {
        var parsed = OpenApiCodec.decode(DOC.getBytes(StandardCharsets.UTF_8));
        var doc = OpenApiCodec.encode(parsed.objects()).document();
        var get = doc.at("/paths/~1orders/get");
        assertThat(get.path("operationId").asText()).isEqualTo("findOrders");
        assertThat(get.path("security").isArray()).isTrue();
        assertThat(get.path("parameters")).hasSize(1);
        assertThat(get.at("/parameters/0/description").asText()).isEqualTo("override");
        assertThat(get.at("/responses/200/content/application~1json/schema/type").asText()).isEqualTo("integer");
        assertThat(doc.at("/paths/~1orders/post").has("operationId")).isFalse();
        assertThat(doc.at("/paths/~1orders/post/parameters/0/description").asText()).isEqualTo("base");
    }

    @Test
    void blocksUnresolvedReferencesWithoutFetchingThem() {
        var parsed = OpenApiCodec.decode(DOC.replace("responses/Ok", "responses/Missing").getBytes(StandardCharsets.UTF_8));
        assertThat(parsed.losses()).anySatisfy(loss -> {
            assertThat(loss.severity()).isEqualTo("blocked");
            assertThat(loss.fallback()).contains("#/components/responses/Missing");
        });
        assertThat(OpenApiCodec.encode(parsed.objects()).losses())
                .anyMatch(loss -> "UNRESOLVED_REF".equals(loss.reason()));
    }

    @Test
    void cannotEncodeDuplicateWithoutChoosingAnObject() {
        var objects = new ArrayList<>(OpenApiCodec.decode(DOC.getBytes(StandardCharsets.UTF_8)).objects());
        var get = objects.stream().filter(o -> o.kind() == ObjectKind.OPERATION).findFirst().orElseThrow();
        var variant = IrObject.of(ObjectKind.OPERATION, ObjectId.newId(), null, "9999", get.payload().deepCopy());
        variant.payload().putObject("manual").put("summary", "另一个");
        objects.add(variant);
        var result = OpenApiCodec.encode(objects);
        assertThat(result.document().at("/paths/~1orders/get").isMissingNode()).isTrue();
        assertThat(result.losses()).anyMatch(loss -> "DUPLICATE_PATH_METHOD".equals(loss.reason()));
    }
}
