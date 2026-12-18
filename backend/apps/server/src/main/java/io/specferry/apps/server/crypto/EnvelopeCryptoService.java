package io.specferry.apps.server.crypto;

import io.specferry.apps.server.SpecFerryProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

/**
 * 主密钥信封加密（P2-02，预留能力）：使用 AES-256-GCM 对服务端数据密钥等敏感字节做加密封装。
 *
 * <p>主密钥来自 {@code specferry.crypto.master-key}（Base64 编码的 32 字节随机数，只经环境变量或
 * Compose secrets 提供）。密文格式为 {@code v1:<nonceB64>:<ciphertextB64>}：
 * <ul>
 *   <li>{@code v1}：密钥/格式版本，写入 AAD 参与认证，后续轮换可扩展 {@code v2}；</li>
 *   <li>nonce：每次加密随机生成的 12 字节，Base64 标准编码；</li>
 *   <li>ciphertext：AES-256-GCM 密文与 128 位认证标签（JDK {@code Cipher} 输出末尾追加 16 字节标签）。</li>
 * </ul>
 *
 * <p>当前仅落地能力与测试，未对业务数据启用加密；主密钥未配置时 {@link #isConfigured()} 返回
 * {@code false}，{@link #encrypt(byte[])} / {@link #decrypt(String)} 抛出明确的
 * {@link IllegalStateException}，不静默降级为明文。
 */
@Component
public class EnvelopeCryptoService {

    /** 当前密文格式版本，同时作为 GCM 的 AAD 绑定版本前缀。 */
    public static final String KEY_VERSION = "v1";

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_CIPHERTEXT_BYTES = TAG_BITS / 8;
    private static final String SEPARATOR = ":";

    private static final String MESSAGE_NOT_CONFIGURED = "信封加密主密钥未配置（仅预留）";

    private final String masterKeyBase64;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired
    public EnvelopeCryptoService(SpecFerryProperties properties) {
        this(properties == null ? null : properties.crypto());
    }

    public EnvelopeCryptoService(SpecFerryProperties.Crypto crypto) {
        this.masterKeyBase64 = crypto == null ? null : crypto.masterKey();
    }

    /** 主密钥是否已配置（非空文本；密钥格式在首次使用时校验）。 */
    public boolean isConfigured() {
        return masterKeyBase64 != null && !masterKeyBase64.isBlank();
    }

    /** 当前密文格式版本。 */
    public String keyVersion() {
        return KEY_VERSION;
    }

    /**
     * 加密明文，返回 {@code v1:<nonceB64>:<ciphertextB64>}。
     *
     * @throws IllegalStateException 主密钥未配置或格式非法
     */
    public String encrypt(byte[] plaintext) {
        Objects.requireNonNull(plaintext, "plaintext must not be null");
        byte[] key = requireMasterKey();
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            secureRandom.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, ALGORITHM),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(KEY_VERSION.getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = cipher.doFinal(plaintext);
            Base64.Encoder encoder = Base64.getEncoder();
            return KEY_VERSION + SEPARATOR + encoder.encodeToString(nonce) + SEPARATOR
                    + encoder.encodeToString(ciphertext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("信封加密失败", e);
        }
    }

    /**
     * 解密 {@code v1:<nonceB64>:<ciphertextB64>}。
     *
     * @throws IllegalArgumentException 密文格式非法、版本不支持或认证标签校验失败（被篡改/密钥不匹配）
     * @throws IllegalStateException    主密钥未配置或格式非法
     */
    public byte[] decrypt(String envelope) {
        byte[] key = requireMasterKey();
        if (envelope == null || envelope.isBlank()) {
            throw new IllegalArgumentException("信封密文不能为空");
        }
        String[] parts = envelope.split(SEPARATOR, -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("信封密文格式非法，应为 v1:<nonceB64>:<ciphertextB64>");
        }
        if (!KEY_VERSION.equals(parts[0])) {
            throw new IllegalArgumentException("不支持的信封密文版本: " + parts[0]);
        }
        byte[] nonce;
        byte[] ciphertext;
        try {
            Base64.Decoder decoder = Base64.getDecoder();
            nonce = decoder.decode(parts[1]);
            ciphertext = decoder.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("信封密文 Base64 编码非法", e);
        }
        if (nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("信封密文 nonce 长度非法，应为 " + NONCE_BYTES + " 字节");
        }
        if (ciphertext.length < MIN_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("信封密文长度非法，缺少认证标签");
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, ALGORITHM),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(KEY_VERSION.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(ciphertext);
        } catch (AEADBadTagException e) {
            throw new IllegalArgumentException("信封密文认证失败（密文可能已被篡改或密钥不匹配）", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("信封解密失败", e);
        }
    }

    /** 解析并校验主密钥；未配置时给出明确的预留提示。 */
    private byte[] requireMasterKey() {
        if (!isConfigured()) {
            throw new IllegalStateException(MESSAGE_NOT_CONFIGURED);
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(masterKeyBase64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("信封加密主密钥不是合法的 Base64 文本");
        }
        if (key.length != KEY_BYTES) {
            throw new IllegalStateException("信封加密主密钥必须是 Base64 编码的 " + KEY_BYTES + " 字节（AES-256）");
        }
        return key;
    }
}
