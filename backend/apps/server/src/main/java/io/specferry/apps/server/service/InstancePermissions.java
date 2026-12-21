package io.specferry.apps.server.service;

import io.specferry.core.policy.Action;

import java.util.List;

/**
 * 平台权限清单（docs/24 §4.3 第二批 GET /admin/permissions）。
 * 平台层权限不进 {@link Action} 枚举，是这里的代码常量清单（docs/24 §2）；
 * 空间与项目两层直接取 {@link Action} 按 tier 分组。
 */
public final class InstancePermissions {

    /** 平台层权限。 */
    public record Perm(String code, String label, String group, String description, String tier) {
    }

    /** 平台 5 项（docs/24 §2）。内置角色只有「平台管理员」，全量持有。 */
    public static final List<Perm> PLATFORM = List.of(
            new Perm("user.manage", "账号管理", "平台管理", "新建、编辑、停用账号，重置密码，强制下线", "platform"),
            new Perm("instance_admin.manage", "平台管理员", "平台管理", "授予或取消平台管理员", "platform"),
            new Perm("setting.manage", "安全设置", "平台管理", "开放注册等平台级设置", "platform"),
            new Perm("audit.read.all", "全平台审计", "平台管理", "查看全部空间的审计日志", "platform"),
            new Perm("workspace.manage", "空间管理", "平台管理", "新建空间，归档或删除任意空间，代管空间成员与角色", "platform"));

    private InstancePermissions() {
    }

    /** 空间 4 项（Action.Tier.SPACE）。 */
    public static List<Perm> space() {
        return java.util.Arrays.stream(Action.ofTier(Action.Tier.SPACE))
                .map(a -> new Perm(a.code(), a.label(), a.group(), null, "space")).toList();
    }

    /** 项目 18 项（Action.Tier.PROJECT）。 */
    public static List<Perm> project() {
        return java.util.Arrays.stream(Action.ofTier(Action.Tier.PROJECT))
                .map(a -> new Perm(a.code(), a.label(), a.group(), null, "project")).toList();
    }
}
