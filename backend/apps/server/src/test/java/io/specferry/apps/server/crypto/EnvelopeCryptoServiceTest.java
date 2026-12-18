package io.specferry.apps.server.crypto;

import io.specferry.apps.server.SpecFerryProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link EnvelopeCryptoService} 单元测试（P2-02）：往返、随机 nonce、篡改/错钥失败、
 * 未配置提示与密钥格式校验。
 */
class EnvelopeCryptoServiceTest {

    private static String keyBase64(int length, byte seed) {
        byte[] key = new byte[length];
        Arrays.fill(key, seed);
        return Base64.getEncoder().encodeToString(key);
    }

    private static EnvelopeCryptoService serviceWithKey(String base64) {
        return new EnvelopeCryptoService(new SpecFerryProperties.Crypto(base64));
    }

    @Test
    void encryptThenDecryptRoundTripsTextBinaryAndEmpty() {
        EnvelopeCryptoService service = serviceWithKey(keyBase64(32, (byte) 7));

        for (byte[] plaintext : new byte[][] {
                "服务端数据密钥 DEK-2026".getBytes(StandardCharsets.UTF_8),
                new byte[] {0, 1, 2, (byte) 255, 127},
                new byte[0]}) {
            String envelope = service.encrypt(plaintext);

            assertThat(envelope).startsWith(EnvelopeCryptoService.KEY_VERSION + ":");
            assertThat(envelope.split(":", -1)).hasSize(3);
            assertThat(service.decrypt(envelope)).isEqualTo(plaintext);
        }
    }

    @Test
    void eachEncryptionUsesFreshNonce() {
        EnvelopeCryptoService service = serviceWithKey(keyBase64(32, (byte) 9));
        byte[] plaintext = "same-plaintext".getBytes(StandardCharsets.UTF_8);

        String first = service.encrypt(plaintext);
        String second = service.encrypt(plaintext);

        assertThat(first).isNotEqualTo(second);
        String nonceFirst = first.split(":", -1)[1];
        String nonceSecond = second.split(":", -1)[1];
        assertThat(nonceFirst).isNotEqualTo(nonceSecond);
        assertThat(Base64.getDecoder().decode(nonceFirst)).hasSize(12);
    }

    @Test
    void tamperedCiphertextIsRejected() {
        EnvelopeCryptoService service = serviceWithKey(keyBase64(32, (byte) 3));
        String envelope = service.encrypt("secret".getBytes(StandardCharsets.UTF_8));
        String[] parts = envelope.split(":", -1);
        byte[] ciphertext = Base64.getDecoder().decode(parts[2]);
        ciphertext[ciphertext.length - 1] ^= 0x01;
        String tampered = parts[0] + ":" + parts[1] + ":"
                + Base64.getEncoder().encodeToString(ciphertext);

        assertThatThrownBy(() -> service.decrypt(tampered))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("认证失败");
    }

    @Test
    void decryptWithDifferentKeyFailsAuthentication() {
        String envelope = serviceWithKey(keyBase64(32, (byte) 1)).encrypt("secret".getBytes(StandardCharsets.UTF_8));
        EnvelopeCryptoService other = serviceWithKey(keyBase64(32, (byte) 2));

        assertThatThrownBy(() -> other.decrypt(envelope))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("认证失败");
    }

    @Test
    void malformedOrUnsupportedEnvelopeIsRejected() {
        EnvelopeCryptoService service = serviceWithKey(keyBase64(32, (byte) 5));

        assertThatThrownBy(() -> service.decrypt("v2:aaaa:bbbb"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("版本");
        assertThatThrownBy(() -> service.decrypt("not-an-envelope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("格式");
        assertThatThrownBy(() -> service.decrypt("v1:!!!:!!!"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Base64");
        assertThatThrownBy(() -> service.decrypt("v1:AAAA:AAAA"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonce");
        assertThatThrownBy(() -> service.decrypt("v1:" + Base64.getEncoder().encodeToString(new byte[12]) + ":AAAA"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("长度");
        assertThatThrownBy(() -> service.decrypt(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unconfiguredMasterKeyReportsReservedCapability() {
        EnvelopeCryptoService absent = new EnvelopeCryptoService((SpecFerryProperties.Crypto) null);
        EnvelopeCryptoService blank = new EnvelopeCryptoService(new SpecFerryProperties.Crypto("  "));

        for (EnvelopeCryptoService service : new EnvelopeCryptoService[] {absent, blank}) {
            assertThat(service.isConfigured()).isFalse();
            assertThatThrownBy(() -> service.encrypt(new byte[] {1}))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("信封加密主密钥未配置（仅预留）");
            assertThatThrownBy(() -> service.decrypt("v1:AAAA:AAAA"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("信封加密主密钥未配置（仅预留）");
        }
    }

    @Test
    void invalidMasterKeyFormatIsRejectedWithClearMessage() {
        EnvelopeCryptoService wrongLength = serviceWithKey(keyBase64(16, (byte) 1));
        EnvelopeCryptoService invalidBase64 = serviceWithKey("这不是 Base64!!");

        assertThat(wrongLength.isConfigured()).isTrue();
        assertThatThrownBy(() -> wrongLength.encrypt(new byte[] {1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 字节");
        assertThatThrownBy(() -> invalidBase64.encrypt(new byte[] {1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Base64");
    }

    @Test
    void propertiesConstructorExposesCryptoConfiguration() {
        String key = keyBase64(32, (byte) 11);
        SpecFerryProperties properties = new SpecFerryProperties("./data", "", "",
                new SpecFerryProperties.Crypto(key));
        EnvelopeCryptoService service = new EnvelopeCryptoService(properties);

        assertThat(service.isConfigured()).isTrue();
        String envelope = service.encrypt("round-trip".getBytes(StandardCharsets.UTF_8));
        assertThat(new String(service.decrypt(envelope), StandardCharsets.UTF_8)).isEqualTo("round-trip");
        assertThat(properties.limits().maxImportBytes())
                .isEqualTo(SpecFerryProperties.Limits.DEFAULT_MAX_IMPORT_BYTES);
    }
}
