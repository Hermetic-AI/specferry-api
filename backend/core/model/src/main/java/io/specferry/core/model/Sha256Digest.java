package io.specferry.core.model;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * SHA-256 摘要值。对象摘要、根摘要与幂等输入摘要统一使用本类型，MySQL 中以 BINARY(32) 存储。
 *
 * <p>摘要的权威算法在 Java 实现（RFC 8785 兼容的规范化 JSON 后取 SHA-256），前端预览用同一批向量核对（docs/01 §2）。
 * 本类型只承载摘要值本身，规范化与哈希计算在首批工单中补齐。
 *
 * @param bytes 32 字节摘要
 */
public record Sha256Digest(byte[] bytes) {

    public static final int LENGTH = 32;

    private static final HexFormat HEX = HexFormat.of();

    public Sha256Digest {
        Objects.requireNonNull(bytes, "bytes must not be null");
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("SHA-256 摘要需要 32 字节，实际 " + bytes.length);
        }
        bytes = bytes.clone();
    }

    /** 对输入直接取 SHA-256。 */
    public static Sha256Digest of(byte[] input) {
        try {
            return new Sha256Digest(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256 实现", e);
        }
    }

    /** 由 64 位十六进制还原，只接受小写或大写的合法十六进制。 */
    public static Sha256Digest ofHex(String hex) {
        Objects.requireNonNull(hex, "hex must not be null");
        if (hex.length() != LENGTH * 2) {
            throw new IllegalArgumentException("SHA-256 十六进制需要 64 个字符，实际 " + hex.length());
        }
        try {
            return new Sha256Digest(HEX.parseHex(hex));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("非法的 SHA-256 十六进制: " + hex, e);
        }
    }

    public String toHex() {
        return HEX.formatHex(bytes);
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Sha256Digest other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return toHex();
    }
}
