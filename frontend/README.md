# 契舟 SpecFerry · 工作台前端

SpecFerry 的 Web 工作台。技术选型见 `../docs/00-总体架构与技术选型方案.md`（ADR-003），界面真源为 `../SpecFerry.html` 高保真原型（本项目为其 Vue 3 实现），目录与组件约定参考 `../ui/UI-SPEC.md`。

> - **网页端**只使用在线项目。未登录、退出登录或会话过期后进入登录页。只读文档分享链接仍可免登录访问。
> - **桌面端**未登录时使用本地集合或已打开的文件夹工作区，登录后自动进入在线项目，退出后返回本地。登录不自动上传、覆盖或删除本地集合。
> - 项目菜单只负责选择项目与分支。导入和导出始终跟随当前项目或本地集合，旧的模式偏好和网址参数不再切换数据源。
> - 能力状态以 `src/utils/capabilities.ts` 为**单一真源**（设置页「能力边界」与下表同步维护），避免演示态与真实能力文案漂移。

## 能力矩阵（与 `src/utils/capabilities.ts` 同步）

状态：**真实** = 真实执行/可用（备注中的 CORS 等限制需知悉）；**有限/演示** = 非完整保护或明确演示；**桌面专属** = Web 端不可用，需桌面客户端；**计划中** = 尚未实现（不提供假成功入口）。

| 能力 | Web | 桌面端 | 说明与边界 |
| --- | --- | --- | --- |
| HTTP 调试 | 真实 | 真实 | Web 直连受 CORS 限制（可用开发代理或模拟执行）；桌面本地 Agent 走 Node 原生网络栈 |
| SSE | 真实 | 真实 | Web 受 CORS 限制；`text/event-stream` 自动按 WHATWG 事件流解析 |
| WebSocket | 真实 | 真实 | Web 用浏览器原生 WS，不能自定义握手头；桌面支持自定义头 / 代理 / 自签证书 |
| Socket.IO | 真实 | 真实 | `socket.io-client` 直连，`onAny` 收帧，空闲结束 |
| MCP | 真实 | 真实 | Web 端走浏览器 fetch 受目标服务 **CORS** 限制；桌面端经主进程 Node 原生通道（TLS / 代理 / Cookie / 取消）；stdio 传输尚未实现 |
| A2A | 真实 | 真实 | Web 端受 **CORS** 限制；桌面端经主进程 Node 原生通道（agent-card + message/send） |
| TCP | 桌面专属 | 真实 | 原生 socket，仅桌面本地 Agent |
| gRPC | 桌面专属 | 真实 | `@grpc/grpc-js` + proto-loader + `protobufjs`，一元与 server streaming，仅桌面 |
| Dubbo | 桌面专属 | 真实 | Dubbo 2.x Telnet 泛化调用（`ls`/`invoke`），不含注册中心 / Hessian 直连，仅桌面 |
| Webhook / 入站请求 | 桌面专属 | 真实 | 复用桌面 Mock Server 监听与命中记录 |
| 本地 Mock Server | 桌面专属 | 真实 | 仅桌面启动本地监听；Web 可用模拟执行但不占端口 |
| 模拟执行 | 真实 | 真实 | 明确标注模拟结果，不冒充真实响应 |
| 导入导出与代码生成 | 真实 | 真实 | SpecFerry JSON / OpenAPI 3.1 / Postman v2.1 / cURL / HAR / Markdown / 多语言代码 |
| 脚本与断言 / 测试运行器 | 真实 | 真实 | 无 eval 受限脚本解释器 + 结构化断言；集合顺序执行与 JSON/JUnit 报告 |
| 本地文件夹工作区 | 桌面专属 | 真实 | Web 数据存 localStorage / IndexedDB；桌面可打开目录、修改即写盘与外部变更监听 |
| 密钥保护 | 有限/演示 | 真实 | Web 为本机 localStorage 明文（仅导出/展示脱敏）；桌面 safeStorage 可用时落盘加密并保存 SecretRef，不可用时明确提示且不静默回退明文 |
| 在线登录与项目上下文 | 真实 | 真实 | 网页端须登录，桌面端未登录时使用本地集合 |
| 在线协作（快照/草稿/发布/文档） | 真实 | 真实 | 依赖后端服务与账号权限；在线模式不改本地集合，离线草稿按账号/项目/协作线隔离 |
| Git 双向同步 | 桌面专属 | 真实 | 需要桌面客户端、Git、已授权工作区与后端同步服务：绑定 → plan → 三方合并 → apply → 写入 → `git merge --ff-only` → ack，支持断点恢复与 BASE_EXPIRED；Web 端展示只读状态并提供交接摘要，不操作本机 Git |
| 团队与审计 | 真实 | 真实 | 需要后端成员/审计接口与 `member.manage` / `audit.read` 权限；服务端未提供接口时明确提示而非回退演示数据；离线本地演示数据均标注演示 |
| 桌面自动更新 | 计划中 | 计划中 | 未实现（`publish: null`，无 autoUpdater），不提供假「检查更新」入口；升级方式见下文「桌面发行」 |

其余已做实（离线可用）：接口集合 / 多级文件夹（拖拽移动）/ 收藏 / 历史本地持久化；CodeMirror 6 编辑器（JSON/JS/XML/HTML/Markdown 高亮）；请求体 8 种类型（none/json/text/xml/form-urlencoded/multipart/binary/GraphQL）；认证（继承集合/Bearer/Basic/API Key）；前置/后置脚本；三层变量：全局 / 集合 / 环境 / 运行变量（secret 掩码、动态变量 `{{$uuid}}` 等、`.env` 导入、来源链与未解析提示）；响应查看（响应体/头/Cookies/断言结果/原始、示例保存回放）；数据模型 Schema；迭代分支本地快照；桌面端代理 / CA / 客户端证书 / 超时设置。

## 执行引擎（src/exec/）

发送按钮按接口协议分发：HTTP（fetch + 超时/取消 + Resource Timing）、SSE（fetch 流按 WHATWG 事件流算法解析）、WS（原生/浏览器 WebSocket）、Socket.IO（socket.io-client 渲染层直连，`onAny` 收帧，15s 空闲完成）、MCP（Streamable HTTP JSON-RPC）、A2A（agent-card + message/send）。入站协议 Webhook 复用桌面端 Mock Server（任意方法命中监听路径即记录方法/头/体并 200 应答）。TCP（text/hex）、gRPC（@grpc/grpc-js + proto-loader，一元与 server streaming）、Dubbo 2.x（Telnet 2222 泛化调用 `invoke`/`ls`，不含注册中心 / Hessian 直连）经 IPC 到主进程原生栈执行，仅桌面端可用，网页端给出明确提示。执行位置显式选择、禁止静默切换：**浏览器直连** / **开发代理**（仅 Vite dev/preview，同源转发绕过 CORS）/ **模拟执行** / **本地 Agent**（桌面端 Node 原生网络栈，经 preload IPC 到主进程，失败阶段归一为 dns/connect/tls/timeout/abort/network/protocol）。失败按阶段标注并给出建议。

## 本地 MCP / A2A 示例服务

`demo/local-mcp-a2a-demo.mjs` 是零依赖（仅 Node 内置模块）的本地演示服务，用于直接验证 MCP / A2A 连接调试：

- 启动：`pnpm dev:demo`（一条命令同时起 Vite 开发服务器与演示服务），或 `pnpm demo:mcp-a2a`（仅演示服务，默认 `127.0.0.1:39321`，可用 `PORT=4000` 覆盖）。
- 种子接口「订单工具服务（MCP）」「售后助手（A2A）」默认指向该服务；若本地已有旧数据，可在「项目设置」重置演示数据，或手动把请求地址改为：
  - MCP：`http://127.0.0.1:39321/mcp`（SSE 响应端点：`http://127.0.0.1:39321/mcp-sse`）
  - A2A：`http://127.0.0.1:39321/.well-known/agent-card.json`（发送消息时会自动读取 Card 并按 `card.url` / `supportedInterfaces` 解析 RPC 端点，也可直接填 `http://127.0.0.1:39321/a2a`）
- 演示能力：
  - MCP 发现 5 个工具：`find_order`、`list_orders`、`get_logistics`、`create_ticket`、`broken_tool`（返回 `result.isError = true`，用于验证业务失败展示）
  - A2A 默认返回 Message 即时回复；消息含「任务」/ `task` 返回 Task（任务卡）；含「触发错误」返回 JSON-RPC 错误
- 服务启动后访问 `http://127.0.0.1:39321/` 可查看全部端点与用法。

## 本地多协议演示服务（TCP / Dubbo / gRPC / Socket.IO）

`demo/local-protocols-demo.mjs` 用于本地实测新建菜单的五个新协议（Webhook 为入站协议无需目标服务）：

- 启动：`pnpm demo:protocols`（端口可用 `BASE_PORT` / `TCP_PORT` / `DUBBO_PORT` / `GRPC_PORT` / `SIO_PORT` 覆盖）。
- 监听（BASE_PORT 默认 41001 起）：
  - **TCP** `127.0.0.1:41001`：行回显。调试台新建 TCP → `tcp://127.0.0.1:41001` → 消息发任意文本 → 收 `echo:` 回显。
  - **Dubbo** `127.0.0.1:41002`：Dubbo 2.x Telnet 仿真（`ls` / `invoke`）。新建 Dubbo → `dubbo://127.0.0.1:41002` → 服务列表页发 `ls`；消息编辑器填参数数组 `["SO-1"]` → `invoke com.demo.OrderService.getOrder`。
  - **gRPC** `127.0.0.1:41003`：`specferry.demo.Greeter`（`SayHello` 一元 / `StreamGreetings` server streaming）。新建 gRPC → 地址 `127.0.0.1:41003` → 「Proto 定义」粘贴 `demo/protocols-demo.proto` → 消息 `{"name":"契舟"}`。
  - **Socket.IO** `127.0.0.1:41004`：连接即收 `welcome`，3s 周期 `tick`；事件 `message` 发任意文本收 `reply` 回显。
- 新协议执行位置需桌面端（TCP / gRPC / Dubbo 走主进程原生栈）：`pnpm dev` + `pnpm desktop` 后在「本地 Agent」执行位置调试。
- Webhook 触发示例：桌面端「入站请求」页签启动监听后 `curl -X POST http://127.0.0.1:4010/<监听路径> -d '{"status":"paid"}'`。

## 桌面端（Electron）

- 主进程 `electron/main.cjs`：窗口状态记忆、单实例锁、`specferry://` 深链、原生菜单（发送到渲染进程 `app:menu`）、`net.request`（支持流式 SSE、重定向、代理、自定义 CA / 客户端证书 / PFX、会话级 Cookie Jar）、WS 原生客户端（自定义握手头 / 代理 / 证书）、TCP socket（`net:tcp*`，base64 帧经事件推送）、gRPC（`net:grpc*`，懒加载 @grpc/grpc-js）、`workspace` 文件读写与递归监听、`fs` 文件对话框、`secrets`（safeStorage）、`mock` 本地 HTTP Server（命中记录含请求头/体，供 Webhook 页签展示）。
- 渲染进程桥 `electron/preload.cjs` 暴露 `window.specferry`（类型见 `src/desktop/types.ts`），`src/desktop/index.ts` 中 `desktopApi()` 判定桌面形态；桌面端默认执行位置为 `agent`。
- 工作区文件结构：`<root>/specferry.workspace.json`、`<root>/collections/default.json`、`<root>/environments.json`；`src/stores/workspace.ts` 负责加载 / 防抖写回 / 外部变更重载 / 最近工作区。
- 桌面设置入口：`项目设置`（工作区打开/保存/最近列表、代理、TLS 校验、CA / mTLS / PFX、超时、Mock 端口、safeStorage 可用性）。

### 桌面发行（electron-builder，F21）

- 产物：`pnpm dist` 生成 NSIS 安装包 `release/SpecFerry-<version>-setup.exe`（`asar: true`；`files` 仅含 `dist/**`、`electron/**`、`package.json`，不含 source map；生产依赖由 electron-builder 自动打入 `app.asar/node_modules`，含 `protobufjs` / `@grpc/*` 运行时）。
- 安装器（`nsis`）：非一键安装（可选安装目录）、创建桌面 / 开始菜单快捷方式、卸载不删除用户数据（`deleteAppDataOnUninstall: false`）。
- **Windows 代码签名**：通过 electron-builder 标准环境变量提供证书，不在仓库保存任何证书/口令：
  - `CSC_LINK`（或 `WIN_CSC_LINK`）：PFX 文件路径或 base64 / URL
  - `CSC_KEY_PASSWORD`（或 `WIN_CSC_KEY_PASSWORD`）：证书口令
  - 本地无证书构建：设置 `CSC_IDENTITY_AUTO_DISCOVERY=false` 跳过签名（产物未签名，Windows SmartScreen 会提示未知发布者；仅用于内部测试）。
  - 签名在 `pnpm dist` / `electron-builder --win` 时由 electron-builder 自动调用；CI 中通过 Secrets 注入，不落盘明文。
- **安装 / 升级**：运行新版 `SpecFerry-<version>-setup.exe` 覆盖安装即可升级；TLS 应用数据保留在 `%APPDATA%\SpecFerry\`（窗口状态、平台配置、密钥引用、最近工作区），本地工作区文件由用户自己的目录管理。
- **回滚**：卸载当前版本后安装上一版本安装包（或直接运行旧版安装包覆盖安装）；卸载默认保留应用数据，回滚后本地集合 / 环境 / 草稿仍在。跨版本降级不保证新字段兼容，重要数据请先在「项目设置」导出备份。
- **崩溃日志**：当前版本未集成 Electron `crashReporter` / 自动日志上传；排障方式为从终端以 `SpecFerry.exe --enable-logging` 启动查看主进程与渲染进程 stderr，或打开 DevTools 查看控制台。应用数据目录 `%APPDATA%\SpecFerry\`（开发态为 `%APPDATA%\specferry-workbench\`）包含 `window-state.json`、`recent-workspaces.json`、`platform.json` 等配置文件；`secrets.json` 仅保存 safeStorage 加密后的密钥引用，不可用时不会静默回退明文写入。
- **自动更新策略**：未实现自动更新——`package.json` 的 `build.publish` 显式为 `null`，`electron/main.cjs` 不引用 `autoUpdater` / `electron-updater`，前端不提供「检查更新成功」假入口（`pnpm smoke:desktop` 会静态校验）。升级采用手动下载安装包覆盖安装；后续若接入更新服务需同时补充发布通道、签名校验、差分/回滚与灰度策略。
- `pnpm smoke:desktop`：不启动窗口的静态冒烟（`node --check` 校验主进程、preload、同步与工作区模块、检查关键文件与 `dist` 产物、校验 electron-builder 配置、检查 `protobufjs` / `@grpc/*` 可解析、检查未混入自动更新假入口）。

## 技术栈

Vue 3（最新稳定）· TypeScript strict · Vite · Vue Router · Pinia · Less · oxlint + ESLint + Prettier

锁文件 `pnpm-lock.yaml` 提交仓库，CI 冻结安装（ADR-003）。

## 命令

| 命令 | 用途 |
| --- | --- |
| `pnpm install` | 安装依赖（Node ≥ 20.19，即 Vite 8 下限） |
| `pnpm dev` | 本地开发（默认 5173；`/dev-api` 代理到 `http://localhost:8080`） |
| `pnpm dev:demo` | 同时启动本地开发服务器与本地 MCP/A2A 演示服务 |
| `pnpm demo:mcp-a2a` | 仅启动本地 MCP/A2A 演示服务（默认 `127.0.0.1:39321`） |
| `pnpm demo:protocols` | 启动本地 TCP / Dubbo / gRPC / Socket.IO 多协议演示服务（`127.0.0.1:41001-41004`） |
| `pnpm build` | 类型检查 + 产物构建（Vite 8，manualChunks 拆包） |
| `pnpm type-check` | 仅 vue-tsc 类型检查 |
| `pnpm lint` | 只读质量门禁：`oxlint .` + `eslint . --cache`（不修改文件） |
| `pnpm lint:fix` | 显式自动修复：`oxlint --fix` + `eslint --fix --cache` |
| `pnpm test` / `pnpm test:unit` / `pnpm test:run` | Vitest 单测（happy-dom，不触网；等同 `vitest run`） |
| `pnpm test:watch` | Vitest 监听模式 |
| `pnpm test:e2e` | Playwright 浏览器 E2E（需先 `pnpm build`；`pnpm test:e2e:install` 安装 Chromium） |
| `pnpm smoke:desktop` | 桌面发行静态冒烟（语法 / 产物 / builder 配置 / 依赖 / 假更新入口） |
| `pnpm format` | Prettier 格式化 `src/` |
| `pnpm preview` | 预览构建产物（默认 `127.0.0.1:4173` 供 E2E 使用） |
| `pnpm desktop` | 开发态启动 Electron（配合 `pnpm dev`，加载 `http://localhost:5173/?shell=desk`） |
| `pnpm desktop:prod` | 构建并启动 Electron 加载 `dist/` |
| `pnpm pack` / `pnpm dist` | electron-builder 打包目录 / Windows 安装包（NSIS） |

### 质量门禁与测试（F13）

- 单元测试：`vitest.config.ts`（`happy-dom`），覆盖变量解析 / 格式往返与脱敏 / 请求构造与重定向 / 平台错误归一 / 在线冲突纯函数 / 持久化迁移与回滚 / 懒加载恢复 / 能力矩阵，以及 `PlatformErrorBox`、`LazyLoadError`、`ConfirmDialog` 组件测试；不依赖真实网络或真实浏览器 API（`fetch`、`localStorage` 按需 mock）。
- E2E：`playwright.config.ts` 以 `vite preview` 启动生产构建，`tests/e2e/smoke.spec.ts` 覆盖网页在线项目、桌面本地角色权限跳转与本地草稿保留；`tests/e2e/online.spec.ts` 需要设置 `E2E_PLATFORM_URL` 才运行，未提供时明确标注 skipped，不静默跳过核心本地断言。
- Windows 打包验证使用 `pnpm pack:smoke`，在临时用户目录检查桥接、集合切换、关闭和重开。测试构建复用本机安装的 Electron，跳过签名与图标编辑。
- CI 按前端独立仓库配置，`.github/workflows/ci.yml` 顺序为 **type-check → lint → test:unit → build → e2e**（构建后运行 `smoke:desktop`），冻结锁文件安装；E2E 安装 Chromium 后执行 Web 冒烟，失败上传 Playwright 报告。
- ESLint 配置：`electron/**/*.cjs` 使用独立 CommonJS 规则（Node 全局、关闭 `@typescript-eslint/no-require-imports`），源码保持 TS 严格规则；`.oxlintrc.json` 忽略构建产物与 `.test-tools/`。

## 页面（路由）

`/api` 接口调试台 · `/catalog` 协议中心 · `/models` 数据模型 · `/test` 自动化测试 · `/docs` 文档管理 · `/sync` 版本与同步 · `/history` 请求历史 · `/formats` 导入导出 · `/envs` 环境变量 · `/team` 团队与权限 · `/settings` 项目设置

运行形态由 Electron 桥接判断，网址参数不能开启本地工作台。桌面端本地模式支持 **5 角色权限预览**（accessMatrix，sessionStorage 持久化，仅演示用），在线模式权限由服务端 capabilities 派生、不提供演示角色切换。

懒加载失败恢复（F17）：路由异步 chunk 加载失败（离线 / 发布新版本后旧资源失效等）时，`router.onError` 识别 `ChunkLoadError` / `Failed to fetch dynamically imported module` / `Importing a module script failed` 等错误并展示 `LazyLoadError.vue` 恢复页（重试当前页面 / 重新加载应用）；不自动刷新避免循环，重新加载前只清理会话级失效路由状态（`specferry:test-view:state` 等），**保留 localStorage 中的本地集合与草稿**。

## 目录结构

```text
src/
  exec/         执行引擎：http / sse / ws / sio / tcp / grpc / dubbo / webhook / mcp / a2a / simulator / proxy（开发代理）/ native（桌面本地 Agent）/ fetchbody
  vars/         resolve.ts（多层变量解析 / secret / 动态变量 / 来源链）
  scripts/      interpreter.ts（无 eval 的受限脚本 AST 解释器 + 断言）
  formats/      specferry / openapi / postman / har / curl / markdown / codegen / types
  desktop/      types.ts（preload 契约）/ index.ts（desktopApi）/ settings.ts（桌面网络与 Mock 设置）
  storage/      persist.ts（localStorage 落盘/防抖/备份）+ filecache.ts（网页端文件上传 base64 缓存）
  styles/       tokens.less / base.less / components.less / pages.less（原型 CSS 1:1 移植）
  icons/        IconSprite.vue + AppIcon.vue
  mocks/        首次运行种子数据（apis：接口工厂/类型；project：环境/全局变量/成员等）
  stores/       apis / project / session / ui / workspace（桌面工作区）/ platform（在线平台）
  router/       11 条路由 + 权限守卫 + 懒加载失败恢复（LazyLoadError）
  utils/        capabilities.ts（能力矩阵单一真源）/ onlineEdit / authCrypto / graphqlSchema 等
  components/
    layout/     AppShell / TopBar / RailNav / StatusBar / ProjectSide / ModelSide / ScenarioSide
    base/       AppLogo / AppAvatar
    feedback/   AppModal / AppPop / AppToast / RolePicker / Palette(Ctrl+K) / Keys / Demo
    domain/     CodeEditor（CodeMirror 6）/ EditorField / ParamTable / UrlBar / SendButton /
                JsonViewer / EventTimeline / TimingChart / CollectionSettings / …
    data/       ApiTree（分组 + 多级文件夹 + 拖拽）/ STable
  views/        按页面域分目录（apis/ test/ docs/ sync/ team/ history/ envs/ models/ formats/ settings/）
  composables/  useShortcuts / useShell / useActions
vitest.config.ts / playwright.config.ts   单测（happy-dom）与 E2E（vite preview）配置
scripts/
  smoke-desktop.mjs  桌面发行静态冒烟（pnpm smoke:desktop）
tests/e2e/      Playwright 冒烟（smoke.spec.ts / online.spec.ts）
electron/
  main.cjs      主进程：窗口/菜单/深链/原生网络/WS/TCP/gRPC/工作区/文件/密钥/Mock Server
  preload.cjs   contextBridge 暴露 window.specferry
demo/
  local-mcp-a2a-demo.mjs  本地 MCP / A2A 演示服务（零依赖，pnpm demo:mcp-a2a）
  local-protocols-demo.mjs  本地 TCP / Dubbo / gRPC / Socket.IO 演示服务（pnpm demo:protocols）
  protocols-demo.proto  多协议演示服务的 gRPC Proto 定义
```

## 约定与注意

- **样式**：全局样式已从原型完整移植，组件**只用原型类名**；需要 Less 变量时 `@import (reference) '@/styles/tokens.less';`。主题为 `body.dark` class 切换（`stores/ui.ts`），组件不感知主题。
- **代理前缀**：开发态 API 前缀是 **`/dev-api`**（`.env.development`），**不要改回 `/api`** —— `/api` 是前端 SPA 路由（接口页），若代理占用同名前缀，直接加载/刷新该页会被 Vite 转发给后端导致 502 白屏。生产态（内嵌 server.jar 同源部署）用 `/api`。
- **弹层**：一律走 `useUi().openModal({ title, component, props })` / `toast()`，不直接操作 DOM。
- **权限**：按钮显隐用 `useSession().permitted(action)`（action 同原型 `data-act` 串）；路由守卫按 `canOpen` 兜底。
- 本地演示中的发布、成员和同步示例不会写入团队服务。连接后，成员站发布与回滚、添加已有账号、提交契约均调用真实服务。模拟执行不发送网络请求，Mock Server 仅桌面端可监听。
- 本机保存与团队交付相互独立。桌面工作区关闭前先写入文件，失败时保留当前编辑。调试台可将单个 HTTP 接口的方法、路径和有权限的摘要加入草稿，显式提交后团队才能读取。
- 在线导入须先请求 `POST …/import/openapi/preview`，核对新增、更新和保留清单，随后以相同文档提交 `expectedRev` 与 `planToken` 查询参数及幂等键。旧客户端需升级。冲突后重新预览。迁移期间服务端可显式开启 `specferry.import.allow-legacy-unreviewed=true`，此时旧客户端可以省略两个参数直接导入，仍受固定版本并发检查。默认关闭。
- 网页端可复制 Git 交接摘要，桌面端粘贴后核对服务地址、项目、协作线与版本。服务地址含反向代理路径，代理别名不同需人工核实。核对不会应用变更。
- **本地持久化**：接口集合 / 历史（`specferry.workbench.v1`）、环境 / 全局变量 / 文档说明（`specferry.project.v2`）、迭代分支快照（`branches.v1`，入口在接口树头分支图标）、桌面网络设置（`specferry.desktop.net.v1`）存 localStorage，改动防抖落盘；mocks 仅作首次种子；自动迁移旧版三元组环境。「项目设置」可导出 / 导入 / 重置；响应正文只在内存（docs/02：历史仅存元数据）。桌面端另写入本地工作区文件。

## 延后项

- 原型的 CJK 文本断行测量库（proto 第二脚本，`.measured` 防跳动）未移植，文档页文本为普通折行。
- 网页端受浏览器限制无法提供本地文件夹工作区与 Mock Server；需使用桌面客户端。
- Swagger 2.0 / YApi / Bruno `.bru` / Apifox 导入尚未实现（格式矩阵中如实标注）。
- 浏览器直连受 CORS 限制（docs/02 §1）：跨域 / 自签证书 / 内网目标请在桌面端选择「本地 Agent」。Web 端 MCP / A2A 同样受目标服务 CORS 限制；桌面端为原生命令通道。
- 在线登录 / 协作、团队与审计依赖后端团队服务；Git 双向同步需桌面客户端与 Git（Web 端只读）；桌面自动更新仍为计划中（见能力矩阵），不提供模拟成功入口。
- 安装包未配置自动更新通道；当前无 crashReporter 日志落盘与自动上传，排障见「桌面发行」。
