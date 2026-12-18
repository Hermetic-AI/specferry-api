package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IrObjectMapperTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void splitsEnvelopeFromPayloadAndDropsNullParent() {
        ObjectNode flat = sampleFlat();

        IrObject parsed = IrObjectMapper.fromFlat(flat);

        assertThat(parsed.irVersion()).isEqualTo(1);
        assertThat(parsed.id().value()).isEqualTo("114c65a9-e826-4240-be44-10a729b04e17");
        assertThat(parsed.kind()).isEqualTo(ObjectKind.OPERATION);
        assertThat(parsed.parentId().value()).isEqualTo("95899cd0-0335-4550-8827-02c77453b220");
        assertThat(parsed.orderKey()).isEqualTo("a100");
        // 外层键不进 payload，其余原样保留
        assertThat(parsed.payload().has("id")).isFalse();
        assertThat(parsed.payload().get("protocol").asText()).isEqualTo("http");
        assertThat(parsed.payload().get("contract").get("method").asText()).isEqualTo("GET");
    }

    @Test
    void nullParentMeansRoot() {
        ObjectNode flat = sampleFlat();
        flat.putNull("parentId");

        assertThat(IrObjectMapper.fromFlat(flat).isRoot()).isTrue();
    }

    @Test
    void rejectsMalformedEnvelopeFields() {
        ObjectNode flat = sampleFlat();

        ObjectNode wrongVersion = flat.deepCopy();
        wrongVersion.put("irVersion", 2);
        assertThatThrownBy(() -> IrObjectMapper.fromFlat(wrongVersion))
                .isInstanceOf(InvalidIrException.class)
                .hasMessageContaining("irVersion");

        ObjectNode wrongId = flat.deepCopy();
        wrongId.put("id", "NOT-A-UUID");
        assertThatThrownBy(() -> IrObjectMapper.fromFlat(wrongId))
                .isInstanceOf(InvalidIrException.class)
                .hasFieldOrPropertyWithValue("field", "id");

        ObjectNode unknownKind = flat.deepCopy();
        unknownKind.put("kind", "widget");
        assertThatThrownBy(() -> IrObjectMapper.fromFlat(unknownKind))
                .isInstanceOf(InvalidIrException.class)
                .hasFieldOrPropertyWithValue("field", "kind");

        ObjectNode missingOrderKey = flat.deepCopy();
        missingOrderKey.remove("orderKey");
        assertThatThrownBy(() -> IrObjectMapper.fromFlat(missingOrderKey))
                .isInstanceOf(InvalidIrException.class)
                .hasFieldOrPropertyWithValue("field", "orderKey");

        ObjectNode nonTextParent = flat.deepCopy();
        nonTextParent.put("parentId", 7);
        assertThatThrownBy(() -> IrObjectMapper.fromFlat(nonTextParent))
                .isInstanceOf(InvalidIrException.class)
                .hasFieldOrPropertyWithValue("field", "parentId");
    }

    private static ObjectNode sampleFlat() {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", "114c65a9-e826-4240-be44-10a729b04e17");
        flat.put("kind", "operation");
        flat.put("parentId", "95899cd0-0335-4550-8827-02c77453b220");
        flat.put("orderKey", "a100");
        flat.put("protocol", "http");
        flat.putObject("contract").put("method", "GET").put("path", "/orders/{id}");
        return flat;
    }
}
