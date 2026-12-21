package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 本地基线快照（docs/01 §3「.specferry/local/ 绑定游标、索引与恢复日志」）。
 *
 * <p>记录「工作树内容 = 平台哪个游标」：{@code generation} 是快照序号（每次落盘基线递增），
 * {@code baseRev} 是平台侧基准 revision，{@code payloads} 是基线内全部对象的
 * <b>扁平形态</b> JSON（外层五键与 payload 平铺，与文件、API 同构，docs/01 §2「规范化」），
 * 以对象 ID 为键。快照整体原子写入 {@code baseline.json}（见 {@link LocalBaselineStore}）。
 *
 * @param generation 快照序号，非负
 * @param baseRev    平台侧基准 revision，非负
 * @param payloads   对象 ID → 扁平形态 JSON；不可修改视图
 */
public record BaselineSnapshot(long generation, long baseRev,
                               Map<ObjectId, ObjectNode> payloads) {

    public BaselineSnapshot {
        if (generation < 0) {
            throw new IllegalArgumentException("generation 必须非负: " + generation);
        }
        if (baseRev < 0) {
            throw new IllegalArgumentException("baseRev 必须非负: " + baseRev);
        }
        Objects.requireNonNull(payloads, "payloads must not be null");
        payloads = Collections.unmodifiableMap(new LinkedHashMap<>(payloads));
    }
}
