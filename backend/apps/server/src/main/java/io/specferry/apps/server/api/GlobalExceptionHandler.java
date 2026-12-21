package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.BootstrapAlreadyDoneException;
import io.specferry.apps.server.auth.BootstrapCodeInvalidException;
import io.specferry.apps.server.auth.BootstrapRequestException;
import io.specferry.apps.server.auth.TooManyAttemptsException;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.DocContentNotFoundException;
import io.specferry.apps.server.service.DocReleaseNotReadyException;
import io.specferry.apps.server.service.DocReleaseNotFoundException;
import io.specferry.apps.server.service.DocSiteNotFoundException;
import io.specferry.apps.server.service.LastAdminProtectedException;
import io.specferry.apps.server.service.LineArchivedException;
import io.specferry.core.model.revision.ArchivedWriteException;
import io.specferry.apps.server.service.LineConflictException;
import io.specferry.apps.server.service.MemberNotFoundException;
import io.specferry.apps.server.service.OutboxConflictException;
import io.specferry.apps.server.service.OutboxEventNotFoundException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.apps.server.service.ProjectConflictException;
import io.specferry.apps.server.service.WorkspaceConflictException;
import io.specferry.apps.server.service.SnapshotTooLargeException;
import io.specferry.apps.server.service.SyncBindingNotFoundException;
import io.specferry.apps.server.service.SyncRunNotFoundException;
import io.specferry.core.model.doc.DocConflictException;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.sync.SyncConflictException;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.tooling.formats.OpenApiParseException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.RevisionConflict;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 把异常收敛为统一的 {@link ApiError}。响应体不回显内部细节，500 只记日志。
 * 所有 JSON 错误响应显式声明 {@code application/json;charset=UTF-8}。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 错误响应统一 Content-Type：显式 UTF-8，避免中文消息被客户端按默认编码误解。 */
    private static final MediaType JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);

    /** Service 层规则校验没有对应的约束注解，字段错误统一用该码。 */
    private static final String SERVICE_RULE_CODE = "Invalid";

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> invalidBody(MethodArgumentNotValidException ex) {
        List<ApiError.FieldError> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new ApiError.FieldError(error.getField(), firstCode(error), error.getDefaultMessage()))
                .toList();
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.VALIDATION_FAILED, "请求参数校验失败", errors));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> invalidParameter(ConstraintViolationException ex) {
        List<ApiError.FieldError> errors = ex.getConstraintViolations().stream()
                .map(this::toFieldError)
                .toList();
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.VALIDATION_FAILED, "请求参数校验失败", errors));
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
    })
    public ResponseEntity<ApiError> malformed(Exception ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.MALFORMED_REQUEST, "请求无法解析"));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiError> missingHeader(MissingRequestHeaderException ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY,
                ApiError.of(ApiError.MALFORMED_REQUEST, "缺少必需的请求头: " + ex.getHeaderName()));
    }

    @ExceptionHandler(ChangeValidationException.class)
    public ResponseEntity<ApiError> invalidChange(ChangeValidationException ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.VALIDATION_FAILED, "请求参数校验失败",
                List.of(new ApiError.FieldError(ex.field(), SERVICE_RULE_CODE, ex.getMessage()))));
    }

    /**
     * OpenAPI 文档无法按 3.x 解析（docs/03 §3 validate 语义：阻断导入的结构性错误）：
     * 422 MALFORMED_REQUEST。消息由 codec 生成，携带源文档指针（JSON Pointer）与原因，
     * 不回显解析器内部细节。
     */
    @ExceptionHandler(OpenApiParseException.class)
    public ResponseEntity<ApiError> invalidOpenApiDocument(OpenApiParseException ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.MALFORMED_REQUEST, ex.getMessage()));
    }

    /**
     * 版本写入冲突（docs/01 §4）：水位与摘要类冲突 409，目标不存在 422。
     * 消息携带 {@code currentRev} / {@code objectId} 便于前端刷新展示，不回显内部细节。
     */
    @ExceptionHandler(RevisionConflict.class)
    public ResponseEntity<ApiError> conflict(RevisionConflict ex) {
        return switch (ex.reason()) {
            case EXPECTED_REV_MISMATCH -> respond(HttpStatus.CONFLICT, ApiError.of(ApiError.EXPECTED_REV_MISMATCH,
                    "提交基于的版本已过期，当前版本为 " + ex.currentRev() + "，请刷新后重试"));
            case OBJECT_DIGEST_MISMATCH -> respond(HttpStatus.CONFLICT,
                    ApiError.of(ApiError.OBJECT_DIGEST_MISMATCH, objectMessage(ex, "对象内容已被他人更新，请刷新后重试")));
            case IDEM_KEY_CONFLICT -> respond(HttpStatus.CONFLICT, ApiError.of(ApiError.IDEM_KEY_CONFLICT,
                    "该幂等键已用于不同的请求内容，请更换幂等键后重试"));
            case OBJECT_NOT_FOUND -> respond(HttpStatus.UNPROCESSABLE_ENTITY,
                    ApiError.of(ApiError.OBJECT_NOT_FOUND, objectMessage(ex, "目标对象不存在")));
            // 兜底：后续新增原因码（如 LINE_NOT_FOUND）时保持 switch 穷尽；目标不存在语义统一 404
            default -> {
                if ("LINE_NOT_FOUND".equals(ex.reason().name())) {
                    yield respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, "目标协作线不存在"));
                }
                yield respond(HttpStatus.UNPROCESSABLE_ENTITY,
                        ApiError.of(ApiError.VALIDATION_FAILED, objectMessage(ex, "版本写入冲突")));
            }
        };
    }

    /**
     * 协作线不存在：无权知道存在性的资源统一 404（docs/01 §4）。
     */
    @ExceptionHandler(LineNotFoundException.class)
    public ResponseEntity<ApiError> lineNotFound(LineNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    private static String objectMessage(RevisionConflict ex, String fallback) {
        ObjectId objectId = ex.objectId();
        return objectId == null ? fallback : "对象 " + objectId.value() + " " + fallback;
    }

    /**
     * 同步基线过期（docs/01 §5）：代次、计划令牌或基线与绑定当前状态不一致，409 BASE_EXPIRED。
     * 消息提示重新 plan，不回显内部细节。
     */
    @ExceptionHandler(SyncConflictException.class)
    public ResponseEntity<ApiError> syncConflict(SyncConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.BASE_EXPIRED, ex.getMessage()));
    }

    /** 同步绑定不存在：无权知道存在性的资源统一 404（docs/01 §4）。 */
    @ExceptionHandler(SyncBindingNotFoundException.class)
    public ResponseEntity<ApiError> syncBindingNotFound(SyncBindingNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /** 同步 run 不存在：按 runId 查询与 ACK 前核对场景的统一 404。 */
    @ExceptionHandler(SyncRunNotFoundException.class)
    public ResponseEntity<ApiError> syncRunNotFound(SyncRunNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /**
     * 文档站点不存在（docs/03 §4.2）：无权知道存在性的资源统一 404。
     */
    @ExceptionHandler(DocSiteNotFoundException.class)
    public ResponseEntity<ApiError> docSiteNotFound(DocSiteNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /** 目标发布不存在（P2-08）：回滚到不存在/不属于该站点的发布统一 404。 */
    @ExceptionHandler(DocReleaseNotFoundException.class)
    public ResponseEntity<ApiError> docReleaseNotFound(DocReleaseNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /**
     * 站点当前发布已就绪但产物文件缺失（docs/03 §4.2）：按 404 呈现，故障细节只进日志。
     */
    @ExceptionHandler(DocContentNotFoundException.class)
    public ResponseEntity<ApiError> docContentNotFound(DocContentNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /**
     * 站点当前发布未就绪（docs/03 §4.2）：409 RELEASE_NOT_READY，提示等待构建完成。
     */
    @ExceptionHandler(DocReleaseNotReadyException.class)
    public ResponseEntity<ApiError> docReleaseNotReady(DocReleaseNotReadyException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.RELEASE_NOT_READY, ex.getMessage()));
    }

    /**
     * 发布域乐观并发冲突（docs/03 §4.2）：slug 冲突、lock_version CAS 不匹配或回滚目标非 READY，
     * 统一 409。{@code IllegalStateException} 语义按需映射——只映射发布域的
     * {@link DocConflictException}，不全局吞掉其他非法状态。
     */
    @ExceptionHandler(DocConflictException.class)
    public ResponseEntity<ApiError> docConflict(DocConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.DOC_CONFLICT, ex.getMessage()));
    }

    @ExceptionHandler(WorkspaceConflictException.class)
    public ResponseEntity<ApiError> workspaceConflict(WorkspaceConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of("WORKSPACE_CONFLICT", ex.getMessage()));
    }

    /** docs/25：登录方式冲突——标识重复、已有绑定账号时删除、FILE 预置被改删（409）。 */
    @ExceptionHandler(io.specferry.apps.server.service.LoginProviderConflictException.class)
    public ResponseEntity<ApiError> loginProviderConflict(io.specferry.apps.server.service.LoginProviderConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.LOGIN_PROVIDER_CONFLICT, ex.getMessage()));
    }

    /** P1-03：项目 slug 冲突或唯一约束冲突（409 PROJECT_CONFLICT）。 */
    @ExceptionHandler(ProjectConflictException.class)
    public ResponseEntity<ApiError> projectConflict(ProjectConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.PROJECT_CONFLICT, ex.getMessage()));
    }

    /** P1-03：协作线重名或 ID 冲突（409 LINE_CONFLICT）。 */
    @ExceptionHandler(LineConflictException.class)
    public ResponseEntity<ApiError> lineConflict(LineConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.LINE_CONFLICT, ex.getMessage()));
    }

    @ExceptionHandler(ArchivedWriteException.class)
    public ResponseEntity<ApiError> archivedWrite(ArchivedWriteException ex) {
        String code = ex.target() == ArchivedWriteException.Target.PROJECT
                ? ApiError.PROJECT_ARCHIVED : ApiError.LINE_ARCHIVED;
        return respond(HttpStatus.CONFLICT, ApiError.of(code, ex.getMessage()));
    }

    /** P1-03：项目已归档（409 PROJECT_ARCHIVED）。 */
    @ExceptionHandler(ProjectArchivedException.class)
    public ResponseEntity<ApiError> projectArchived(ProjectArchivedException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.PROJECT_ARCHIVED, ex.getMessage()));
    }

    /** P1-03：协作线已归档（409 LINE_ARCHIVED）。 */
    @ExceptionHandler(LineArchivedException.class)
    public ResponseEntity<ApiError> lineArchived(LineArchivedException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.LINE_ARCHIVED, ex.getMessage()));
    }

    /** P1-04：最后一个管理员保护（409 LAST_ADMIN_PROTECTED）。 */
    @ExceptionHandler(LastAdminProtectedException.class)
    public ResponseEntity<ApiError> lastAdminProtected(LastAdminProtectedException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.LAST_ADMIN_PROTECTED, ex.getMessage()));
    }

    /** P1-04：成员不存在（404，无权知道存在性的资源统一 404）。 */
    @ExceptionHandler(MemberNotFoundException.class)
    public ResponseEntity<ApiError> memberNotFound(MemberNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /** docs/24：平台账号不存在（404）。 */
    @ExceptionHandler(io.specferry.apps.server.service.InstanceUserNotFoundException.class)
    public ResponseEntity<ApiError> instanceUserNotFound(io.specferry.apps.server.service.InstanceUserNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /** P2-07：快照对象数量超过上限（422 SNAPSHOT_TOO_LARGE）。 */
    @ExceptionHandler(SnapshotTooLargeException.class)
    public ResponseEntity<ApiError> snapshotTooLarge(SnapshotTooLargeException ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.SNAPSHOT_TOO_LARGE, ex.getMessage()));
    }

    /** outbox 运维入口：事件不存在 404。 */
    @ExceptionHandler(OutboxEventNotFoundException.class)
    public ResponseEntity<ApiError> outboxNotFound(OutboxEventNotFoundException ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, ex.getMessage()));
    }

    /** outbox 运维入口：非 FAILED 事件重放或状态竞态 409。 */
    @ExceptionHandler(OutboxConflictException.class)
    public ResponseEntity<ApiError> outboxConflict(OutboxConflictException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.OUTBOX_CONFLICT, ex.getMessage()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiError> denied(AccessDeniedException ex) {
        return respond(HttpStatus.FORBIDDEN, ApiError.of(ApiError.FORBIDDEN, "没有执行该操作的权限"));
    }

    /**
     * 认证失败（docs/04 §3）：登录凭据无效、会话主体不可解析等，对外统一 401，不区分
     * 「账号不存在」与「密码错误」；具体原因码只进审计。
     */
    @ExceptionHandler(AuthenticationFailed.class)
    public ResponseEntity<ApiError> unauthenticated(AuthenticationFailed ex) {
        return respond(HttpStatus.UNAUTHORIZED, ApiError.of(ApiError.UNAUTHENTICATED, "认证失败，请重新登录"));
    }

    /** docs/04 §3：同一用户名短时间内失败次数达到上限，锁定期间一律 429。 */
    @ExceptionHandler(TooManyAttemptsException.class)
    public ResponseEntity<ApiError> tooManyAttempts(TooManyAttemptsException ex) {
        return respond(HttpStatus.TOO_MANY_REQUESTS, ApiError.of(ApiError.TOO_MANY_ATTEMPTS, "登录尝试过于频繁，请稍后再试"));
    }

    /** docs/04 §1：实例已完成初始化，引导码不可再次兑换。 */
    @ExceptionHandler(BootstrapAlreadyDoneException.class)
    public ResponseEntity<ApiError> bootstrapAlreadyDone(BootstrapAlreadyDoneException ex) {
        return respond(HttpStatus.CONFLICT, ApiError.of(ApiError.BOOTSTRAP_ALREADY_DONE, "实例已完成初始化，无需再次引导"));
    }

    /** docs/04 §1：引导码无效、已过期或已使用，统一 401。 */
    @ExceptionHandler(BootstrapCodeInvalidException.class)
    public ResponseEntity<ApiError> bootstrapCodeInvalid(BootstrapCodeInvalidException ex) {
        return respond(HttpStatus.UNAUTHORIZED, ApiError.of(ApiError.UNAUTHENTICATED, "引导码无效、已过期或已使用"));
    }

    /** 引导请求的业务校验失败（如登录名已存在），按字段错误返回 422。 */
    @ExceptionHandler(BootstrapRequestException.class)
    public ResponseEntity<ApiError> invalidBootstrap(BootstrapRequestException ex) {
        return respond(HttpStatus.UNPROCESSABLE_ENTITY, ApiError.of(ApiError.VALIDATION_FAILED, "请求参数校验失败",
                List.of(new ApiError.FieldError(ex.field(), SERVICE_RULE_CODE, ex.getMessage()))));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiError> notFound(Exception ex) {
        return respond(HttpStatus.NOT_FOUND, ApiError.of(ApiError.NOT_FOUND, "资源不存在"));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> methodNotSupported(HttpRequestMethodNotSupportedException ex) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED, ApiError.of(ApiError.METHOD_NOT_ALLOWED, "不支持的请求方法"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception ex) {
        log.error("未处理的异常", ex);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, ApiError.of(ApiError.INTERNAL_ERROR, "服务内部错误"));
    }

    private ApiError.FieldError toFieldError(ConstraintViolation<?> violation) {
        String code = violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
        return new ApiError.FieldError(violation.getPropertyPath().toString(), code, violation.getMessage());
    }

    /** Spring 的错误码形如 {@code NotBlank.echoRequest.name}，只保留约束名。 */
    private static String firstCode(FieldError error) {
        if (error.getCodes() == null || error.getCodes().length == 0) {
            return "Invalid";
        }
        return error.getCodes()[0].split("\\.", 2)[0];
    }

    private static ResponseEntity<ApiError> respond(HttpStatus status, ApiError body) {
        return ResponseEntity.status(status).contentType(JSON_UTF8).body(body);
    }
}
