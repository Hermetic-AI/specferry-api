package io.specferry.core.policy;

import java.util.Objects;

/**
 * 密钥引用。密钥从不进入 IR、文件或平台明文接口，只以别名出现，如环境里的 {@code secret:order-read}（docs/01 §2、docs/04 §2.1）。
 *
 * <p>密钥命名空间 {@code secret} 不能被普通变量遮蔽。
 *
 * @param name 密钥别名
 */
public record SecretRef(String name) {

    private static final String PREFIX = "secret:";

    public SecretRef {
        Objects.requireNonNull(name, "name must not be null");
        if (name.isBlank() || name.startsWith(PREFIX)) {
            throw new IllegalArgumentException("非法的密钥别名: " + name);
        }
    }

    /** 解析 {@code secret:order-read} 形式的引用。 */
    public static SecretRef parse(String ref) {
        Objects.requireNonNull(ref, "ref must not be null");
        if (!ref.startsWith(PREFIX)) {
            throw new IllegalArgumentException("密钥引用必须以 " + PREFIX + " 开头: " + ref);
        }
        return new SecretRef(ref.substring(PREFIX.length()));
    }

    /** 文件与模板中使用的引用写法。 */
    public String ref() {
        return PREFIX + name;
    }

    @Override
    public String toString() {
        return ref();
    }
}
