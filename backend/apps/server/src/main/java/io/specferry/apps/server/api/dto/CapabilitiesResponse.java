package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 当前主体对项目生效的权限动作清单（按钮显隐由服务端权限派生）。
 *
 * @param projectId 项目 ID
 * @param actions   生效的权限码列表（{@link io.specferry.core.policy.Action#code()}）
 */
public record CapabilitiesResponse(String projectId, List<String> actions) {

    public CapabilitiesResponse {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}
