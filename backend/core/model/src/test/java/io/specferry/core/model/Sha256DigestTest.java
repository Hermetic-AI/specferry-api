package io.specferry.core.model;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Sha256DigestTest {

    // FIPS 180-4 标准向量："abc"
    private static final String ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void matchesStandardVector() {
        assertThat(Sha256Digest.of("abc".getBytes(StandardCharsets.UTF_8)).toHex()).isEqualTo(ABC);
    }

    @Test
    void hexRoundTrip() {
        Sha256Digest digest = Sha256Digest.ofHex(ABC);

        assertThat(digest.toHex()).isEqualTo(ABC);
        assertThat(Sha256Digest.ofHex(ABC.toUpperCase())).isEqualTo(digest);
        assertThat(digest.bytes()).hasSize(32);
    }

    @Test
    void defensiveCopiesKeepDigestImmutable() {
        byte[] source = new byte[32];
        Sha256Digest digest = new Sha256Digest(source);
        source[0] = 1;
        byte[] exposed = digest.bytes();
        exposed[1] = 2;

        assertThat(digest.bytes()).containsOnly(0);
    }

    @Test
    void rejectsMalformedInput() {
        assertThatThrownBy(() -> new Sha256Digest(new byte[31])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Sha256Digest.ofHex("not-hex")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Sha256Digest.ofHex("zz" + ABC.substring(2)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
