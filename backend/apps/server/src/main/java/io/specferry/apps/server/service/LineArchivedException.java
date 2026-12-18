package io.specferry.apps.server.service;

/**
 * 协作线已归档：归档线不允许写入、改名或读取快照（409 LINE_ARCHIVED）。
 */
public class LineArchivedException extends RuntimeException {

    public LineArchivedException(String message) {
        super(message);
    }
}
