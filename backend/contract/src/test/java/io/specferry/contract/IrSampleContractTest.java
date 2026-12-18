package io.specferry.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守护跨端样例与 IR 外层 Schema 的一致性：样例必须带齐外层固定键，且取值落在 Schema 声明的枚举内。
 * 规范化、哈希与完整字段校验在首批工单「IR 样例与规范化」中实现。
 */
class IrSampleContractTest {

    private static final String SCHEMA = "/contract/ir/ir-object-envelope.schema.json";
    private static final String SAMPLE = "/contract/samples/operation-get-order.yaml";

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sampleCarriesEveryRequiredEnvelopeKey() throws IOException {
        JsonNode schema = json.readTree(resource(SCHEMA));
        Map<String, Object> sample = new org.yaml.snakeyaml.Yaml().load(resource(SAMPLE));

        List<String> required = new ArrayList<>();
        schema.get("required").forEach(node -> required.add(node.asText()));

        assertThat(sample.keySet()).containsAll(required);
    }

    @Test
    void sampleValuesStayWithinSchemaEnums() throws IOException {
        JsonNode schema = json.readTree(resource(SCHEMA));
        Map<String, Object> sample = new org.yaml.snakeyaml.Yaml().load(resource(SAMPLE));

        assertThat(enumValues(schema, "kind")).contains((String) sample.get("kind"));
        assertThat(enumValues(schema, "protocol")).contains((String) sample.get("protocol"));
        assertThat(sample.get("irVersion")).isEqualTo(schema.get("properties").get("irVersion").get("const").asInt());
    }

    private static List<String> enumValues(JsonNode schema, String property) {
        List<String> values = new ArrayList<>();
        for (Iterator<JsonNode> it = schema.get("properties").get(property).get("enum").elements(); it.hasNext(); ) {
            values.add(it.next().asText());
        }
        return values;
    }

    private static InputStream resource(String path) {
        InputStream in = IrSampleContractTest.class.getResourceAsStream(path);
        assertThat(in).as("缺少契约资源 %s", path).isNotNull();
        return in;
    }
}
