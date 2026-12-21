package io.specferry.apps.agent.cli;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 手写命令行参数解析（不引 CLI 库）：只支持 {@code --key value}、{@code --key=value} 与
 * 无取值开关（{@code --dry-run}）。
 *
 * <p>取值开关必须带值；无取值开关（{@code valuelessFlags}）不消费下一个参数；出现位置参数
 * （不以 {@code --} 开头）即用法错误。
 */
public final class CliArgs {

    private static final String OPTION_PREFIX = "--";

    private final Map<String, String> values = new LinkedHashMap<>();
    private final Set<String> valuelessFlags;

    /**
     * 解析参数令牌。
     *
     * @param tokens        选项令牌（不含命令名）
     * @param valuelessFlags 无取值的开关名集合（如 {@code dry-run}）
     * @throws CliUsageException 出现位置参数、未知形态或选项缺值
     */
    public CliArgs(String[] tokens, Set<String> valuelessFlags) {
        Objects.requireNonNull(valuelessFlags, "valuelessFlags must not be null");
        this.valuelessFlags = Set.copyOf(valuelessFlags);
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (!token.startsWith(OPTION_PREFIX)) {
                throw new CliUsageException("无法识别的位置参数: " + token);
            }
            String nameAndValue = token.substring(OPTION_PREFIX.length());
            int eq = nameAndValue.indexOf('=');
            if (eq >= 0) {
                putOption(nameAndValue.substring(0, eq), nameAndValue.substring(eq + 1));
                continue;
            }
            if (this.valuelessFlags.contains(nameAndValue)) {
                values.put(nameAndValue, Boolean.TRUE.toString());
                continue;
            }
            if (i + 1 >= tokens.length) {
                throw new CliUsageException("选项 --" + nameAndValue + " 缺少取值");
            }
            putOption(nameAndValue, tokens[++i]);
        }
    }

    /** 取必需选项；缺失即用法错误。 */
    public String require(String name) {
        String value = values.get(name);
        if (value == null || value.isBlank()) {
            throw new CliUsageException("缺少必需选项 --" + name);
        }
        return value;
    }

    /** 取可选选项；缺失返回默认值。 */
    public String optional(String name, String fallback) {
        String value = values.get(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** 无取值开关是否出现。 */
    public boolean flag(String name) {
        return Boolean.parseBoolean(values.getOrDefault(name, Boolean.FALSE.toString()));
    }

    private void putOption(String name, String value) {
        if (name.isBlank()) {
            throw new CliUsageException("空的选项名");
        }
        if (valuelessFlags.contains(name)) {
            // 值形态（--dry-run=true）与开关语义冲突，直接拒绝避免误读
            throw new CliUsageException("开关 --" + name + " 不接受取值");
        }
        values.put(name, value);
    }
}
