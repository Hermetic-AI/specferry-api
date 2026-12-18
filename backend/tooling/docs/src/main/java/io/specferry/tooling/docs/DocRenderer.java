package io.specferry.tooling.docs;

import io.specferry.core.model.revision.StoredObject;

import java.util.List;

/**
 * 文档视图渲染门面（docs/03 §4.1「同一渲染模型」：固定 revision + 筛选范围 → DocView → HTML）。
 *
 * <p>实现须是无状态的确定性渲染：同一对象集与同一 revision 两次渲染输出逐字节一致
 * （时间戳经构造注入固定 {@link java.time.Clock}）。渲染不得抛出 payload 形状相关的异常，
 * 无法识别的字段按缺省降级。
 */
public interface DocRenderer {

    /**
     * 构建固定 revision 的文档视图。
     *
     * @param objects   该 revision 的对象现行版本集合（存储读模型，payload 为纯 payload）
     * @param rev       固定 revision，写入 {@link DocView#sourceRev()}
     * @param siteTitle 站点标题缺省值（settings 携带 title 时优先用 settings）
     * @return 已排序的文档视图
     */
    DocView render(List<StoredObject> objects, long rev, String siteTitle);

    /**
     * 渲染带目录与全部 section 的整页 HTML。
     *
     * @param view 文档视图（{@link #render} 的产物）
     * @return 完整 HTML 页面（以 {@code <!DOCTYPE html>} 开头）
     */
    String renderIndexHtml(DocView view);
}
