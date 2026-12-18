package io.specferry.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RFC 8785 权威向量与边界（docs/01 §2：Java 是写入哈希的权威实现）。
 *
 * <p>向量出处（<a href="https://www.rfc-editor.org/rfc/rfc8785">RFC 8785</a>）：
 * <ul>
 *   <li>数字：§3.2.2 样例数值与 Appendix B「Number Serialization Samples」全表（IEEE 754 位模式 → JSON 序列化）；</li>
 *   <li>字符串：§3.2.2.2 转义规则（控制字符小写十六进制、最小转义、非 ASCII 原样、未配对代理项拒绝）；</li>
 *   <li>键排序：§3.2.3 排序样例（UTF-16 代码单元序）与其英文说明（空前缀短者在前）；</li>
 *   <li>完整样例：§3.2.2 输入 → §3.2.3 规范化输出 → §3.2.4 UTF-8 字节（sha256 由该官方字节序列独立计算，
 *       RFC 正文未直接给出摘要值）。</li>
 * </ul>
 */
class CanonicalJsonRfc8785VectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单个反斜杠字符。经运行期拼接构造 JSON 转义文本，避开 Java 源码对「反斜杠加 u」的预处理陷阱。 */
    private static final String BS = "\\";

    private static final String EURO = "€";

    /** RFC 8785 §3.2.2 完整样例的输入 JSON 文本（原样保留其转义写法）。 */
    private static final String RFC_SAMPLE_INPUT = "{"
            + "\"numbers\": [333333333.33333329, 1E+30, 4.50, 2e-3, 0.000000000000000000000000001], "
            + "\"string\": \"" + BS + "u20ac$" + BS + "u000F" + BS + "u000aA'" + BS + "u0042"
            + BS + "u0022" + BS + "u005c" + BS + BS + BS + "\"" + BS + "/\", "
            + "\"literals\": [null, true, false]}";

    /** RFC 8785 §3.2.3 给出的规范化输出（键排序后）。 */
    private static String expectedCanonicalSample() {
        return "{\"literals\":[null,true,false],\"numbers\":[333333333.3333333,1e+30,4.5,0.002,1e-27],"
                + "\"string\":\"" + EURO + "$" + BS + "u000f" + BS + "n" + "A'B"
                + BS + "\"" + BS + BS + BS + BS + BS + "\"" + "/\"}";
    }

    /** RFC 8785 §3.2.4 给出的规范化 UTF-8 字节（十六进制，按原文六行拆分）。 */
    private static byte[] expectedCanonicalSampleBytes() {
        String hex = "7b226c69746572616c73223a5b6e756c6c2c7472"
                + "75652c66616c73655d2c226e756d62657273223a"
                + "5b3333333333333333332e333333333333332c31"
                + "652b33302c342e352c302e3030322c31652d3237"
                + "5d2c22737472696e67223a22e282ac245c753030"
                + "30665c6e4127425c225c5c5c5c5c222f227d";
        return HexFormat.of().parseHex(hex);
    }

    /** RFC 8785 Appendix B 全表（IEEE 754 位模式 → 期望的 JSON 序列化）。 */
    static Stream<Arguments> appendixBRows() {
        return Stream.of(
                Arguments.of("0000000000000000", "0"),
                Arguments.of("8000000000000000", "0"),
                Arguments.of("0000000000000001", "5e-324"),
                Arguments.of("8000000000000001", "-5e-324"),
                Arguments.of("7fefffffffffffff", "1.7976931348623157e+308"),
                Arguments.of("ffefffffffffffff", "-1.7976931348623157e+308"),
                Arguments.of("4340000000000000", "9007199254740992"),
                Arguments.of("c340000000000000", "-9007199254740992"),
                Arguments.of("4430000000000000", "295147905179352830000"),
                Arguments.of("44b52d02c7e14af5", "9.999999999999997e+22"),
                Arguments.of("44b52d02c7e14af6", "1e+23"),
                Arguments.of("44b52d02c7e14af7", "1.0000000000000001e+23"),
                Arguments.of("444b1ae4d6e2ef4e", "999999999999999700000"),
                Arguments.of("444b1ae4d6e2ef4f", "999999999999999900000"),
                Arguments.of("444b1ae4d6e2ef50", "1e+21"),
                Arguments.of("3eb0c6f7a0b5ed8c", "9.999999999999997e-7"),
                Arguments.of("3eb0c6f7a0b5ed8d", "0.000001"),
                Arguments.of("41b3de4355555553", "333333333.3333332"),
                Arguments.of("41b3de4355555554", "333333333.33333325"),
                Arguments.of("41b3de4355555555", "333333333.3333333"),
                Arguments.of("41b3de4355555556", "333333333.3333334"),
                Arguments.of("41b3de4355555557", "333333333.33333343"),
                Arguments.of("becbf647612f3696", "-0.0000033333333333333333"),
                Arguments.of("43143ff3c1cb0959", "1424953923781206.2"));
    }

    @ParameterizedTest(name = "Appendix B: IEEE 754 {0} → {1}")
    @MethodSource("appendixBRows")
    void serializesPerRfc8785AppendixBTable(String bitsHex, String expected) {
        double value = Double.longBitsToDouble(new java.math.BigInteger(bitsHex, 16).longValue());

        assertThat(CanonicalJson.canonicalizeToString(MAPPER.createObjectNode().put("v", value)))
                .isEqualTo("{\"v\":" + expected + "}");
    }

    @Test
    void section322NumberVectorsFromJsonText() throws Exception {
        // RFC 8785 §3.2.2：输入词法 → 解析为 double → ES Number::toString 输出
        JsonNode numbers = MAPPER.readTree("[333333333.33333329, 1E+30, 4.50, 2e-3, 0.000000000000000000000000001]");

        assertThat(CanonicalJson.canonicalizeToString(numbers))
                .isEqualTo("[333333333.3333333,1e+30,4.5,0.002,1e-27]");
    }

    @Test
    void boundaryNumberVectorsFromJsonText() throws Exception {
        // RFC 8785 Appendix B 对应行：444b1ae4d6e2ef50 / 3eb0c6f7a0b5ed8d / 8000000000000000 / 4340000000000000
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.readTree("{\"n\":1e21}"))).isEqualTo("{\"n\":1e+21}");
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.readTree("{\"n\":1e-6}"))).isEqualTo("{\"n\":0.000001}");
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.readTree("{\"n\":-0}"))).isEqualTo("{\"n\":0}");
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.readTree("{\"n\":9007199254740992}")))
                .isEqualTo("{\"n\":9007199254740992}");
        // -0.0 以双精度位模式进入（Appendix B 8000000000000000 → 0）
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.createObjectNode()
                .put("n", Double.longBitsToDouble(0x8000000000000000L)))).isEqualTo("{\"n\":0}");
    }

    @Test
    void stringEscapeVectorsPerSection3222() {
        // 控制字符：退格/换页/换行/回车/制表用短转义，其余（0x01、0x0F）用小写十六进制
        String control = "{\"s\":\"a\\\"b\\\\c\\nd\\te\\b\\u0001\\u000f\"}";
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.createObjectNode()
                .put("s", "a\"b\\c\nd\te\b\u0001\u000f"))).isEqualTo(control);

        // 非 ASCII 原样输出，UTF-8 字节逐字节相等（含中文与未转义的 U+007F）
        assertThat(CanonicalJson.canonicalize(MAPPER.createObjectNode().put("项目", "查询订单")))
                .isEqualTo("{\"项目\":\"查询订单\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(CanonicalJson.canonicalize(MAPPER.createObjectNode().put("s", "")))
                .isEqualTo("{\"s\":\"\u007f\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsUnpairedSurrogatesAndAcceptsValidPair() {
        String loneHigh = String.valueOf((char) 0xD800);
        String loneLow = String.valueOf((char) 0xDC00);
        String validPair = "\ud800\udcff";

        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.createObjectNode().put("s", loneHigh)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("代理");
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.createObjectNode().put("s", loneLow)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("代理");
        // 合法代理对（U+100FF）原样输出 4 字节 UTF-8
        assertThat(CanonicalJson.canonicalize(MAPPER.createObjectNode().put("s", validPair)))
                .isEqualTo("{\"s\":\"\ud800\udcff\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void section323KeySortingVectors() throws Exception {
        // RFC 8785 §3.2.3 排序样例：按 UTF-16 代码单元升序
        ObjectNode rfcSample = MAPPER.createObjectNode();
        rfcSample.put("\u20ac", "Euro Sign");
        rfcSample.put("\r", "Carriage Return");
        rfcSample.put("\ufb33", "Hebrew Letter Dalet With Dagesh");
        rfcSample.put("1", "One");
        rfcSample.put("\ud83d\ude00", "Emoji: Grinning Face");
        rfcSample.put("\u0080", "Control");
        rfcSample.put("\u00f6", "Latin Small Letter O With Diaeresis");

        assertThat(CanonicalJson.canonicalizeToString(rfcSample))
                .isEqualTo("{\"\\r\":\"Carriage Return\",\"1\":\"One\","
                        + "\"\u0080\":\"Control\","
                        + "\"\u00f6\":\"Latin Small Letter O With Diaeresis\","
                        + "\"" + EURO + "\":\"Euro Sign\","
                        + "\"\ud83d\ude00\":\"Emoji: Grinning Face\","
                        + "\"\ufb33\":\"Hebrew Letter Dalet With Dagesh\"}");

        // 任务补充键集（含空串与代理对键）："" < " " < "0" < "A" < "a" < "€" < U+100FF（0xD800 0xDCFF）
        ObjectNode keys = MAPPER.createObjectNode();
        keys.put("€", "euro");
        keys.put("\ud800\udcff", "supplementary");
        keys.put("a", "lower-a");
        keys.put("0", "zero");
        keys.put(" ", "space");
        keys.put("", "empty");
        keys.put("A", "upper-a");

        assertThat(CanonicalJson.canonicalizeToString(keys))
                .isEqualTo("{\"\":\"empty\",\" \":\"space\",\"0\":\"zero\",\"A\":\"upper-a\","
                        + "\"a\":\"lower-a\",\"" + EURO + "\":\"euro\",\"" + validPairLiteral() + "\":\"supplementary\"}");

        // §3.2.3 英文说明：前缀关系时短者在前（"" < "a" < "aa" < "ab"）
        ObjectNode prefixes = MAPPER.createObjectNode();
        prefixes.put("ab", 4);
        prefixes.put("", 1);
        prefixes.put("aa", 3);
        prefixes.put("a", 2);

        assertThat(CanonicalJson.canonicalizeToString(prefixes)).isEqualTo("{\"\":1,\"a\":2,\"aa\":3,\"ab\":4}");
    }

    private static String validPairLiteral() {
        return "\ud800\udcff";
    }

    @Test
    void section322FullSampleMatchesCanonicalStringBytesAndSha256() throws Exception {
        JsonNode parsed = MAPPER.readTree(RFC_SAMPLE_INPUT);

        // 1) 规范化文本与 RFC §3.2.3 输出一致
        assertThat(CanonicalJson.canonicalizeToString(parsed)).isEqualTo(expectedCanonicalSample());
        // 2) UTF-8 字节与 RFC §3.2.4 官方字节序列逐字节一致
        assertThat(CanonicalJson.canonicalize(parsed)).isEqualTo(expectedCanonicalSampleBytes());
        // 3) sha256 与「对 §3.2.4 官方字节独立计算」的结果一致（sha256sum 与 Node OpenSSL 双实现复核）；
        //    RFC 正文未直接给出该摘要值，此值由官方字节序列独立算得后写死
        assertThat(Sha256Digest.of(CanonicalJson.canonicalize(parsed)).toHex())
                .isEqualTo("2d5e01a318d0f0879ab568c4be289c8b1f64ef8921a53c6277d5e069978baacb");
    }

    @Test
    void nestedStructuresAreDeterministicAcrossKeyInsertionOrders() throws Exception {
        // 同一 JSON 的两种键插入次序 → 规范化字节逐字节相等
        JsonNode first = MAPPER.readTree("{\"a\":{\"z\":1,\"y\":[1,2,{\"k\":true,\"j\":null}]},\"m\":null,\"n\":-0.0}");
        JsonNode second = MAPPER.readTree("{\"n\":-0.0,\"m\":null,\"a\":{\"y\":[1,2,{\"j\":null,\"k\":true}],\"z\":1}}");

        byte[] canonicalFirst = CanonicalJson.canonicalize(first);
        assertThat(canonicalFirst).isEqualTo(CanonicalJson.canonicalize(second));
        assertThat(new String(canonicalFirst, StandardCharsets.UTF_8))
                .isEqualTo("{\"a\":{\"y\":[1,2,{\"j\":null,\"k\":true}],\"z\":1},\"m\":null,\"n\":0}");

        // 程序化构造的插入次序同样不影响输出（-0.0 以 Appendix B 的 8000000000000000 位模式进入）
        ObjectNode programmatic = MAPPER.createObjectNode();
        programmatic.putObject("a").put("z", 1).putArray("y").add(1).add(2).addObject().put("k", true).putNull("j");
        programmatic.put("m", (String) null);
        programmatic.put("n", Double.longBitsToDouble(0x8000000000000000L));
        assertThat(CanonicalJson.canonicalize(programmatic)).isEqualTo(canonicalFirst);

        // RFC §3.2.3：数组内部对象的键参与排序，但数组元素顺序不可改变
        assertThat(CanonicalJson.canonicalizeToString(MAPPER.readTree("[1,{\"b\":1,\"a\":2}]")))
                .isEqualTo("[1,{\"a\":2,\"b\":1}]");
        JsonNode arrayOne = MAPPER.readTree("[{\"a\":2},{\"b\":1}]");
        JsonNode arrayTwo = MAPPER.readTree("[{\"b\":1},{\"a\":2}]");
        assertThat(CanonicalJson.canonicalizeToString(arrayOne))
                .isNotEqualTo(CanonicalJson.canonicalizeToString(arrayTwo));
    }

    @Test
    void rejectsNumbersBeyondIjsonSafeRange() throws Exception {
        // Appendix B 注 (3)：NaN 与 Infinity 必须报错
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.createObjectNode()
                .put("n", Double.longBitsToDouble(0x7ff0000000000000L))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.createObjectNode()
                .put("n", Double.longBitsToDouble(0x7fffffffffffffffL))))
                .isInstanceOf(IllegalArgumentException.class);
        // 超 2^53 的整数（docs/01 §2：存原始词法与类型标签，不参与摘要）
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.readTree("{\"n\":9007199254740993}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.readTree("{\"n\":-9007199254740993}")))
                .isInstanceOf(IllegalArgumentException.class);
        // Long.MIN_VALUE：|value| 溢出曾绕过检查，必须仍被拒绝
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.readTree("{\"n\":-9223372036854775808}")))
                .isInstanceOf(IllegalArgumentException.class);
        // 超出 long 的 BigIntegerNode：直接取 longValue() 会静默截断，必须拒绝
        assertThatThrownBy(() -> CanonicalJson.canonicalize(MAPPER.readTree("{\"n\":123456789012345678901234567890}")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
