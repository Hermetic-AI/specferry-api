/**
 * 版本存储端口（docs/00 §4 端口表中的 {@code RevisionStore} / {@code UnitOfWork} 事务边界）。
 *
 * <p>一个协作线内的 revision 串行分配；写入以 (项目, 线, 主体, 幂等键) 幂等；冲突以
 * {@link io.specferry.core.model.revision.RevisionConflict} 表达，映射规则由 API 层决定。
 */
package io.specferry.core.model.revision;
