package io.specferry.apps.server.api;

import io.specferry.apps.server.web.TraceIdFilter;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 统一错误响应体。状态码约定（docs/01 §4）：输入无效 422、字段越权 403、冲突 409、无权知道存在性的资源 404。
 *
 * @param code      稳定错误码，前端据此分支
 * @param message   面向人的说明，不含内部细节
 * @param traceId   追踪 ID，用于排障时关联日志
 * @param timestamp 发生时间（UTC）
 * @param errors    字段级错误，无则为空列表
 */
public record ApiError(String code, String message, String traceId, Instant timestamp, List<FieldError> errors) {

    public static final String UNAUTHENTICATED = "UNAUTHENTICATED";
    public static final String FORBIDDEN = "FORBIDDEN";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    public static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    public static final String MALFORMED_REQUEST = "MALFORMED_REQUEST";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    /** docs/01 §4：expectedRev 与当前水位不一致（409）。 */
    public static final String EXPECTED_REV_MISMATCH = "EXPECTED_REV_MISMATCH";
    /** docs/01 §4：对象当前摘要与前置 ifDigest 不一致（409）。 */
    public static final String OBJECT_DIGEST_MISMATCH = "OBJECT_DIGEST_MISMATCH";
    /** docs/01 §4：幂等键已被同一主体用不同请求体使用（409）。 */
    public static final String IDEM_KEY_CONFLICT = "IDEM_KEY_CONFLICT";
    /** docs/01 §4：目标对象不存在（422）。 */
    public static final String OBJECT_NOT_FOUND = "OBJECT_NOT_FOUND";
    /** docs/01 §5：同步基线过期——代次、计划令牌或基线与绑定当前状态不符（409），须重新 plan。 */
    public static final String BASE_EXPIRED = "BASE_EXPIRED";
    /** docs/04 §1：实例已存在管理员，引导码不可再次兑换（409）。 */
    public static final String BOOTSTRAP_ALREADY_DONE = "BOOTSTRAP_ALREADY_DONE";
    /** docs/04 §3：登录失败触发限速锁定（429）。 */
    public static final String TOO_MANY_ATTEMPTS = "TOO_MANY_ATTEMPTS";
    /** docs/03 §4.2：站点当前发布未就绪（409），成员读取内容前须等待构建完成。 */
    public static final String RELEASE_NOT_READY = "RELEASE_NOT_READY";
    /** docs/03 §4.2：发布域乐观并发冲突——slug 冲突、lock_version 不匹配或回滚目标非 READY（409）。 */
    public static final String DOC_CONFLICT = "DOC_CONFLICT";
    /** P1-03：同空间项目 slug 已存在或违反唯一约束（409）。 */
    public static final String PROJECT_CONFLICT = "PROJECT_CONFLICT";
    /** P1-03：同项目协作线重名或协作线 ID 冲突（409）。 */
    public static final String LINE_CONFLICT = "LINE_CONFLICT";
    /** P1-03：项目已归档，不允许写入/修改或读取协作线与快照（409）。 */
    public static final String PROJECT_ARCHIVED = "PROJECT_ARCHIVED";
    /** P1-03：协作线已归档，不允许写入、改名或读取快照（409）。 */
    public static final String LINE_ARCHIVED = "LINE_ARCHIVED";
    /** P1-04：操作会使项目/空间失去最后一个拥有管理权限的成员（409）。 */
    public static final String LAST_ADMIN_PROTECTED = "LAST_ADMIN_PROTECTED";
    /** P2-07：快照对象数量超过服务端上限（422）。 */
    public static final String SNAPSHOT_TOO_LARGE = "SNAPSHOT_TOO_LARGE";

    public static final String OUTBOX_CONFLICT = "OUTBOX_CONFLICT";

    /** docs/24 §4.4：账号处于首登强制改密状态，除改密外的请求一律拒绝（403）。 */
    public static final String PASSWORD_CHANGE_REQUIRED = "PASSWORD_CHANGE_REQUIRED";

    /** docs/25 §4.3：登录方式标识重复、已有绑定账号时删除、FILE 预置被改删（409）。 */
    public static final String LOGIN_PROVIDER_CONFLICT = "LOGIN_PROVIDER_CONFLICT";

    public ApiError {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static ApiError of(String code, String message) {
        return new ApiError(code, message, MDC.get(TraceIdFilter.MDC_KEY), Instant.now(), List.of());
    }

    public static ApiError of(String code, String message, List<FieldError> errors) {
        return new ApiError(code, message, MDC.get(TraceIdFilter.MDC_KEY), Instant.now(), errors);
    }

    /**
     * @param field   出错字段的路径
     * @param code    约束名，如 NotBlank
     * @param message 说明
     */
    public record FieldError(String field, String code, String message) {
        public FieldError {
            Objects.requireNonNull(field, "field must not be null");
            Objects.requireNonNull(code, "code must not be null");
        }
    }
}
