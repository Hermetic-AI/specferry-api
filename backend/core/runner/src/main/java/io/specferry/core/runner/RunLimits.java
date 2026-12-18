package io.specferry.core.runner;

import java.time.Duration;

/**
 * 单次运行的资源限额。默认值全部取自 docs/02：连接 10 秒、普通请求 60 秒；未确认块最多 32 个或 4 MiB；
 * 拥塞超过 15 秒标记 SLOW_CONSUMER 并取消；响应前 2 MiB 预览；帧时间线每 50 ms 批量刷新，
 * 内存环形窗最多 2,000 帧或 16 MiB。
 *
 * @param maxUnackedBlocks   未确认块上限
 * @param maxUnackedBytes    未确认字节上限
 * @param slowConsumerTimeout 背压暂停读取后仍拥塞的容忍时间
 * @param connectTimeout     连接超时
 * @param requestTimeout     普通请求总超时
 * @param streamIdleTimeout  流式响应的空闲超时
 * @param previewMaxBytes    响应预览上限
 * @param frameFlushInterval 帧时间线批量刷新间隔
 * @param ringMaxFrames      内存环形窗帧数上限
 * @param ringMaxBytes       内存环形窗字节上限
 */
public record RunLimits(
        int maxUnackedBlocks,
        long maxUnackedBytes,
        Duration slowConsumerTimeout,
        Duration connectTimeout,
        Duration requestTimeout,
        Duration streamIdleTimeout,
        long previewMaxBytes,
        Duration frameFlushInterval,
        int ringMaxFrames,
        long ringMaxBytes) {

    private static final long MIB = 1024L * 1024L;

    public static RunLimits defaults() {
        return new RunLimits(32, 4 * MIB, Duration.ofSeconds(15),
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofSeconds(60),
                2 * MIB, Duration.ofMillis(50), 2_000, 16 * MIB);
    }
}
