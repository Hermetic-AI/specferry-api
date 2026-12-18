package io.specferry.core.model.doc;

/**
 * 发布生命周期状态（docs/03 §4.2）。
 *
 * <p>状态机：{@code QUEUED → BUILDING → READY | FAILED}。只有 READY 的发布可作为站点的
 * {@code current_release_id}（构建成功即切换）与回滚目标；FAILED 保留 error 现场待排查。
 */
public enum DocReleaseState {

    /** 已入队，等待构建 worker 认领。 */
    QUEUED,

    /** 已被 worker 认领，构建中。 */
    BUILDING,

    /** 构建成功，manifest 就绪，可作为站点当前发布或回滚目标。 */
    READY,

    /** 构建失败（终态，保留 error 现场），站点保持原发布不变。 */
    FAILED
}
