package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sortsKeysByUtf16CodeUnits() {
        String out = CanonicalJson.canonicalizeToString(mapper.createObjectNode()
                .put("b", 1)
                .put("A", 2)
                .put("a", 3)
                .put(" ", 4)
                .put("你", 5));

        assertThat(out).isEqualTo("{\" \":4,\"A\":2,\"a\":3,\"b\":1,\"你\":5}");
    }

    @Test
    void escapesPerJsonMinimumAndKeepsNonAsciiLiteral() {
        String out = CanonicalJson.canonicalizeToString(mapper.createObjectNode()
                .put("s", "a\"b\\c\nd\te\b\u0001你好"));

        assertThat(out).isEqualTo("{\"s\":\"a\\\"b\\\\c\\nd\\te\\b\\u0001你好\"}");
        assertThat(CanonicalJson.canonicalize(mapper.createObjectNode().put("s", "你")))
                .isEqualTo("{\"s\":\"你\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void numbersFollowEcmascriptToString() {
        // RFC 8785 与 ES Number::toString 的代表用例
        assertThat(fmt(0.0)).isEqualTo("0");
        assertThat(fmt(-0.0)).isEqualTo("0");
        assertThat(fmt(1.0)).isEqualTo("1");
        assertThat(fmt(100.0)).isEqualTo("100");
        assertThat(fmt(0.001)).isEqualTo("0.001");
        assertThat(fmt(2e-3)).isEqualTo("0.002");
        assertThat(fmt(4.5)).isEqualTo("4.5");
        assertThat(fmt(0.000001)).isEqualTo("0.000001");
        assertThat(fmt(1e-7)).isEqualTo("1e-7");
        assertThat(fmt(1e21)).isEqualTo("1e+21");
        assertThat(fmt(1e30)).isEqualTo("1e+30");
        assertThat(fmt(333333333.33333329d)).isEqualTo("333333333.3333333");
        assertThat(fmt(-1.5e-7)).isEqualTo("-1.5e-7");
        assertThat(fmt(9007199254740992d)).isEqualTo("9007199254740992");
    }

    @Test
    void integersUpToSafeRangeArePlain() {
        assertThat(CanonicalJson.canonicalizeToString(mapper.createObjectNode().put("n", 42L))).isEqualTo("{\"n\":42}");
        assertThat(CanonicalJson.canonicalizeToString(mapper.createObjectNode()
                .put("n", (long) 1L << 53))).isEqualTo("{\"n\":9007199254740992}");
    }

    @Test
    void rejectsValuesBeyondDoublePrecision() {
        assertThatThrownBy(() -> CanonicalJson.canonicalize(
                mapper.createObjectNode().put("n", (long) 1L << 53 + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.canonicalize(
                mapper.createObjectNode().put("n", Double.NaN)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.canonicalize(
                mapper.createObjectNode().put("n", Double.POSITIVE_INFINITY)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nestedStructuresRoundTripDeterministically() throws Exception {
        // 相同内容、不同插入次序 → 相同输出
        String first = CanonicalJson.canonicalizeToString((com.fasterxml.jackson.databind.node.ObjectNode)
                mapper.readTree("{\"a\":{\"z\":1,\"y\":[1,2,{\"k\":true}]},\"m\":null}"));
        String second = CanonicalJson.canonicalizeToString((com.fasterxml.jackson.databind.node.ObjectNode)
                mapper.readTree("{\"m\":null,\"a\":{\"y\":[1,2,{\"k\":true}],\"z\":1}}"));

        assertThat(first).isEqualTo(second).isEqualTo("{\"a\":{\"y\":[1,2,{\"k\":true}],\"z\":1},\"m\":null}");
        assertThat(CanonicalJson.canonicalizeToString(mapper.createArrayNode())).isEqualTo("[]");
        assertThat(CanonicalJson.canonicalizeToString(mapper.createObjectNode())).isEqualTo("{}");
    }

    private static String fmt(double value) {
        return CanonicalJson.formatDouble(value);
    }
}
