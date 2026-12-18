package io.specferry.apps.server.service;

/**
 * 同步绑定不存在（docs/01 §4：无权知道存在性的资源统一 404）。
 *
 * <p>plan/apply/ack 前按 (project, line) 查不到绑定即抛出，端点层不区分「绑定不存在」与
 * 「项目未登记绑定」。
 */
public class SyncBindingNotFoundException extends RuntimeException {

    public SyncBindingNotFoundException(String message) {
        super(message);
    }
}
