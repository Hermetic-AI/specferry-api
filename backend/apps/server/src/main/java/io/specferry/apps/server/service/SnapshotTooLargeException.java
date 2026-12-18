package io.specferry.apps.server.service;

/**
 * 快照对象数量超过上限（422 SNAPSHOT_TOO_LARGE），避免单次响应过大拖垮服务端。
 */
public class SnapshotTooLargeException extends RuntimeException {

    public SnapshotTooLargeException(String message) {
        super(message);
    }
}
