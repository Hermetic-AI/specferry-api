# SpecFerry 错误码表（API v1）

服务端所有错误响应统一为 `ApiError`（见 `docs/api/openapi.yaml`）：

```json
{
  "code": "VALIDATION_FAILED",
  "message": "请求参数校验失败",
  "traceId": "0123456789abcdef0123456789abcdef",
  "timestamp": "2026-12-17T00:00:00Z",
  "errors": [
    { "field": "changes[0].object", "code": "Invalid", "message": "..." }
  ]
}
```

- `code` 是稳定契约，客户端按它分支；`message` 仅面向人，不保证文案稳定，不要解析。
- `traceId` 与响应头 `X-Trace-Id` 一致，排障时用于关联服务端日志。
- 错误码只增不删、不改语义（兼容策略见 `docs/api/openapi.yaml` 的 `info.description`）。

## 顶层错误码

下表列出当前代码中真实存在的错误码（来源：`ApiError` 常量、`GlobalExceptionHandler` 映射、`RequestSizeLimitFilter`）。

| 错误码 | HTTP 状态 | 触发条件 | 客户端建议动作 |
| --- | --- | --- | --- |
| `UNAUTHENTICATED` | 401 | 未登录、会话失效/超时/被撤销、登录凭据无效、引导码无效/过期/已使用、会话主体不可解析 | 跳转登录页重新登录；引导场景重新获取有效引导码 |
| `FORBIDDEN` | 403 | 资源级 RBAC 拒绝（缺 `contract.write` / `manual.write` / `test.write` / `docs.publish` / `project.sync` 等）或 CSRF 令牌校验失败 | 刷新项目能力列表（`GET /capabilities`）按权限隐藏入口；写请求确认已携带 `XSRF-TOKEN` Cookie 对应的 `X-XSRF-TOKEN` 请求头 |
| `NOT_FOUND` | 404 | 资源不存在或无权知道存在性：项目/协作线（`LINE_NOT_FOUND` 语义）、项目成员、同步绑定、同步 run、文档站点、目标发布（含回滚到不存在/不属于该站点的发布）、发布产物文件、未知路由 | 刷新列表或返回上级页面；不要自动重试同一路径 |
| `METHOD_NOT_ALLOWED` | 405 | 请求方法不被端点支持 | 修正 HTTP 方法 |
| `VALIDATION_FAILED` | 422 | 请求体/参数校验失败（`errors[]` 给出字段路径）；服务层业务规则拒绝（路径/幂等键格式、changes 为空或超 `max-changes`、单对象超 `max-object-bytes`、文档为空或超 `max-import-bytes`/对象数/单对象上限、blocked 级导入损失未允许、合并冲突、最终对象集非法、受众非 `MEMBERS`、page/size 非法、发布目标项目与站点不一致等） | 按 `errors[].field` 修正请求后重试；限额类错误降低单次提交规模或拆分导入 |
| `MALFORMED_REQUEST` | 422 | 请求体无法解析为 JSON、缺少必需参数、参数类型不匹配、缺少必需请求头（如 `Idempotency-Key`）、OpenAPI 文档无法按 3.x 解析（消息带源文档 JSON Pointer） | 修正请求体/请求头；OpenAPI 文档按 `message` 中的指针定位修复后重试 |
| `EXPECTED_REV_MISMATCH` | 409 | 变更提交的 `expectedRev` 与协作线当前水位不一致 | 拉取最新快照/水位后重新合并并提交（不要原样重试） |
| `OBJECT_DIGEST_MISMATCH` | 409 | 对象当前摘要与前置 `ifDigest` 不一致 | 刷新对象后重新合并 |
| `IDEM_KEY_CONFLICT` | 409 | 同一主体对同一协作线使用相同 `Idempotency-Key` 但请求体不同（含导入文档不同） | 更换新的幂等键重试；不要复用旧键提交新内容 |
| `OBJECT_NOT_FOUND` | 422 | 变更操作目标对象不存在（如删除/更新不存在的对象） | 刷新快照确认对象 ID |
| `BASE_EXPIRED` | 409 | 多个启用绑定未指定 bindingId、运行与绑定不匹配、绑定已禁用、基线/代次/计划令牌与当前状态不符、run 不存在或已放弃、同一绑定存在待确认 run、同 `runId` 异输入 | 重新执行 `POST /sync/plan` 获取新计划与令牌；必要时查询 `GET /sync/runs/{runId}` 恢复现场 |
| `BOOTSTRAP_ALREADY_DONE` | 409 | 实例已存在管理员，引导码不可再次兑换 | 直接使用登录端点 |
| `TOO_MANY_ATTEMPTS` | 429 | 同一用户名登录失败次数达到上限，处于限速锁定 | 等待锁定窗口结束后重试，或联系管理员 |
| `RELEASE_NOT_READY` | 409 | 站点尚未成功发布，或当前发布状态非 `READY`（`QUEUED`/`BUILDING`/`FAILED`） | 轮询 `GET /sites/{siteId}` 或发布历史分页，待状态变为 `READY` 后再读取内容 |
| `DOC_CONFLICT` | 409 | 发布域乐观并发冲突：站点 slug 重复、`expectedSiteVersion`/`lockVersion` CAS 不匹配、回滚目标非 `READY`、目标发布产物缺失/损坏、目标 revision 根摘要与 `expectedRootHash` 不一致、幂等键同键异体 | 重新读取站点/发布状态后重试；产物损坏需重新创建发布 |
| `PROJECT_CONFLICT` | 409 | 创建/修改项目时同空间 slug 已存在或违反唯一约束 | 更换 slug 或刷新项目列表 |
| `LINE_CONFLICT` | 409 | 创建/改名协作线时同项目名称或 ID 已存在 | 更换协作线名称 |
| `PROJECT_ARCHIVED` | 409 | 项目已归档，仍尝试修改、列出协作线、写入变更或读取快照 | 先调用 `POST /projects/{projectId}/restore` 恢复项目 |
| `LINE_ARCHIVED` | 409 | 协作线已归档，仍尝试写入、改名或读取快照 | 使用活动协作线；需要时恢复/重建协作线 |
| `LAST_ADMIN_PROTECTED` | 409 | 移除或降级成员会使项目/空间失去最后一个具备管理权限的有效成员 | 先授予其他成员 `admin` 或 `member.manage` 再调整 |
| `SNAPSHOT_TOO_LARGE` | 422 | 全量请求对象数或单页 limit 超过 `specferry.limits.max-snapshot-objects`（默认 10000） | 使用 `offset`/`limit` 分页读取或缩小协作线 |
| `OUTBOX_CONFLICT` | 409 | 重放非 FAILED 的 outbox 事件，或重放时状态已被投递器改变 | 刷新事件列表后仅对 FAILED 事件重放 |
| `LOGIN_PROVIDER_CONFLICT` | 409 | 登录方式管理（docs/25）：新建时标识已存在；已有账号用这种方式登录过时删除（只能停用）；由部署配置预置（`managedBy=FILE`）的登录方式被修改或删除 | 更换标识；改为停用；FILE 预置的登录方式只能在部署配置里改 |
| `PAYLOAD_TOO_LARGE` | 413 | 带请求体的写方法（POST/PUT/PATCH）`Content-Length` 超过 `specferry.limits.max-import-bytes` 的 2 倍（默认 20 MiB），由 `RequestSizeLimitFilter` 直接拒绝 | 缩小请求体（拆分文档或提交）后重试 |
| `PASSWORD_CHANGE_REQUIRED` | 403 | 账号处于首登强制改密状态（管理员建号或重置密码后），除 `PUT /auth/password`、`GET /auth/me`、`POST /auth/logout` 外的请求一律拒绝（docs/24） | 先调用 `PUT /auth/password` 修改密码，再继续其他操作 |
| `INTERNAL_ERROR` | 500 | 未预期异常（服务端仅记录日志，不返回内部细节） | 稍后重试；携带 `traceId` 联系维护者排查 |

## 字段级错误码（`errors[].code`）

`errors[]` 只在 422 响应中出现（`ApiError.errors`）。`code` 取值：

- Bean Validation 约束名：`NotBlank`、`NotNull`、`NotEmpty`、`PositiveOrZero`、`Size`、`Pattern` 等；
- 服务层规则校验统一为 `Invalid`。

`errors[].field` 为出错字段路径，例如 `changes[0].object`、`changes[0].id`、`changes[0].ifDigest`、`document`、`changes`、`page`、`size`、`audience`、`slug`、`projectId`、`lineId`、`Idempotency-Key`、`expectedRootHash`。

## 状态码使用约定

| HTTP 状态 | 语义 | 代表错误码 |
| --- | --- | --- |
| 200 | 成功（含幂等重放） | — |
| 401 | 未认证 / 会话无效 / 引导码无效 | `UNAUTHENTICATED` |
| 403 | 已认证但无权限 / CSRF 失败 | `FORBIDDEN` |
| 404 | 资源不存在或无权知道存在性 | `NOT_FOUND` |
| 405 | 方法不支持 | `METHOD_NOT_ALLOWED` |
| 409 | 冲突（并发、幂等、状态机、基线过期、归档、最后管理员保护） | `EXPECTED_REV_MISMATCH`、`OBJECT_DIGEST_MISMATCH`、`IDEM_KEY_CONFLICT`、`BASE_EXPIRED`、`RELEASE_NOT_READY`、`DOC_CONFLICT`、`PROJECT_CONFLICT`、`LINE_CONFLICT`、`PROJECT_ARCHIVED`、`LINE_ARCHIVED`、`LAST_ADMIN_PROTECTED`、`OUTBOX_CONFLICT`、`BOOTSTRAP_ALREADY_DONE`、`LOGIN_PROVIDER_CONFLICT` |
| 413 | 请求体过大（请求体硬闸） | `PAYLOAD_TOO_LARGE` |
| 422 | 输入无效或业务规则拒绝 | `VALIDATION_FAILED`、`MALFORMED_REQUEST`、`OBJECT_NOT_FOUND`、`SNAPSHOT_TOO_LARGE` |
| 429 | 登录限速 | `TOO_MANY_ATTEMPTS` |
| 500 | 服务内部错误 | `INTERNAL_ERROR` |

## 资源限额与 413/422 的当前口径

- `RequestSizeLimitFilter` 在请求进入控制器前按 `Content-Length` 拦截：超过 `specferry.limits.max-import-bytes × 2` 的 POST/PUT/PATCH 直接返回 **413 `PAYLOAD_TOO_LARGE`**；无 `Content-Length` 的分块请求不在此拦截。
- 服务层精确限额（`max-import-bytes`、`max-changes`、`max-object-bytes`、`max-snapshot-objects`、`max-page-size`）目前统一返回 **422 `VALIDATION_FAILED`**，`errors[].field` 为 `document`、`changes`、`changes[i].object`、`page` 或 `size`，`message` 含实际上限值；`size` 超过 `max-page-size` 时按上限收敛而非报错。
- 后续如需把服务层限额统一映射为 413，可在全局异常处理中增加专用异常映射；届时错误码表将追加对应条目，现有 `VALIDATION_FAILED` 语义保持不变。

## 兼容约定

- 错误码遵循“只增不删、不改语义”；新增错误码必须同步更新本表与 `openapi.yaml`。
- 项目成员与审计端点已纳入本表（`PROJECT_CONFLICT`、`LINE_CONFLICT`、`PROJECT_ARCHIVED`、`LINE_ARCHIVED`、`LAST_ADMIN_PROTECTED`、`SNAPSHOT_TOO_LARGE`）。
