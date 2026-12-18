package io.specferry.core.policy;

/**
 * 权限动作。受控清单，枚举编码即权限码，写入 {@code role_action.action}（docs/04 §2.1）。
 *
 * <p>contract 与 manual 分开授权，禁止通过更新整个 JSON 绕过字段权限。
 */
public enum Action {
    /** 接口与成员文档读取。 */
    CONTRACT_READ("contract.read"),
    /** 接口结构编辑、导入。 */
    CONTRACT_WRITE("contract.write"),
    /** 修改人工说明。 */
    MANUAL_WRITE("manual.write"),
    /** 编辑样例和测试。 */
    TEST_WRITE("test.write"),
    /** 普通环境运行。 */
    REQUEST_RUN("request.run"),
    ENVIRONMENT_USE("environment.use"),
    ENVIRONMENT_MANAGE("environment.manage"),
    /** 仅可委托受信执行器注入，不提供明文读取接口。 */
    SECRET_USE("secret.use"),
    SECRET_ROTATE("secret.rotate"),
    PROJECT_EXPORT("project.export"),
    /** Git 同步与整仓导出，要求具备该范围全部契约读权。 */
    PROJECT_SYNC("project.sync"),
    PROPOSAL_CREATE("proposal.create"),
    PROPOSAL_APPROVE("proposal.approve"),
    DOCS_PUBLISH("docs.publish"),
    DOCS_SHARE("docs.share"),
    MEMBER_MANAGE("member.manage"),
    AUDIT_READ("audit.read"),
    /** 生产运行需在 request.run 之外单独授予。 */
    PRODUCTION_RUN("production.run");

    private final String code;

    Action(String code) {
        this.code = code;
    }

    /** 权限码。 */
    public String code() {
        return code;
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
