package io.specferry.apps.agent.cli;

/**
 * Agent CLI 的进程退出码（docs/03 §1.1：0 成功、1 失败、2 冲突待审阅、3 授权或网络失败）。
 *
 * <p>本实现固定的细分约定（docs/03 §1.1 退出码表的 CLI 落地）：
 * <ul>
 *   <li>0：命令成功，含同步结论 UP_TO_DATE / UPDATED；</li>
 *   <li>1：执行失败或用法错误（含协议类拒绝 404/409/422 与引擎错误）；</li>
 *   <li>2：同步存在待人工解决的冲突（CONFLICTS），CI 据此发布差异报告并等待审批；</li>
 *   <li>3：授权或网络失败——含「尚未配置/未登录」「密码不可得」、登录失败（401/429）、
 *       会话过期（401/403/429）与网络错误。</li>
 * </ul>
 */
public final class ExitCodes {

    /** 成功（含同步 UP_TO_DATE / UPDATED）。 */
    public static final int OK = 0;

    /** 执行失败或用法错误（含协议类拒绝与引擎错误）。 */
    public static final int ERROR = 1;

    /** 存在待人工解决的同步冲突（CONFLICTS）。 */
    public static final int CONFLICTS = 2;

    /** 授权或网络失败（未配置/未登录、凭据无效、限速、会话过期、网络错误）。 */
    public static final int AUTH_OR_NETWORK = 3;

    private ExitCodes() {
    }
}
