package io.specferry.apps.server.service;

/**
 * 文档站点不存在（docs/01 §4：无权知道存在性的资源统一 404）。
 *
 * <p>站点端点在授权前按 siteId 查不到站点即抛出，端点层不区分「站点不存在」与「无权访问」。
 */
public class DocSiteNotFoundException extends RuntimeException {

    public DocSiteNotFoundException(String message) {
        super(message);
    }
}
