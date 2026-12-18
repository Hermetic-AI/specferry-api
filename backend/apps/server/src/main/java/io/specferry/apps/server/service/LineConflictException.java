package io.specferry.apps.server.service;

/**
 * 协作线冲突：同项目内名称重复或协作线 ID 已存在（409 LINE_CONFLICT）。
 */
public class LineConflictException extends RuntimeException {

    public LineConflictException(String message) {
        super(message);
    }
}
