/**
 * Git 适配（docs/00 ADR-006、docs/01 §3「Git 目录约定」）。
 *
 * <p>{@link io.specferry.adapters.git.GitCli} 以受控参数调用系统 Git CLI：ProcessBuilder 参数数组、
 * 独立工作目录、每条命令独立超时（默认 30 秒，可配置），覆盖本地命令——
 * {@code status --porcelain}、{@code rev-parse}、{@code add -A + commit --no-verify}、
 * {@code merge --ff-only}、{@code worktree add/remove}（docs/01 §5「在临时 worktree 基于 H 生成 C」）。
 * {@link io.specferry.adapters.git.GitCommandException} 携带命令数组摘要、退出码与 stderr 摘要
 * （非快进等失败时 message 含 git 原始 stderr 摘要）。
 *
 * <p>安全边界（docs/01 §3，逐条落实位置见 {@link io.specferry.adapters.git.GitCli} 类注释）：
 * 仓库路径由调用方确认为可信目录；禁用自动 hooks（commit --no-verify）、递归子模块更新、
 * 外部 diff 与不受信任过滤器；ref/commit-ish 只接受 {@code [A-Za-z0-9._/-]} 且不以 {@code -}
 * 开头，防参数注入；P0 不含 pull/fetch/push 等网络命令，也不做凭据管理（复用 OS 凭据管理器）。
 * 未知来源仓库先仅以数据方式打开，不交给本包做写操作。
 *
 * <p>模块零第三方依赖（adapters/git/build.gradle）：仅 JDK ProcessBuilder + 参数数组。
 */
package io.specferry.adapters.git;
