package io.specferry.apps.server.auth;

import io.specferry.core.policy.IdentityProvider;

/**
 * 权限核心表与取值的共享常量（docs/04 §2 P0 子集）。
 *
 * <p>由 {@code AdminTool}（自带 JDBC、不经 Spring）与各 auth 服务共用，避免表名、列名、
 * 角色码与状态值出现魔法值。仅收录两侧确实一致的常量与 SQL。
 */
public final class AuthSchema {

    /** 表名。 */
    public static final String TABLE_USER_ACCOUNT = "user_account";
    public static final String TABLE_IDENTITY = "identity";
    public static final String TABLE_WORKSPACE = "workspace";
    public static final String TABLE_WORKSPACE_MEMBER = "workspace_member";
    public static final String TABLE_PROJECT = "project";
    public static final String TABLE_ROLE = "role";
    public static final String TABLE_ROLE_ACTION = "role_action";
    public static final String TABLE_ROLE_BINDING = "role_binding";
    public static final String TABLE_AUDIT_EVENT = "audit_event";
    public static final String TABLE_INSTANCE_BOOTSTRAP = "instance_bootstrap";
    /** 平台管理员（docs/24 §4.1 第一批，V14）。 */
    public static final String TABLE_INSTANCE_ADMIN = "instance_admin";
    /** 平台级设置（docs/24 §4.1 第一批，V14），键值各一行。 */
    public static final String TABLE_INSTANCE_SETTING = "instance_setting";
    /** 登录方式（docs/25 §4.1，V16）：内置两种类型的第三方登录入口，全部用配置描述。 */
    public static final String TABLE_LOGIN_PROVIDER = "login_provider";

    /** 内置角色码（docs/04 §2.1 默认角色模板的 P0 两档 + docs/24 §2 的空间管理员）。 */
    public static final String ROLE_ADMIN = "admin";
    public static final String ROLE_DEVELOPER = "developer";
    public static final String ROLE_SPACE_ADMIN = "space_admin";

    /** 实体状态取值。 */
    public static final String STATE_ACTIVE = "ACTIVE";
    public static final String STATE_DISABLED = "DISABLED";

    /** 默认空间的 slug：引导码兑换创建（docs/04 §1）。 */
    public static final String DEFAULT_WORKSPACE_SLUG = "default";

    /** 主体与作用域类型编码，与 {@code role_binding.subject_type}/{@code scope_type} 存储一致。 */
    public static final String SUBJECT_TYPE_USER = "user";
    public static final String SCOPE_TYPE_WORKSPACE = "workspace";
    public static final String SCOPE_TYPE_PROJECT = "project";

    /** 本地身份签发方（docs/04 §3：开源版为本地账号）。 */
    public static final String ISSUER_LOCAL = IdentityProvider.LOCAL_ISSUER;

    /** 审计动作：登录与引导码兑换（其余权限动作直接用 {@link io.specferry.core.policy.Action#code()}）。 */
    public static final String ACTION_AUTH_LOGIN = "auth.login";
    public static final String ACTION_AUTH_BOOTSTRAP = "auth.bootstrap";

    /** 默认空间查询：slug 为 default 且处于激活状态（登录审计与未登记项目拒绝审计的归属空间）。 */
    public static final String SQL_SELECT_DEFAULT_WORKSPACE =
            "SELECT id FROM " + TABLE_WORKSPACE + " WHERE slug = ? AND state = ?";

    /** 平台管理员判定：instance_admin 表里存在记录（docs/24 §4.1：改读新表，空间角色不再参与）。 */
    public static final String SQL_HAS_INSTANCE_ADMIN =
            "SELECT COUNT(*) FROM " + TABLE_INSTANCE_ADMIN;

    /** 引导码单行表的全部列（docs/04 §2 P0 子集，单行语义由写入方保证）。 */
    public static final String SQL_INSERT_BOOTSTRAP_CODE =
            "INSERT INTO " + TABLE_INSTANCE_BOOTSTRAP + "(code_hash, expires_at, used_at) VALUES (?, ?, NULL)";

    private AuthSchema() {
    }
}
