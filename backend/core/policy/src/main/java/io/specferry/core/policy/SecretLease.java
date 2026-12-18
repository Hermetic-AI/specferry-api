package io.specferry.core.policy;

import java.time.Instant;
import java.util.Arrays;

/**
 * 密钥租约：按需解密的短期明文。用完必须 {@link #close()} 抹除；{@link #toString()} 不含明文。
 *
 * <p>本机密钥存系统钥匙串，服务端用 AES-GCM 信封加密；持有 {@code secret.use} 仅可委托受信执行器注入，不提供明文读取接口。
 */
public final class SecretLease implements AutoCloseable {

    private final byte[] value;
    private final Instant expiresAt;

    public SecretLease(byte[] value, Instant expiresAt) {
        this.value = value.clone();
        this.expiresAt = expiresAt;
    }

    /** 明文字节副本。租约关闭后返回空数组。 */
    public byte[] value() {
        synchronized (this) {
            return value.clone();
        }
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }

    @Override
    public void close() {
        synchronized (this) {
            Arrays.fill(value, (byte) 0);
        }
    }

    @Override
    public String toString() {
        return "SecretLease[expiresAt=" + expiresAt + ", value=****]";
    }
}
