package io.specferry.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Map;
import java.util.TreeMap;

/**
 * RFC 8785 兼容的 JSON 规范化序列化（docs/01 §2：规范化 JSON 后做 SHA-256，Java 是权威实现）。
 *
 * <p>实现范围与限制：
 * <ul>
 *   <li>对象键按 UTF-16 代码单元排序（{@code String.compareTo}）；字符串按 JSON 最小转义，非 ASCII 原样输出 UTF-8；</li>
 *   <li>数值按 ECMAScript {@code Number::toString} 输出（含 {@code e+} 正指数记法）；最短往返
 *       表示由 BigDecimal 精确计算，不依赖各 JDK 的 {@code Double::toString} 实现，跨运行时确定；</li>
 *   <li>超出 double 安全精度（{@code BigInteger}/{@code BigDecimal}、|long| &gt; 2^53、NaN/Infinity）直接拒绝——
 *       docs/01 要求这类输入另存原始词法与类型标签，不参与摘要；</li>
 *   <li>未配对代理项拒绝。</li>
 * </ul>
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    /** 输出规范化 JSON 的 UTF-8 字节。 */
    public static byte[] canonicalize(JsonNode node) {
        StringBuilder out = new StringBuilder(256);
        write(node, out);
        return out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 输出规范化 JSON 文本，便于测试与日志（内容不含换行）。 */
    public static String canonicalizeToString(JsonNode node) {
        StringBuilder out = new StringBuilder(256);
        write(node, out);
        return out.toString();
    }

    private static void write(JsonNode node, StringBuilder out) {
        if (node == null || node.isNull()) {
            out.append("null");
        } else if (node.isObject()) {
            writeObject((ObjectNode) node, out);
        } else if (node.isArray()) {
            writeArray((ArrayNode) node, out);
        } else if (node.isTextual()) {
            writeString(node.textValue(), out);
        } else if (node.isNumber()) {
            writeNumber(node, out);
        } else if (node.isBoolean()) {
            out.append(node.booleanValue());
        } else {
            throw new IllegalArgumentException("无法规范化的 JSON 节点类型: " + node.getNodeType());
        }
    }

    private static void writeObject(ObjectNode node, StringBuilder out) {
        // TreeMap 按 String 自然序 = UTF-16 代码单元序，与 RFC 8785 一致
        Map<String, JsonNode> sorted = new TreeMap<>();
        // Jackson 2.19 起 JsonNode.fields() 已弃用，改用 properties()
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            writeString(entry.getKey(), out);
            out.append(':');
            write(entry.getValue(), out);
        }
        out.append('}');
    }

    private static void writeArray(ArrayNode node, StringBuilder out) {
        out.append('[');
        boolean first = true;
        for (JsonNode item : node) {
            if (!first) {
                out.append(',');
            }
            first = false;
            write(item, out);
        }
        out.append(']');
    }

    private static void writeString(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append("\\u%04x".formatted((int) c));
                    } else if (Character.isHighSurrogate(c)) {
                        if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                            throw new IllegalArgumentException("字符串含未配对代理项，无法规范化");
                        }
                        out.append(c).append(value.charAt(++i));
                    } else if (Character.isLowSurrogate(c)) {
                        throw new IllegalArgumentException("字符串含未配对代理项，无法规范化");
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static void writeNumber(JsonNode node, StringBuilder out) {
        if (node.isIntegralNumber()) {
            // 先挡掉超出 long 的 BigIntegerNode：longValue() 只取低 64 位，直接取会静默截断
            if (!node.canConvertToLong()) {
                throw new IllegalArgumentException("整数超出 double 安全精度（2^53），无法规范化: " + node);
            }
            long value = node.longValue();
            // 显式范围判断：Math.abs(Long.MIN_VALUE) 仍为负，按 |value| 比较会漏掉 Long.MIN_VALUE
            if (value > (1L << 53) || value < -(1L << 53)) {
                throw new IllegalArgumentException("整数超出 double 安全精度（2^53），无法规范化: " + value);
            }
            out.append(value);
        } else if (node.isFloatingPointNumber()) {
            out.append(formatDouble(node.doubleValue()));
        } else {
            throw new IllegalArgumentException("数值超出 double 精度，无法规范化: " + node);
        }
    }

    /** 双精度「最短往返表示」的有效数字个数上界（经典结论：17 位必能唯一确定任一 double）。 */
    private static final int MAX_SHORTEST_PRECISION = 17;

    /**
     * 按 ECMAScript {@code Number::toString}（RFC 8785 §3.2.2.3）格式化 double。
     *
     * <p>先求唯一确定该值的最短往返十进制表示（与 V8/Ryu 一致；平局按 IEEE 754 round-half-even
     * 取偶），再按 ES 记法输出：值满足 {@code value = digits × 10^(pointPos - digits.length())}，
     * 普通记法区间（指数 -6 ≤ p &lt; 21）直接展开；区间外输出 {@code d[.ddd]e[+|-]xx}，尾零折进指数
     * （{@code 1.0E21} → {@code 1e+21}）。刻意不依赖 {@link Double#toString}——旧 JDK（&lt;19）对
     * {@code 5e-324} 输出 {@code 4.9e-324}、对 {@code 1e23} 输出 {@code 9.999999999999999e+22}，
     * 会导致同一值在不同运行时得到不同规范化结果，破坏「Java 是权威实现」的确定性。
     */
    static String formatDouble(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("NaN 与 Infinity 无法规范化");
        }
        if (value == 0.0d) {
            return "0";
        }
        String sign = value < 0 ? "-" : "";
        BigDecimal shortest = shortestDecimal(Math.abs(value));
        String digits = shortest.unscaledValue().toString();
        int pointPos = shortest.precision() - shortest.scale();
        // 小数方向的尾零不属于 ES 输出（"450"×10^-2 → "45"×10^-1）；整数尾零只在指数记法中折叠
        while (digits.length() > pointPos && digits.endsWith("0")) {
            digits = digits.substring(0, digits.length() - 1);
        }
        if (digits.isEmpty()) {
            return "0";
        }

        int exponent = pointPos - 1;
        if (exponent >= -6 && exponent < 21) {
            return sign + decimalForm(digits, pointPos);
        }
        int scaledExp = pointPos - digits.length();
        while (digits.length() > 1 && digits.endsWith("0")) {
            digits = digits.substring(0, digits.length() - 1);
            scaledExp++;
        }
        // value = digits × 10^scaledExp；ES 指数以首 digit 为个位：exponent = scaledExp + len - 1
        int esExponent = scaledExp + digits.length() - 1;
        String mantissaPart = digits.charAt(0) + (digits.length() > 1 ? "." + digits.substring(1) : "");
        return sign + mantissaPart + "e" + (esExponent >= 0 ? "+" : "") + esExponent;
    }

    /**
     * 求唯一确定 {@code value} 的最短往返十进制表示。
     *
     * <p>往返区间为 {@code ((value+prev)/2, (value+next)/2)}（开区间；落在区间内的十进制串解析后
     * 必回到 {@code value}）。2 的幂次下方间距减半由 {@link Math#nextDown} 自动体现；区间端点仅在
     * 尾数为偶时纳入（IEEE 754 平局取偶，如 {@code 1e23} 恰为上端点仍被选中）。从小到大试有效数字
     * 个数 p，取按 round-half-even 就近舍入的结果，首个落入区间的即最短表示；HALF_UP 备选覆盖
     * 恰好落在 p 位网格平局上的极端情形。
     */
    private static BigDecimal shortestDecimal(double value) {
        BigDecimal exact = new BigDecimal(value);
        BigDecimal low = midpoint(value, Math.nextDown(value));
        // 上邻为 +Infinity 时（仅 Double.MAX_VALUE）：上界取「溢出阈值」value + 半个下方间距，
        // 超过它的十进制串会解析成 Infinity 而不是 value
        double nextUp = Math.nextUp(value);
        BigDecimal high;
        if (Double.isInfinite(nextUp)) {
            BigDecimal gap = new BigDecimal(value).subtract(new BigDecimal(Math.nextDown(value)));
            high = new BigDecimal(value).add(gap.divide(BigDecimal.valueOf(2)));
        } else {
            high = midpoint(value, nextUp);
        }
        boolean includeBounds = (Double.doubleToRawLongBits(value) & 1L) == 0;
        for (int p = 1; p <= MAX_SHORTEST_PRECISION; p++) {
            BigDecimal halfEven = exact.round(new MathContext(p, RoundingMode.HALF_EVEN));
            if (roundTrips(halfEven, low, high, includeBounds)) {
                return halfEven;
            }
            BigDecimal halfUp = exact.round(new MathContext(p, RoundingMode.HALF_UP));
            if (!halfUp.equals(halfEven) && roundTrips(halfUp, low, high, includeBounds)) {
                return halfUp;
            }
        }
        throw new IllegalStateException("未找到最短往返表示: " + value);
    }

    private static BigDecimal midpoint(double a, double b) {
        return new BigDecimal(a).add(new BigDecimal(b)).divide(BigDecimal.valueOf(2));
    }

    private static boolean roundTrips(BigDecimal candidate, BigDecimal low, BigDecimal high, boolean includeBounds) {
        int cmpLow = candidate.compareTo(low);
        int cmpHigh = candidate.compareTo(high);
        return includeBounds ? cmpLow >= 0 && cmpHigh <= 0 : cmpLow > 0 && cmpHigh < 0;
    }

    private static String decimalForm(String digits, int pointPos) {
        if (pointPos <= 0) {
            return "0." + "0".repeat(-pointPos) + digits;
        }
        if (pointPos >= digits.length()) {
            return digits + "0".repeat(pointPos - digits.length());
        }
        return digits.substring(0, pointPos) + "." + digits.substring(pointPos);
    }
}
