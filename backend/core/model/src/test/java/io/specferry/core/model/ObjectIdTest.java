package io.specferry.core.model;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ObjectIdTest {

    private static final String CANONICAL = "114c65a9-e826-4240-be44-10a729b04e17";

    @Test
    void parsesCanonicalUuidV4() {
        ObjectId id = ObjectId.of(CANONICAL);

        assertThat(id.value()).isEqualTo(CANONICAL);
        assertThat(id.toUuid()).isEqualTo(UUID.fromString(CANONICAL));
    }

    @Test
    void generatedIdsAreV4AndCanonical() {
        for (int i = 0; i < 1000; i++) {
            ObjectId id = ObjectId.newId();

            assertThat(id.toUuid().version()).isEqualTo(4);
            assertThat(id.value()).isEqualTo(id.value().toLowerCase());
            assertThat(ObjectId.isCanonical(id.value())).isTrue();
        }
    }

    @Test
    void roundTripsThroughSixteenBytes() {
        ObjectId id = ObjectId.newId();

        assertThat(ObjectId.fromBytes(id.toBytes())).isEqualTo(id);
        assertThat(id.toBytes()).hasSize(16);
    }

    @Test
    void bytesAreBigEndianUuid() {
        ObjectId id = ObjectId.of(CANONICAL);

        // 114c65a9-e826-4240-be44-10a729b04e17 的大端序字节
        assertThat(ObjectId.fromBytes(new byte[] {
                0x11, 0x4c, 0x65, (byte) 0xa9, (byte) 0xe8, 0x26, 0x42, 0x40,
                (byte) 0xbe, 0x44, 0x10, (byte) 0xa7, 0x29, (byte) 0xb0, 0x4e, 0x17})).isEqualTo(id);
    }

    @Test
    void rejectsUppercaseCompactAndNonV4Forms() {
        assertThatThrownBy(() -> ObjectId.of(CANONICAL.toUpperCase()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectId.of(CANONICAL.replace("-", "")))
                .isInstanceOf(IllegalArgumentException.class);
        // 版本位不是 4
        assertThatThrownBy(() -> ObjectId.of("95899cd0-0335-1550-8827-02c77453b220"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectId.of((String) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsWrongByteLength() {
        assertThatThrownBy(() -> ObjectId.fromBytes(new byte[15]))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
