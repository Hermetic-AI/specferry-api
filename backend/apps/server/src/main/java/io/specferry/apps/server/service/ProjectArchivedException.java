package io.specferry.apps.server.service;

/**
 * 项目已归档：归档项目不允许写入或读取协作线/快照（409 PROJECT_ARCHIVED）。
 */
public class ProjectArchivedException extends RuntimeException {

    public ProjectArchivedException(String message) {
        super(message);
    }
}
