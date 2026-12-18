package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IrObjectTest {

    private static final ObjectId ID = ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");
    private static final ObjectId PARENT = ObjectId.of("95899cd0-0335-4550-8827-02c77453b220");

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void buildsEnvelopeAtCurrentVersion() {
        ObjectNode payload = mapper.createObjectNode().put("protocol", "http");
        IrObject object = IrObject.of(ObjectKind.OPERATION, ID, PARENT, "a100", payload);

        assertThat(object.irVersion()).isEqualTo(1);
        assertThat(object.isRoot()).isFalse();
        assertThat(object.kind().code()).isEqualTo("operation");
    }

    @Test
    void rootHasNoParent() {
        IrObject root = IrObject.of(ObjectKind.FOLDER, ID, null, "", mapper.createObjectNode());

        assertThat(root.isRoot()).isTrue();
    }

    @Test
    void refusesUnknownMajorVersionAndMissingFixedKeys() {
        ObjectNode payload = mapper.createObjectNode();

        assertThatThrownBy(() -> new IrObject(2, ID, ObjectKind.FOLDER, null, "", payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("irVersion");
        assertThatThrownBy(() -> IrObject.of(ObjectKind.FOLDER, ID, null, null, payload))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> IrObject.of(ObjectKind.FOLDER, ID, null, "", null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void kindAndProtocolCodesMatchFileFormat() {
        assertThat(ObjectKind.fromCode("operation")).isEqualTo(ObjectKind.OPERATION);
        assertThat(ObjectKind.fromCode("settings")).isEqualTo(ObjectKind.SETTINGS);
        assertThat(Protocol.fromCode("sse")).isEqualTo(Protocol.SSE);
        assertThat(Protocol.MCP.code()).isEqualTo("mcp");
        assertThatThrownBy(() -> ObjectKind.fromCode("nope")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Protocol.fromCode("grpc")).isInstanceOf(IllegalArgumentException.class);
    }
}
