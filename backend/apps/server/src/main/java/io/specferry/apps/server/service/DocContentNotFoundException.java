package io.specferry.apps.server.service;

/**
 * 发布产物文件缺失（docs/03 §4.2：站点当前发布已 READY 但产物不在数据目录）。
 *
 * <p>按 404 呈现：产物缺失意味着该发布内容不可用，与「站点不存在」同等对待，
 * 构建或存储故障细节只进日志。
 */
public class DocContentNotFoundException extends RuntimeException {

    public DocContentNotFoundException(String message) {
        super(message);
    }
}
