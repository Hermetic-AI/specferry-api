package io.specferry.apps.server.service;

/**
 * 目标发布不存在（P2-08/N-B12）：回滚到不存在或不存在的发布 ID 时返回 404，
 * 不暴露该发布是否属于其他站点。
 */
public class DocReleaseNotFoundException extends RuntimeException {

    public DocReleaseNotFoundException(String message) {
        super(message);
    }
}
