package io.specferry.core.policy;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * 授权上下文。携带策略版本与附加条件；授权缓存键包含主体、空间、项目、资源、动作、policy_epoch 和到期点（docs/04 §2.2）。
 *
 * <p>{@code attributes} 表达环境是否受保护、资源敏感级别等额外限制，键为受控清单。
 *
 * @param policyEpoch 空间当前的策略版本，权限变动在同一事务内递增
 * @param attributes  附加条件，不可变
 */
public record PolicyContext(long policyEpoch, Map<String, String> attributes) {

    public PolicyContext {
        Objects.requireNonNull(attributes, "attributes must not be null");
        attributes = Collections.unmodifiableMap(Map.copyOf(attributes));
    }

    public static PolicyContext empty(long policyEpoch) {
        return new PolicyContext(policyEpoch, Map.of());
    }
}
