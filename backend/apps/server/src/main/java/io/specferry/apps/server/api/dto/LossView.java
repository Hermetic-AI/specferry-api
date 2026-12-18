package io.specferry.apps.server.api.dto;

import io.specferry.tooling.formats.ImportLoss;

/**
 * 损失报告条目的 HTTP 视图（docs/03 §3 {@code ImportLoss} 的对外形态，避免把
 * tooling 类型直接暴露进 API 契约）。
 *
 * @param severity 严重级别，仅 {@code warning} / {@code blocked}
 * @param objectId 关联 IR 对象的 UUID v4，文档级损失为 null
 * @param pointer  JSON Pointer 风格定位
 * @param reason   机器可读原因码（UPPER_SNAKE）
 * @param fallback 兜底方案说明
 */
public record LossView(String severity, String objectId, String pointer, String reason, String fallback) {

    /** 由 tooling 损失条目转换。 */
    public static LossView of(ImportLoss loss) {
        return new LossView(loss.severity(), loss.objectId(), loss.pointer(), loss.reason(), loss.fallback());
    }
}
