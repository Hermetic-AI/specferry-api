package io.specferry.apps.server.service;

/**
 * 站点当前发布未就绪（docs/03 §4.2：current_release_id 为空或目标发布非 READY）。
 *
 * <p>成员读取站点内容前核对；409 RELEASE_NOT_READY，提示稍后重试等待构建完成。
 */
public class DocReleaseNotReadyException extends RuntimeException {

    public DocReleaseNotReadyException(String message) {
        super(message);
    }
}
