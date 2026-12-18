package io.specferry.core.model.sync;

import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.ObjectId;

import java.util.List;
import java.util.Objects;

/**
 * 一次同步计划的冻结快照（docs/01 §5「预览」）。
 *
 * <p>{@code planToken} 绑定「绑定基线 + 远端水位」：{@code plan} 时取 SHA-256，{@code apply}
 * 时服务端用绑定当前基线重算比对，二者不一致即基线漂移（拒绝执行过期计划）。差量固定在冻结
 * 的 {@code remoteRev} 上，后续新提交不影响本计划的内容。
 *
 * @param planToken  防漂移令牌（sha256 十六进制），apply 时原样回传
 * @param baseRev    计划所依据的绑定基线 revision（B）
 * @param baseRoot   计划所依据的绑定基线根摘要
 * @param remoteRev  冻结的远端水位（R）
 * @param remoteRoot 冻结水位的根摘要
 * @param changes    B→R 差量；B=0 时为全量导出；无差异时为空列表
 * @param generation 计划时的绑定代次
 */
public record SyncPlan(
        String planToken,
        long baseRev,
        Sha256Digest baseRoot,
        long remoteRev,
        Sha256Digest remoteRoot,
        List<SyncObjectChange> changes,
        long generation, ObjectId bindingId) {

    public SyncPlan {
        Objects.requireNonNull(planToken, "planToken must not be null");
        if (planToken.isBlank()) {
            throw new IllegalArgumentException("planToken 不能为空");
        }
        if (baseRev < 0) {
            throw new IllegalArgumentException("baseRev 不能为负数: " + baseRev);
        }
        if (remoteRev < baseRev) {
            throw new IllegalArgumentException("remoteRev 不得早于 baseRev: " + remoteRev + " < " + baseRev);
        }
        Objects.requireNonNull(baseRoot, "baseRoot must not be null");
        Objects.requireNonNull(remoteRoot, "remoteRoot must not be null");
        changes = List.copyOf(Objects.requireNonNull(changes, "changes must not be null"));
        if (generation < 0) {
            throw new IllegalArgumentException("generation 不能为负数: " + generation);
        }
    }
}
