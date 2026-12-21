package io.specferry.core.policy;

/**
 * 权限动作。受控清单，枚举编码即权限码，写入 {@code role_action.action}（docs/04 §2.1，docs/24 §2）。
 *
 * <p>contract 与 manual 分开授权，禁止通过更新整个 JSON 绕过字段权限。
 *
 * <p>权限分三层（docs/24 §2）：{@code PROJECT} 用于项目内的操作，{@code SPACE} 只管空间自身
 * （成员、角色、设置、新建项目），互不混用。角色只能从本层权限里选（服务端按 {@link #tier()} 校验）。
 * 平台层权限（账号管理、平台管理员等）不进本枚举，是代码常量清单（docs/24 §2）。
 */
public enum Action {
    /** 接口与成员文档读取。 */
    CONTRACT_READ("contract.read", "读取接口与文档", "接口契约", Tier.PROJECT),
    /** 接口结构编辑、导入。 */
    CONTRACT_WRITE("contract.write", "编辑接口结构", "接口契约", Tier.PROJECT),
    /** 修改人工说明。 */
    MANUAL_WRITE("manual.write", "修改人工说明", "接口契约", Tier.PROJECT),
    /** 编辑样例和测试。 */
    TEST_WRITE("test.write", "编辑样例与测试", "接口契约", Tier.PROJECT),
    /** 普通环境运行。 */
    REQUEST_RUN("request.run", "普通环境运行", "运行与环境", Tier.PROJECT),
    ENVIRONMENT_USE("environment.use", "使用环境", "运行与环境", Tier.PROJECT),
    ENVIRONMENT_MANAGE("environment.manage", "管理环境配置", "运行与环境", Tier.PROJECT),
    /** 仅可委托受信执行器注入，不提供明文读取接口。 */
    SECRET_USE("secret.use", "使用密钥", "密钥", Tier.PROJECT),
    SECRET_ROTATE("secret.rotate", "轮换密钥", "密钥", Tier.PROJECT),
    PROJECT_EXPORT("project.export", "导出项目", "交付", Tier.PROJECT),
    /** Git 同步与整仓导出，要求具备该范围全部契约读权。 */
    PROJECT_SYNC("project.sync", "Git 同步", "交付", Tier.PROJECT),
    PROPOSAL_CREATE("proposal.create", "提交变更提案", "协作", Tier.PROJECT),
    PROPOSAL_APPROVE("proposal.approve", "批准变更", "协作", Tier.PROJECT),
    DOCS_PUBLISH("docs.publish", "发布文档站", "交付", Tier.PROJECT),
    DOCS_SHARE("docs.share", "创建外链", "交付", Tier.PROJECT),
    MEMBER_MANAGE("member.manage", "管理项目", "管理", Tier.PROJECT),
    AUDIT_READ("audit.read", "查看项目审计", "管理", Tier.PROJECT),
    /** 生产运行需在 request.run 之外单独授予。 */
    PRODUCTION_RUN("production.run", "生产环境运行", "运行与环境", Tier.PROJECT),
    /** 添加、移除成员，调整空间角色（docs/24 §2 空间权限）。 */
    WORKSPACE_MEMBER_MANAGE("workspace.member.manage", "管理空间成员", "空间管理", Tier.SPACE),
    /** 新建自定义角色，调整角色权限。 */
    WORKSPACE_ROLE_MANAGE("workspace.role.manage", "管理空间角色", "空间管理", Tier.SPACE),
    /** 修改空间名称与标识；空间归档、恢复与删除沿用同一权限（存量行为不变）。 */
    WORKSPACE_UPDATE("workspace.update", "修改空间设置", "空间管理", Tier.SPACE),
    /** 在空间里新建项目；项目的归档、恢复、删除属于项目权限。 */
    PROJECT_CREATE("project.create", "新建项目", "空间管理", Tier.SPACE);

    /** 权限所属层级（docs/24 §2）。 */
    public enum Tier {
        /** 项目内操作。 */
        PROJECT,
        /** 空间自身管理。 */
        SPACE
    }

    private final String code;

    /** 界面显示的中文名（docs/24：界面只显示中文名，不出现权限码）。 */
    private final String label;

    /** 项目权限在矩阵里的分组名；空间权限统一归「空间管理」。 */
    private final String group;

    private final Tier tier;

    Action(String code, String label, String group, Tier tier) {
        this.code = code;
        this.label = label;
        this.group = group;
        this.tier = tier;
    }

    /** 权限码。 */
    public String code() {
        return code;
    }

    /** 界面显示的中文名。 */
    public String label() {
        return label;
    }

    /** 分组名。 */
    public String group() {
        return group;
    }

    /** 所属层级。 */
    public Tier tier() {
        return tier;
    }

    /** 本层级的全部权限。 */
    public static Action[] ofTier(Tier tier) {
        return java.util.Arrays.stream(values()).filter(a -> a.tier == tier).toArray(Action[]::new);
    }

    public static Action fromCode(String code) {
        for (Action action : values()) {
            if (action.code.equals(code)) {
                return action;
            }
        }
        throw new IllegalArgumentException("未登记的权限码: " + code);
    }
}
