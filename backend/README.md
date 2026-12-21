# 契舟 SpecFerry

接口契约，双端摆渡。后端为 JDK 17 + Spring Boot 3.5.16 的模块化单体，数据落 MySQL 8.4，本机 Agent 与 CLI 共用同一套纯 Java 内核。

设计文档在上一级的 [`../docs/`](../docs/)，本仓库是它的实现骨架：

| 文档 | 内容 |
|---|---|
| [00 总体架构与技术选型](../docs/00-总体架构与技术选型方案.md) | 系统边界、架构决策、开源内核与公司版、实施次序 |
| [01 核心数据模型与 Git 双向同步](../docs/01-核心数据模型与Git双向同步方案.md) | 对象身份、IR v1、目录约定、MySQL 表、同步协议、合并规则 |
| [02 双端联通与全协议调试引擎](../docs/02-双端联通与全协议调试引擎方案.md) | Agent 配对与授权、执行内核、HTTP / WS / SSE |
| [03 代码自动同步与多格式导入导出](../docs/03-代码自动同步与多格式导入导出方案.md) | 转换管道、Markdown 与在线站点、发布事务 |
| [04 权限体系与私有化部署](../docs/04-权限体系与私有化部署方案.md) | 用户与角色、认证与审计、Compose、备份与应急 |

## 目录结构

轻量起步：只保留有实现的模块（7 个），目标终态布局见 docs/00 §4；未列出的模块（core/merge、adapters/file|git|http|ws|sse|auth-local、tooling/formats、apps/agent|cli）在对应工单开工时再加回。

| 模块 | 职责 | 方案 | 现状 |
|---|---|---|---|
| `contract/` | IR 外层 Schema、跨端样例、产品标识 | 01 §2 | 样例与 Schema 一致性有测试守护 |
| `core/model/` | IR v1 对象模型、RFC 8785 规范化、摘要、revision/outbox/sync/doc 端口 | 01 §2 §4–§5、03 §4 | `ObjectId`、`CanonicalJson`（RFC Appendix B 全向量）、`ObjectDigest`、`RevisionStore`/`OutboxHandler`/`SyncStore`/`DocStore` 端口族 |
| `core/merge/` | 三方合并引擎（JSON Pointer 递归、三态区分、数组整段冲突） | 01 §6 | 验收向量逐字实现，30 用例 |
| `core/policy/` | 身份、鉴权、目录、密钥与审计端口 | 04 §2–§3 | 端口签名与方案一致，含 18 个权限码的受控清单 |
| `core/runner/` | 调试执行内核 | 02 §1–§2 | `ProtocolProvider`、`RunHandle`、`RunEvent`、限额 |
| `adapters/git/` | 系统 Git CLI（argv 数组、ff-only、worktree、注入校验） | 00 ADR-006 | 13 用例；零第三方依赖，无网络命令 |
| `adapters/http/` | HTTP 传输（OkHttp 事件流、取消/超时/截断限额） | 02 §2.2 | 10 用例全绿；事件流经 `SubmissionPublisher` |
| `adapters/mysql/` | JDBC 版本存储、outbox 派发器、同步协议存储、发布存储、RBAC 策略、审计落库 | 01 §4–§5、03 §4、04 §2 | V1–V10 迁移；幂等回执（含无效果提交）、首次建线并发串行化、SKIP LOCKED 拉取、同步输入摘要、发布租约/条件切站/失败退避、outbox 等待/投递尝试分离与 lease token |
| `tooling/docs/` | DocView 构建与安全 HTML 渲染（markdown 子集、注入防护、确定性输出） | 03 §4.1 | 28 用例；密钥引用只出占位符 |
| `tooling/formats/` | OpenAPI 3.x 与 cURL 双向 Codec | 03 §3 | 导入/导出/损失报告/确定性输出，59 用例（cURL：POSIX/PowerShell 分词、@file 拒绝、密钥占位） |
| `apps/server/` | Spring Boot 服务端 | 00 ADR-001 | 安全链、会话轮换/超时/撤销、登录双维度限速、RBAC、审计查询、项目/协作线/成员管理、变更/导入导出/同步/站点发布 API、发布 worker 暂存与恢复、指标与健康探针 |
| `testkit/` | SPI 契约、样例仓库、协议假服务的夹具 | 00 §4 | SSE 固定测试输入 |
| `ui/` | Vue 工作台与站点分包 | 00 ADR-003 | 由前端线单独维护，见其目录内的说明 |

代码采集方向（`tooling/scanner`、`maven`、`gradle`）按 docs/00 的范围备注**暂缓**。

## 快速开始

环境：JDK 17。Gradle 用仓库自带的 wrapper（9.3.0），不需要另外安装。

```sh
./gradlew build                 # 编译 + 测试 + 依赖方向校验，不依赖外部 MySQL / Redis
./gradlew verifyLayering        # 只跑依赖方向校验
./gradlew :apps:server:test     # 只跑服务端测试
```

### 本地启动服务端

需要 MySQL 8.4。默认只绑定 `127.0.0.1:8080`，首次启动时自动执行迁移。

```sh
docker run -d --name specferry-mysql -p 127.0.0.1:3306:3306 \
  -e MYSQL_DATABASE=specferry -e MYSQL_USER=specferry -e MYSQL_PASSWORD=<密码> \
  -e MYSQL_ROOT_PASSWORD=<root密码> mysql:8.4

SPRING_DATASOURCE_PASSWORD=<密码> ./gradlew :apps:server:bootRun

curl http://127.0.0.1:8080/actuator/health/readiness   # {"status":"UP"}
curl http://127.0.0.1:8080/api/v1/meta                   # 产品名、版本、API 版本
```

API 文档页（Swagger UI）：启动后打开 `http://127.0.0.1:8080/docs`（重定向到 `/swagger-ui/index.html`）；机器可读文档为 `http://127.0.0.1:8080/v3/api-docs`，两者均无需登录即可查看。

首次启动空库时自动创建超级管理员 admin 和默认空间。本机开发启用 SPRING_PROFILES_ACTIVE=local 时默认密码为 1234，仅限本机使用。可设置环境变量 SPECFERRY_ADMIN_PASSWORD（3–128 位）覆盖密码。其他环境未设置密码时自动生成随机密码并仅在首次启动控制台显示。已有用户的数据库不会新增管理员或重置密码。直接在登录页使用用户名和密码登录。

登录失败限速：同用户名 15 分钟内 5 次失败锁 15 分钟（429 `TOO_MANY_ATTEMPTS`）。写操作需要 CSRF：先任意 GET 拿到 `XSRF-TOKEN` Cookie，回传 `X-XSRF-TOKEN` 请求头。

| 接口 | 说明 |
|---|---|
| `POST /api/v1/auth/bootstrap` `login` `logout`、`GET /api/v1/auth/me` | 旧版引导码兑换（默认关闭）、登录/登出、当前用户；登录成功轮换会话 ID，会话受空闲/绝对超时与撤销约束 |
| `GET/POST /api/v1/projects`、`PATCH /api/v1/projects/{p}`、`POST .../archive` `/restore` | 项目列表（默认排除归档）、创建项目并原子创建 main 线、改名、归档/恢复；重复 slug 409 `PROJECT_CONFLICT` |
| `GET/POST /api/v1/projects/{p}/lines`、`PATCH .../lines/{l}`、`POST .../archive` | 协作线列表/创建/改名/归档；重名 409 `LINE_CONFLICT`，归档项目/线写入 409 `PROJECT_ARCHIVED`/`LINE_ARCHIVED` |
| `GET/POST /api/v1/projects/{p}/members`、`PATCH/DELETE .../members/{u}`、`GET .../effective-permissions` | 成员列表、授予/调整/移除项目角色、解释有效权限来源；最后一个管理员保护 409 `LAST_ADMIN_PROTECTED` |
| `GET /api/v1/audits` | 审计分页查询（projectId/workspaceId/actorId/action/resource/trace/from/to + page/size），需 `audit.read` |
| `POST /api/v1/projects/{p}/doc-shares` | 创建选中接口的只读快照。登录后提交 `{title, documents}`，每次 1–1000 个接口，最多 16 MiB。本地项目用 `local`，在线项目使用项目 UUID 并要求 `docs.publish`。201 返回 `{id, token}`，令牌仅显示一次。 |
| `GET /api/v1/admin/*`、`GET /api/v1/admin/users/{userId}/access`、`GET /api/v1/admin/access/check` | 用户与权限管理（docs/24）：概览、账号增删改查（临时密码只显示一次）、重置密码（首登强制改密 403 `PASSWORD_CHANGE_REQUIRED`）、强制下线、平台管理员授予/取消（不能对自己、最后一个启用的平台管理员不能取消/停用 409 `LAST_ADMIN_PROTECTED`）、开放注册开关、三层权限清单与账号访问概览/权限检查。全部要求平台管理员；审计跨空间可查。 |
| `GET/POST/PUT/DELETE /api/v1/workspaces/{id}/roles` | 角色清单与自定义角色（docs/24 三层拆分）：`kind=SPACE`（空间角色，权限只有 4 项空间权限）与 `kind=PROJECT`（项目角色；`projectId` 非空为项目专属角色）；builtin 只读，自定义角色只能从本层权限里选，使用中的角色不能删除。 |
| `GET/POST/PATCH/DELETE /api/v1/workspaces/{id}/members` | 空间成员两字段（docs/24）：`spaceRole`（不传即空间成员）与 `projectRole`（空间内项目角色，继承到全部项目）；移出空间用 DELETE。角色变更后对方需重新登录。 |
| `POST /api/v1/auth/providers/{code}/login` · `GET .../start` · `GET .../callback` | 第三方登录（docs/25）：自定义登录接口（账号密码交由对方系统校验，首次登录自动建号并套用默认角色）与 OpenID Connect（授权码流程）。匿名免 CSRF；失败对外统一 401，原因只进审计。登录方式是实例上的一条配置，由管理接口维护。 |
| `GET/POST/PUT/DELETE /api/v1/admin/login-providers` · `PUT .../{id}/state` · `GET .../capabilities` · `POST .../test` | 登录方式管理（docs/25，要求平台管理员）：两种内置类型（CUSTOM_HTTP / OIDC），全部用配置描述；客户端密钥加密保存（读取只回「已设置」）；删除有绑定账号时 409；测试连接用当场输入的账号现场测，不落库不回令牌。 |
| `GET /api/v1/projects/{p}/doc-shares`、`DELETE .../doc-shares/{id}` | 查询个人分享列表（ID、标题、接口数和创建时间）或按 ID 撤销。权限要求同创建，限创建者本人操作。 |
| `GET /api/v1/public/doc-shares/{token}` | 任何持有链接的人均可读取该快照，后续编辑不会同步。撤销后或项目归档期间返回 404。请在分享前检查说明、路径和示例中是否包含敏感内容，部署时避免在访问日志记录分享令牌。 |
| `POST /api/v1/projects/{p}/lines/{l}/changes` | 变更提交（docs/01 §4），需 `contract.write`。请求头 `Idempotency-Key`（UUID），体为 `{expectedRev, changes:[{op: upsert/delete, object/id, ifDigest?}]}`。同键同体重放原 revision 与原提交根摘要（同时返回 `currentRev/currentRootHash`），同键异体 409；无效果提交也保留幂等回执；水位不符 409 `EXPECTED_REV_MISMATCH`；目标不存在 422 `OBJECT_NOT_FOUND`；同请求重复对象 422；提交前按最终对象集做父子/成环/单例/HTTP 必填字段校验。 |
| `POST .../lines/{l}/import/openapi` · `/preview` | 导入/预览 OpenAPI 3.0/3.1（JSON/YAML 自动探测），需 `contract.write`（人工/测试字段变化另需对应权限）。按稳定身份合并并保留已有 ID/manual/examples/tests；重复导入同内容不增版；blocked 损失默认 422，`allowLossy=true` 才允许；预览返回 `planToken`，导入默认须回传 `expectedRev`/`planToken` 校验基准未漂移（漂移 409）；解析失败 422 带 pointer。 |
| `GET .../lines/{l}/export/openapi?format=json\|yaml` | 导出当前版本为 OpenAPI 3.0.3，需 `contract.read`；format=json 为确定性输出。 |
| `GET /api/v1/projects/{p}/lines/{l}/diagnostics` · `POST .../diagnostics/repair-duplicate-settings` | 只读诊断重复 SETTINGS 与结构冲突（列出冲突对象、来源 rev、保留候选与修复端点），需 `contract.read`；确认保留项后携带 `Idempotency-Key` 与 `{keepObjectId, expectedRev}` 调用修复，删除其余重复 SETTINGS 并经 `ChangeService` 产生可追溯新 revision（水位漂移 409）。 |
| `POST /api/v1/sync/bindings` · `GET /api/v1/sync/bindings` · `GET/PATCH /api/v1/sync/bindings/{bindingId}` · `DELETE .../{bindingId}` / `POST .../disable` | 建立/列出/查看/更新/禁用同步绑定（docs/01 §5），需 `project.sync`；绑定 = 项目 + 协作线 + 仓库实例 + ref + 子目录，记录创建者；更新仅允许未禁用绑定且唯一键冲突 409。 |
| `POST /api/v1/sync/plan` | 按 bindingId 锁定绑定，仅一个启用绑定时允许省略。冻结远端水位 R，返回基线 B→R 的差量（B=0 时全量导出）与 planToken；服务端不信任客户端摘要，apply 后由服务端独立计算根摘要。 |
| `POST /api/v1/sync/apply` | 按 bindingId 锁定绑定，先核对 runId 与完整输入摘要。同一运行异输入返回 409。新运行再校验代次、计划和对象，原子写入版本、运行和冲突记录。客户端对合并结果自行比对根摘要后再快进本地 Git。 |
| `POST /api/v1/sync/ack` · `POST /api/v1/sync/runs/{runId}/abandon` · `GET /api/v1/sync/runs/{runId}` | 幂等确认基线、放弃待确认 run、查询恢复指引（未提交原样重试，DB_APPLIED 直接 ACK，ABANDONED 拒绝 ACK）。 |
| `POST /api/v1/projects/{projectId}/sites` | 建立文档站点（docs/03 §4.2），需 `docs.publish`；audience P0 只支持 MEMBERS；支持 `Idempotency-Key`。 |
| `POST /api/v1/sites/{siteId}/releases` · `GET /api/v1/sites/{siteId}/releases?page&size` · `POST .../{releaseId}/retry` `/cancel` | 发布：校验项目/线/rev/rootHash 真实存在（可选 `expectedRootHash`），指定 expectedSiteVersion（CAS），release 进入 QUEUED；支持 `Idempotency-Key`；worker 以租约认领、暂存构建、校验来源 root 与产物完整性后原子发布，仅当站点发布意图仍指向本发布时切站；发布历史支持分页；人工重试仅限 FAILED、人工取消仅限 QUEUED/BUILDING。 |
| `POST /api/v1/sites/{siteId}/rollback` | 回滚：只允许切到 READY 且产物完整的历史发布，CAS 校验 expectedSiteVersion；推进发布序号使在途旧构建失去上线资格；目标发布不存在 404。 |
| `GET /api/v1/sites/{siteId}/content` · `/index.html` | 成员站查看：需登录且具备 `contract.read`；读取前校验 manifestHash 与文件摘要，返回固定 revision 的 DocView / 整页 HTML。 |
| `GET /api/v1/projects/{p}/outbox` · `POST .../outbox/{eventId}/retry` | outbox 运维查询（按状态/条数）与 FAILED 事件重放，需项目 `audit.read`；重放写审计 |
| `GET /actuator/metrics` | 暴露 outbox 积压/失败、发布队列/最老队列时长/超期构建数、构建次数与耗时、版本提交/冲突、导入损失等指标（Actuator 仅内网暴露）；告警阈值建议见 [`docs/api/alert-rules.md`](docs/api/alert-rules.md) |

RBAC 拒绝、登录事件、项目/协作线/成员管理与发布操作写入 `audit_event`；未知用户名登录失败使用确定性占位主体审计。

### 镜像与 Compose

```sh
./gradlew :apps:server:bootJar
docker build -f deploy/Dockerfile -t specferry/server:0.1.0-SNAPSHOT .
```

之后的步骤见 [deploy/README.md](deploy/README.md)。

## 约定

### 依赖方向

```
apps → tooling → adapters → core → contract
```

- 反向依赖禁止；`apps` 不能被任何模块依赖。
- `core` 只依赖 JDK 与 Jackson，**禁止引用 Spring**。它借用 Spring Boot BOM 的版本约束，但不引入任何 Spring 构件。
- `testkit` 只能出现在测试配置中。
- 每个模块的 `check` 都会运行 `checkLayering`；违反时构建失败并列出具体依赖。

`core:model` 这类嵌套路径会隐式产生 `:core`、`:adapters` 等容器项目，它们不是模块，没有构建脚本。

### 包命名

统一 `io.specferry.*`。包名与产品名均为拟定，公开发布前另做核验（docs/00）。模块与目录名的对应：`adapters/auth-local` → `io.specferry.adapters.authlocal`。

### 配置来源

服务端配置只有两类真源，改错位置无效：

| 类型 | 位置 | 说明 |
|---|---|---|
| 应用参数 | `apps/server/src/main/resources/application.yml` | 全部键用环境变量占位，仓库里不含任何密钥 |
| 环境变量 | 启动环境或 Compose | 见下表 |

| 环境变量 | 说明 | 默认 |
|---|---|---|
| `SPECFERRY_DB_URL` | JDBC URL | `jdbc:mysql://127.0.0.1:3306/specferry?connectionTimeZone=UTC&rewriteBatchedStatements=true` |
| `SPECFERRY_DB_USERNAME` | 数据库账号 | `specferry` |
| `SPRING_DATASOURCE_PASSWORD` | 数据库密码，**不落配置文件** | 无 |
| `SPECFERRY_FLYWAY_ENABLED` | 启动时迁移 | `true`；生产改为迁移服务后关闭 |
| `SPECFERRY_BIND_ADDRESS` / `SPECFERRY_PORT` | 监听地址与端口 | `127.0.0.1` / `8080` |
| `SPECFERRY_FORWARD_HEADERS_STRATEGY` | 是否信任代理的转发头 | `none`；放在反代之后设为 `native` |
| `SPECFERRY_COOKIE_SECURE` | 会话 Cookie 的 Secure 标记 | `false`；HTTPS 部署设为 `true` |
| `SPECFERRY_DATA_DIR` | blobs、releases、tmp 的根目录 | `./data` |
| `SPECFERRY_PUBLIC_URL` / `SPECFERRY_DOCS_URL` | 工作台与文档站点对外地址 | 空 |
| `SPECFERRY_CRYPTO_MASTER_KEY` | 信封加密主密钥的 Base64 文本（当前仅预留能力，未接入业务数据） | 无 |
| `SPECFERRY_LIMIT_MAX_IMPORT_BYTES` / `SPECFERRY_LIMIT_MAX_CHANGES` | 导入文档字节上限（10 MiB）/ 单次变更条数上限（2000） | 见 `application.yml` |
| `SPECFERRY_LIMIT_MAX_OBJECT_BYTES` / `SPECFERRY_LIMIT_MAX_SNAPSHOT_OBJECTS` / `SPECFERRY_LIMIT_MAX_PAGE_SIZE` | 单对象字节（1 MiB）/ 全量快照、单页或单次导入对象上限（10000）/ 分页上限（100） | 见 `application.yml` |
| `SPECFERRY_SESSION_IDLE_TIMEOUT_MINUTES` / `SPECFERRY_SESSION_ABSOLUTE_TIMEOUT_HOURS` | 会话空闲/绝对超时 | 30 / 8 |
| `SPECFERRY_DOCS_MAX_BUILD_ATTEMPTS` / `SPECFERRY_DOCS_LEASE_SECONDS` / `SPECFERRY_DOCS_BUILD_TIMEOUT_SECONDS` | 发布构建最大尝试、租约与单构建超时 | 3 / 60 / 60 |
| `SPECFERRY_DOCS_MAX_OBJECTS` / `SPECFERRY_DOCS_MAX_ARTIFACT_BYTES` | 单次发布对象数量上限（超限构建失败并退避）/ 单发布产物字节上限（默认 10 MiB） | 10000 / 10485760 |
| `SPECFERRY_DOCS_WORKER_CONCURRENCY` | 单实例发布 worker 并发认领数（跨站点并行，同站点由 `BUILDING` 守卫保序；多实例经 `SKIP LOCKED` 并行） | 1 |
| `SPECFERRY_DOCS_SCHEDULER_ENABLED` | 发布 worker 后台调度开关（测试环境关闭后由测试显式 `pollOnce()` 驱动） | true |
| `SPECFERRY_SNAPSHOT_MAX_OBJECTS` | 快照与导入对象上限的旧键，新键优先（快照超过返回 422 `SNAPSHOT_TOO_LARGE`） | 10000 |

### 数据库迁移

脚本放在 `adapters/mysql/src/main/resources/db/migration/`，命名 `V<序号>__<主题>.sql`。约定：InnoDB、utf8mb4、UTC `DATETIME(6)`、ID 为 `BINARY(16)`（小写规范 UUID v4 的 16 字节）。

`V1__revision_core.sql` 是 docs/01 §4 的四张核心表原文。docs/04 的鉴权表与 docs/01 的配套表（`sync_binding`、`outbox` 等）只有列摘要，留给对应工单设计后补充。

### 测试

- 默认 `./gradlew build` 不依赖外部 MySQL / Redis：需要数据库的上下文测试（`*IT`）会跳过。
- HTTP 契约用 `@WebMvcTest` 切片测试；完整上下文用 `@SpringBootTest`。
- 新模块的通用依赖（JUnit 5、AssertJ、Boot BOM）由根构建统一注入，模块只声明自己需要的。

#### 真实 MySQL 集成门禁（P1-11）

`*IT` 仅在设置 `SF_IT_MYSQL_URL` 时启用。合入涉及版本存储、导入幂等、发布竞态、同步状态机、认证会话或 outbox 的改动前，必须跑通以下门禁（使用独立测试库，避免清表用例污染开发库）：

```sh
# 启动 MySQL 8.4 测试容器（示例，账号/库名按环境调整）
docker run -d --name specferry-mysql -p 127.0.0.1:3306:3306 \
  -e MYSQL_DATABASE=specferry_it -e MYSQL_USER=specferry -e MYSQL_PASSWORD=specferry_dev_pw \
  -e MYSQL_ROOT_PASSWORD=root_dev_pw mysql:8.4

export SF_IT_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/specferry_it?connectionTimeZone=UTC&allowPublicKeyRetrieval=true&useSSL=false'
export SF_IT_MYSQL_USER=specferry
export SF_IT_MYSQL_PASSWORD=specferry_dev_pw

# 必须 --no-build-cache --rerun-tasks，防止 Gradle 缓存跳过 IT
./gradlew --offline :adapters:mysql:test :apps:server:test \
  --no-build-cache --rerun-tasks --continue
```

覆盖的关键并发/故障场景：首次写入并发建线仅一个成功（其余 409）、无效果提交幂等回执与同键异体冲突、历史重放返回原 rev/root 与当前 head、并发同键只增一版、并发首次导入一胜一拒、重复导入不增版且保留对象 ID/manual/test、不同文档同路径更新且旧版本可查、首次同步 plan 全量导出、同 runId 异输入拒绝、发布乱序完成/构建中回滚/租约过期回收/重复回填拒绝/旧 worker 迟到拒绝、回滚不存在发布 404、会话轮换/超时/撤销、outbox 缺失 handler 等待/租约接管、全新实例 bootstrap→建项目→导入导出→建站发布→读取的端到端流程。默认构建输出中 `SKIPPED` 的 IT 表示门禁未执行，不得视为通过。

也可使用门禁脚本（跳过任一 IT 即非 0 失败）：

```powershell
$env:SF_IT_MYSQL_PASSWORD = 'specferry_dev_pw'
.\scripts\verify-mysql-it.ps1 `
  -MysqlUrl 'jdbc:mysql://127.0.0.1:3306/specferry_it?connectionTimeZone=UTC&allowPublicKeyRetrieval=true&useSSL=false' `
  -MysqlUser specferry
```

`OpenApiContractTest` 自动校验 `docs/api/openapi.yaml` 的关键路径/操作/schema 与 `docs/api/error-codes.md` 错误码一致性（不依赖 MySQL，默认构建执行）。当前真实 MySQL 8.4 全量集成覆盖 8 个 IT 文件、60 个用例（0 skipped）。

### 错误响应

所有错误返回统一结构：

```json
{ "code": "VALIDATION_FAILED", "message": "请求参数校验失败", "traceId": "…", "timestamp": "…", "errors": [ { "field": "name", "code": "NotBlank", "message": "…" } ] }
```

状态码按 docs/01 §4：输入无效 422、字段越权 403、冲突 409、无权知道存在性的资源 404、未登录 401。冲突类错误码：`EXPECTED_REV_MISMATCH`、`OBJECT_DIGEST_MISMATCH`、`IDEM_KEY_CONFLICT`（409）；`OBJECT_NOT_FOUND`、`VALIDATION_FAILED`、`MALFORMED_REQUEST`（422）。`traceId` 来自请求头 `X-Trace-Id`（合法时沿用，否则重新生成），同时写入日志 MDC。

### 依赖仓库

默认先走阿里云镜像再回落 Maven Central，本机实测快约 70 倍。境外 CI 或需要直连官方源时：

```sh
./gradlew build -Pspecferry.cnMirror=false
```

## 已知事项

- **Flyway 基线**：Boot 3.5.16 的 BOM 管理的是 Flyway 11.7.2，启动时会记录一条“MySQL 8.4 比本版本测试范围新”的推荐升级提示。迁移实际执行正常。是否覆盖为更新的 Flyway 属于基线决策，尚未处理。
- **object_head 无摘要列**：V1 迁移与 docs/01 §4 原文一致，当前对象摘要落在 `object_version`，存储读取整线时以 head↔version 联表取得。若大协作线下读放大成为瓶颈，再加反规范化迁移。
- **change_set.source 恒为 `api`**：`ChangeCommand` 契约暂无 source 字段，P0 唯一写入口就是平台 API；Git 同步等来源接入时再进契约。
- **审计的边界**：未知用户名登录失败使用确定性占位主体（不暴露用户名）落审计；`beforeHash/afterHash`、`policy_epoch` 留待后续迭代。
- **同步的边界**：`applySync` 的 ChangeCommand.actorId 取真实登录主体并写入 sync_run；同一 runId 的完整输入摘要（含 conflicts）不一致返回 409。合并冲突由客户端解决后随 apply 落 `sync_conflict` 留痕；本机侧（Git 工作树构建候选提交、YAML 读写）属 Agent 工单。
- **发布的边界**：`release_resource` 登记幂等；构建使用租约、暂存目录与原子移动，切站受 `publish_seq/target_release_id` 约束；站点内容读取与回滚前均校验 manifestHash 与文件摘要；单次构建受对象数量/产物字节上限、单构建超时与同站点串行约束，失败按 5s/10s/…封顶 60s 退避且不阻塞其他站点；`max-releases-per-site` 历史保留配额、外链（share_grant）、搜索索引、主题版本留待后续迭代。`specferry.docs.worker-concurrency` 控制单实例并行认领数（默认 1），跨站点并行由有界线程池与 `SKIP LOCKED` 实现，同站点保序由 `BUILDING` 守卫实现。
- **会话与限速的边界**：会话注册/撤销与登录限速为单实例内存实现，多实例部署需替换为共享会话/共享限速存储。
- **信封加密的边界**：`EnvelopeCryptoService` 已落地 AES-256-GCM 能力与测试，但尚未接入业务数据加密，未配置主密钥时明确报错，见 `docs/api/envelope-crypto.md`。
- **公司版 SPI**：docs/00 §4 的端口中，方案给出签名的已定义（`IdentityProvider`、`PolicyProvider`、`DirectorySync`、`SecretProvider`、`ProtocolProvider`、`AuditSink`、`RevisionStore`、`OutboxHandler`、`SyncStore`、`DocStore`）；只给了名字的（`UnitOfWork`、`BlobStore`、`TransportFactory`、`FormatCodec` SPI、`DocTheme`）与 SPI 注册机制（`id / spiMajor / minCore / capabilities`）留给对应工单设计。
- **尚未实现**：Agent 应用（回环服务/Native Messaging/本地 Git 侧同步/YAML 文件）、协作 SSE 提醒、Mock/测试场景、WS/SSE 传输、cURL 导入的服务端端点（Codec 已就绪）。API 契约与错误码见 [`docs/api/openapi.yaml`](docs/api/openapi.yaml) 与 [`docs/api/error-codes.md`](docs/api/error-codes.md)。

## 下一步

最后一张大工单：

1. **Agent 应用线**（届时加回 `apps:agent` + `adapters:file`）：回环服务与配对 → 本地 YAML/文件读写 → Git 工作树同步客户端（复用 `core/merge` + `adapters/git` + 同步协议）→ 统一事件流接 HTTP 传输。之后的迭代进入 P1（协作细化、Mock/测试场景、格式矩阵扩充）。
