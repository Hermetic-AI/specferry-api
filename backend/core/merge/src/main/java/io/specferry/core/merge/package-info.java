/**
 * 三方合并引擎（docs/01 §6「合并规则与验收」）：对基线 B、本地 L 与远端 R 做对象集合级与
 * JSON Pointer 级的确定性合并，供 Git 双向同步的预览与应用阶段使用（docs/01 §5）。
 *
 * <p>入口为 {@link io.specferry.core.merge.ThreeWayMerge}；冲突不抛异常，以
 * {@link io.specferry.core.merge.MergeConflict} 收集进 {@link io.specferry.core.merge.MergeResult}，
 * 由调用方决定阻断提交或转人工选边、编辑；对象级删除以「merged 缺席」表达，墓碑由调用方写。
 *
 * <p>本包保持纯 Java：只依赖 JDK、Jackson 与 core:model（规范化用 CanonicalJson），
 * 禁止引用 Spring（由 verifyLayering 强制）。
 */
package io.specferry.core.merge;
