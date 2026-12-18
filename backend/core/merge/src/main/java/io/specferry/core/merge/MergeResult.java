package io.specferry.core.merge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;

import java.util.List;
import java.util.Map;

/**
 * 三方合并结果：merged 为合并后的 payload（按输入对象 ID 对齐），conflicts 为待人工解决清单。
 *
 * <p>约定（docs/01 §4「删除写墓碑」、§6「删除对未变写墓碑」）：
 *
 * <ul>
 *   <li><b>墓碑以缺席表达</b>：对象级删除不会出现在 {@link #merged()} 中——凡「出现在 base、
 *       未出现在 merged、且 {@link #conflicts()} 中没有其对应对象级冲突」的 ID，由调用方据此
 *       判定删除意图成立并写墓碑；本引擎自身不写墓碑；</li>
 *   <li><b>冲突不阻断</b>：merged 是「基线 + 全部无冲突改动」的预览，冲突处保留基线值（基线
 *       缺失则缺席），调用方按 {@link #conflicts()} 决定阻断提交或展示基线/本地/远端/预览供
 *       选边、编辑（docs/01 §6 表格「并发改同一参数的类型」）；</li>
 *   <li>两个字段均为不可变快照，构造时防御性拷贝，null 视为空集合。</li>
 * </ul>
 *
 * @param merged    合并后的对象 payload，键与输入对象 ID 对齐；被删除或无法收敛的对象缺席
 * @param conflicts 待人工解决清单，冲突全部收集于此，从不抛异常
 */
public record MergeResult(Map<ObjectId, ObjectNode> merged, List<MergeConflict> conflicts) {

    public MergeResult {
        merged = merged == null ? Map.of() : Map.copyOf(merged);
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
    }
}
