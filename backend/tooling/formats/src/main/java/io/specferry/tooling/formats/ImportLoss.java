package io.specferry.tooling.formats;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 损失报告条目（docs/03 §3）：导入或导出中「无法无损表达」的部分，逐条给出严重级别、
 * 定位指针、原因码与兜底方案。
 *
 * <p>{@code objectId} 指向关联的 IR 对象；文档级损失（如 webhooks 段）没有对应对象时为
 * {@code null}。{@code pointer} 采用 JSON Pointer 风格：导入损失相对源文档
 * （如 {@code /paths/~1orders~1{id}/get}），导出损失相对对象 payload（如
 * {@code /manual/descriptionFile}），整对象级损失为空串。
 *
 * <p>{@code severity} 只有两个取值：{@code warning} 表示降级不阻断；{@code blocked}
 * 表示按 docs/03「阻断项不得静默跳过」必须呈现给调用方，由调用方决定是否终止
 * （本包的 encode 遇到阻断项仍会产出确定性结果，同时如实上报，不中断）。
 *
 * @param severity 严重级别，仅 "warning" / "blocked"
 * @param objectId 关联 IR 对象的 UUID v4 字符串，文档级损失为 null
 * @param pointer  JSON Pointer 风格定位，整对象级为空串
 * @param reason   机器可读原因码，UPPER_SNAKE 风格（如 WEBHOOKS_UNSUPPORTED）
 * @param fallback 兜底方案说明
 */
public record ImportLoss(String severity, String objectId, String pointer, String reason, String fallback) {

    /** 降级不阻断。 */
    public static final String SEVERITY_WARNING = "warning";

    /** 阻断项：必须呈现给调用方，由调用方决定终止或接受。 */
    public static final String SEVERITY_BLOCKED = "blocked";

    public ImportLoss {
        Objects.requireNonNull(severity, "severity must not be null");
        Objects.requireNonNull(pointer, "pointer must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        Objects.requireNonNull(fallback, "fallback must not be null");
        if (!SEVERITY_WARNING.equals(severity) && !SEVERITY_BLOCKED.equals(severity)) {
            throw new IllegalArgumentException("severity 只接受 " + SEVERITY_WARNING + " / " + SEVERITY_BLOCKED + ": " + severity);
        }
        if (objectId != null && !ObjectId.isCanonical(objectId)) {
            throw new IllegalArgumentException("objectId 必须是 UUID v4 或 null: " + objectId);
        }
    }

    /** 构造 warning 条目。 */
    public static ImportLoss warning(String objectId, String pointer, String reason, String fallback) {
        return new ImportLoss(SEVERITY_WARNING, objectId, pointer, reason, fallback);
    }

    /** 构造 blocked 条目。 */
    public static ImportLoss blocked(String objectId, String pointer, String reason, String fallback) {
        return new ImportLoss(SEVERITY_BLOCKED, objectId, pointer, reason, fallback);
    }
}
