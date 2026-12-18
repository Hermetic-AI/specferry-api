package io.specferry.apps.server.service;

/**
 * 项目冲突：同空间内 slug 已存在或违反唯一约束（409 PROJECT_CONFLICT）。
 */
public class ProjectConflictException extends RuntimeException {

    public ProjectConflictException(String message) {
        super(message);
    }
}
