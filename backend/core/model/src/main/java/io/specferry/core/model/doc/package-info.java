/**
 * 文档发布域模型（docs/03 §4.2「发布事务」）。
 *
 * <p>一个项目可建多个文档站点（{@link io.specferry.core.model.doc.DocSite}），每次发布生成一条
 * {@link io.specferry.core.model.doc.DocRelease}（固定项目/协作线/revision），由后台 worker 构建产物
 * 后置 READY 并切换站点的 {@code current_release_id}；{@code lock_version} 承担建发布与切换/回滚的
 * 乐观并发（CAS）。存储端口为 {@link io.specferry.core.model.doc.DocStore}。
 */
package io.specferry.core.model.doc;
