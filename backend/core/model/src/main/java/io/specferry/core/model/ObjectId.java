package io.specferry.core.model;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.UUID;

/**
 * 对象身份。采用 UUID v4，客户端可离线生成；规范写法为小写 36 字符，MySQL 中以 BINARY(16) 存储。
 *
 * <p>移动或改名后 ID 保持不变，复制分配新 ID 并重写内部引用（docs/01 §2）。
 *
 * @param value 小写规范形式的 UUID v4
 */
public record ObjectId(String value) {

    private static final int BYTES = 16;

    public ObjectId {
        Objects.requireNonNull(value, "value must not be null");
        if (!isCanonical(value)) {
            throw new IllegalArgumentException("objectId 必须是小写规范形式的 UUID v4: " + value);
        }
    }

    /** 生成一个新的随机 ID。 */
    public static ObjectId newId() {
        return new ObjectId(UUID.randomUUID().toString());
    }

    /** 解析规范字符串，非法时抛出 {@link IllegalArgumentException}。 */
    public static ObjectId of(String value) {
        return new ObjectId(value);
    }

    /** 是否为规范写法：小写、带连字符、36 字符且版本位为 4。 */
    public static boolean isCanonical(String value) {
        if (value == null || value.length() != 36) {
            return false;
        }
        try {
            UUID uuid = UUID.fromString(value);
            return uuid.version() == 4 && uuid.toString().equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** 由 BINARY(16) 还原，字节序与 {@link #toBytes()} 一致。 */
    public static ObjectId fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        if (bytes.length != BYTES) {
            throw new IllegalArgumentException("objectId 需要 16 字节，实际 " + bytes.length);
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        return new ObjectId(new UUID(buffer.getLong(), buffer.getLong()).toString());
    }

    public UUID toUuid() {
        return UUID.fromString(value);
    }

    /** 输出 16 字节大端序：高位 long 在前，与 {@link UUID#getMostSignificantBits()} 一致。 */
    public byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(BYTES).order(ByteOrder.BIG_ENDIAN);
        UUID uuid = toUuid();
        buffer.putLong(uuid.getMostSignificantBits());
        buffer.putLong(uuid.getLeastSignificantBits());
        return buffer.array();
    }
}
