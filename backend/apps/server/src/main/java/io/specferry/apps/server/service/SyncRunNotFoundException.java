package io.specferry.apps.server.service;

/**
 * 同步 run 不存在（docs/01 §5「恢复」）：按 runId 查询或 ACK 前核对场景的统一 404。
 */
public class SyncRunNotFoundException extends RuntimeException {

    public SyncRunNotFoundException(String message) {
        super(message);
    }
}
