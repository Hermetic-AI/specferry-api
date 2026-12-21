package io.specferry.apps.agent.sync;

import java.nio.file.Path;
import java.util.List;

/**
 * 同步结果结论（docs/01 §5）。
 */
public enum Outcome {
    /** 本地与远端一致，无需任何变更。 */
    UP_TO_DATE,
    /** 完成 plan/apply/ack 闭环。 */
    UPDATED,
    /** 存在待人工解决的合并冲突，未向服务端提交任何变更（退出码 2，docs/03 §1.1）。 */
    CONFLICTS,
    /** 执行失败（原因见 messages）。 */
    ERROR
}
