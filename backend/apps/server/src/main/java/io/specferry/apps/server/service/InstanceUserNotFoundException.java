package io.specferry.apps.server.service;

/**
 * 平台账号不存在（docs/24 §4.3：目标账号不存在返回 404，不暴露存在性以外的信息）。
 */
public class InstanceUserNotFoundException extends RuntimeException {

    public InstanceUserNotFoundException(String message) {
        super(message);
    }
}
