/**
 * 文档视图：固定 revision 的 DocView 构建与安全 HTML 渲染（docs/03 §4.1「同一渲染模型」）。
 *
 * <p>入口为 {@link io.specferry.tooling.docs.DocRenderer}：给定该 revision 的
 * {@link io.specferry.core.model.revision.StoredObject} 集合，产出已排序的
 * {@link io.specferry.tooling.docs.DocView}（sections 按 orderKey 升序、同 orderKey 按 id），
 * 并渲染带目录的整页 HTML。服务端按 orderKey 排序后直接写入 doc.json / index.html。
 *
 * <p><b>安全边界</b>：markdown 子集由 {@link io.specferry.tooling.docs.SafeMarkdown} 自实现——
 * 禁原生 HTML 与 SVG、{@code & < > " '} 全量转义、链接协议白名单（http/https/mailto）、
 * execution.authRef 只显示占位文本；不支持的语法降级为段落文本，渲染不抛 payload 异常。
 * 确定性：时间经构造注入 {@link java.time.Clock}，同一输入两次渲染逐字节一致（docs/03 §4.2 发布验收）。
 *
 * <p>本包只依赖 core:model 与其传递的 Jackson，禁止引用 Spring 与第三方 markdown 库。
 */
package io.specferry.tooling.docs;
