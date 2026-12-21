package io.specferry.adapters.file;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * 同目录原子替换写（docs/01 §3「临时文件写完 fsync 后同卷替换，Windows 锁定失败保留原件和重试记录」）。
 *
 * <p>流程：目标同目录建临时文件 → 写入全部字节 → {@code FileChannel.force} 落盘 →
 * {@code ATOMIC_MOVE} 同卷替换（文件系统不支持原子移动时退 {@code REPLACE_EXISTING}）；
 * Windows 下目标被其他进程占用抛 {@link AccessDeniedException}，最多重试
 * {@link #MAX_ATTEMPTS} 次、每次间隔 {@link #RETRY_INTERVAL_MILLIS} 毫秒，仍失败则删除临时文件、
 * 抛出携带原因的 {@link IOException}，原目标文件保持不动。
 *
 * <p>本类只提供静态工具，无状态。
 */
final class AtomicFiles {

    /** 总尝试次数：首次写入 + 重试 3 次（docs/01 §3「重试 3 次」）。 */
    private static final int MAX_ATTEMPTS = 4;

    /** 重试间隔毫秒：等 Windows 上短暂的文件句柄占用（杀毒、索引、编辑器）释放。 */
    private static final long RETRY_INTERVAL_MILLIS = 100L;

    /** 临时文件名后缀：调用方（如 {@link LocalBaselineStore}）据此断言不留半成品。 */
    static final String TEMP_SUFFIX = ".tmp";

    private AtomicFiles() {
    }

    /**
     * 原子地把字节写入目标路径（覆盖既有内容；目标目录自动创建）。
     *
     * @param target 目标文件（须位于已存在或可创建的目录内）
     * @param bytes  完整内容
     * @throws IOException 目录创建、写盘、替换最终失败；失败时目标原文件保持不变
     */
    static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(bytes, "bytes must not be null");
        Path dir = target.toAbsolutePath().normalize().getParent();
        Files.createDirectories(dir);
        // 临时文件与目标同目录（同卷）：保证替换可用 ATOMIC_MOVE
        Path temp = Files.createTempFile(dir, target.getFileName().toString() + ".", TEMP_SUFFIX);
        IOException lastDenied = null;
        try {
            writeAndForce(temp, bytes);
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                try {
                    moveReplacing(temp, target);
                    return;
                } catch (AccessDeniedException e) {
                    // Windows 文件被占用：保留原件，退避后重试
                    lastDenied = e;
                    Thread.sleep(RETRY_INTERVAL_MILLIS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(temp);
            throw new IOException("原子写入被中断: " + target, e);
        } catch (IOException e) {
            deleteQuietly(temp);
            throw e;
        }
        deleteQuietly(temp);
        throw new IOException("目标文件持续被占用，替换失败（已重试 " + MAX_ATTEMPTS + " 次）: " + target,
                lastDenied);
    }

    /** 写入全部字节并 fsync（内容 + 元数据）。 */
    private static void writeAndForce(Path temp, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    /** 优先 ATOMIC_MOVE；文件系统不支持原子移动时退 REPLACE_EXISTING（docs/01 §3）。 */
    private static void moveReplacing(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 静默删除临时文件（清理失败不影响主流程，交由操作系统临时目录回收）。 */
    private static void deleteQuietly(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException e) {
            // 忽略：临时文件残留不破坏目标文件
        }
    }
}
