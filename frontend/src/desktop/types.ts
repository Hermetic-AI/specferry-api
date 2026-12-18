/**
 * 桌面壳（Electron preload）暴露给渲染进程的桥接 API 类型定义。
 * 网页端 window.specferry 不存在；桌面端由 electron/preload.cjs 注入。
 */

export interface DesktopNetEvent {
  id: string
  type:
    | 'chunk'
    | 'headers'
    | 'status'
    | 'ws-open'
    | 'ws-message'
    | 'ws-close'
    | 'ws-error'
    | 'tcp-open'
    | 'tcp-data'
    | 'tcp-close'
    | 'tcp-error'
    | 'close'
  status?: number
  statusText?: string
  headers?: [string, string][]
  /** SSE 文本增量 / WS 文本消息 */
  text?: string
  /** TCP 数据（base64 编码的原始字节） */
  data?: string
  /** SSE 事件名 / WS 方向 */
  name?: string
  code?: number
  reason?: string
  message?: string
}

export interface DesktopTiming {
  total: number
  dns: number | null
  tcp: number | null
  tls: number | null
  wait: number | null
  download: number | null
}

export interface DesktopRedirectHop {
  url: string
  method: string
  status: number
  /** 被移除的敏感请求头名称（仅名称，不含值） */
  removedHeaders?: string[]
}

export interface DesktopNetResult {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  bodyText: string
  bodyBase64?: string
  bodySize: number
  truncated?: boolean
  timing: DesktopTiming
  error?: { phase: string; message: string }
  setCookies?: string[]
  /** 重定向逐跳记录（D09） */
  redirects?: DesktopRedirectHop[]
}

export interface DesktopDownloadResult {
  ok: boolean
  path?: string
  size?: number
  sha256?: string
  cancelled?: boolean
  error?: string
}

export interface DesktopFormField {
  name: string
  value?: string
  kind: 'text' | 'file'
  filePath?: string
  fileName?: string
  mime?: string
  fileBase64?: string
}

export interface DesktopNetRequest {
  id: string
  method: string
  url: string
  headers: [string, string][]
  body?: string
  bodyBase64?: string
  bodyType?: string
  formFields?: DesktopFormField[]
  binaryFilePath?: string
  binaryFileName?: string
  binaryMime?: string
  binaryBase64?: string
  timeoutMs?: number
  followRedirects?: boolean
  /** https → http 降级重定向默认阻止，需显式确认 */
  allowDowngradeRedirect?: boolean
  stream?: boolean
  rejectUnauthorized?: boolean
  proxyUrl?: string
  caCert?: string
  clientCert?: string
  clientKey?: string
  pfx?: string
  pfxPassword?: string
  /** net.download 可选：仅允许此前经用户对话框选择的路径 */
  savePath?: string
}

export interface DesktopWsConnectRequest {
  id: string
  url: string
  headers: [string, string][]
  timeoutMs?: number
  rejectUnauthorized?: boolean
  proxyUrl?: string
  caCert?: string
  clientCert?: string
  clientKey?: string
  pfx?: string
  pfxPassword?: string
}

export interface DesktopWsConnectResult {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  error?: { phase: string; message: string }
}

/** 原始 TCP 连接（桌面端 net.Socket） */
export interface DesktopTcpConnectRequest {
  id: string
  host: string
  port: number
  timeoutMs?: number
}

export interface DesktopTcpConnectResult {
  ok: boolean
  error?: { phase: string; message: string }
}

/** gRPC（主进程 @grpc/grpc-js；proto 文本解析，无需服务端 reflection） */
export interface DesktopGrpcMethod {
  name: string
  requestStream: boolean
  responseStream: boolean
  requestType: string
  responseType: string
}

export interface DesktopGrpcService {
  /** 全限定服务名（package.Service） */
  service: string
  methods: DesktopGrpcMethod[]
}

export interface DesktopGrpcServicesResult {
  ok: boolean
  services?: DesktopGrpcService[]
  error?: string
}

export interface DesktopGrpcTlsOptions {
  rejectUnauthorized?: boolean
  caCert?: string
  clientCert?: string
  clientKey?: string
}

export interface DesktopGrpcInvokeRequest {
  /** 可选调用 ID（用于 net.grpcCancel 取消） */
  id?: string
  proto: string
  address: string
  /** 全限定服务名 */
  service: string
  /** 方法名 */
  method: string
  /** 请求消息 JSON 文本 */
  message: string
  /** 附加 metadata（JSON 对象文本） */
  metadata?: string
  timeoutMs?: number
  /** 启用 TLS（默认 insecure 保持兼容） */
  useTls?: boolean
  /** 或显式 creds 字段：'tls' / 'ssl' */
  creds?: 'tls' | 'ssl' | 'insecure' | string
  /** TLS 证书与校验选项 */
  tls?: DesktopGrpcTlsOptions
  rejectUnauthorized?: boolean
  caCert?: string
  clientCert?: string
  clientKey?: string
}

export interface DesktopGrpcInvokeResult {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  /** 一元响应 JSON / 流式响应按帧拼接的 JSON 行 */
  bodyText?: string
  bodySize: number
  /** 流式帧（server streaming / bidi） */
  events?: { t: number; kind: string; name?: string; data?: unknown }[]
  error?: { phase: string; message: string }
}

export interface DesktopCookie {
  name: string
  value: string
  domain: string
  path: string
  expires?: number
  httpOnly?: boolean
  secure?: boolean
}

export interface DesktopWorkspaceFile {
  /** 相对工作区根目录的 POSIX 路径 */
  path: string
  content: string
}

export interface DesktopWorkspaceManifest {
  schema: string
  version: number
  name: string
  activeCollectionId?: string
  collections?: { id: string; name: string; description?: string }[]
  updatedAt?: string
}

export type DesktopWorkspaceLoadStatus =
  | 'valid'
  | 'empty'
  | 'corrupt'
  | 'unsupported'
  | 'too-large'
  | 'unreadable'

export interface DesktopWorkspaceLoad {
  root: string
  manifest: DesktopWorkspaceManifest | null
  files: DesktopWorkspaceFile[]
  status: DesktopWorkspaceLoadStatus
  errors?: string[]
  /** 每个受管文件的 sha256 摘要（相对路径 → hex） */
  digests?: Record<string, string>
}

export interface DesktopSyncPayload {
  manifest: DesktopWorkspaceManifest
  files: DesktopWorkspaceFile[]
  remove?: string[]
}

export interface DesktopSyncResult {
  ok: boolean
  written: number
  removed: number
  unchanged: number
  failed?: string[]
  error?: string
  backup?: string
}

export interface DesktopMockRoute {
  id: string
  method: string
  /** 路径（支持 :param 与 * 通配） */
  path: string
  status: number
  headers?: [string, string][]
  body: string
  delayMs?: number
  name?: string
  /** Webhook 路由标志（与 HTTP 路由同端口合并注册） */
  webhook?: boolean
  webhookPath?: string
}

export interface DesktopMockConfig {
  port: number
  routes: DesktopMockRoute[]
  /** 可选：Webhook 路由（与 routes 合并到同一端口） */
  webhooks?: DesktopMockRoute[]
}

export interface DesktopMockStatus {
  running: boolean
  port: number
  url: string
  routes: number
  /** 重复/重叠路由冲突说明（按命中顺序先命中前者） */
  conflicts?: string[]
}

export interface DesktopMockHit {
  time: string
  method: string
  path: string
  status: number
  routeId?: string
  durationMs: number
  /** Webhook：入站请求头与请求体（body 截断 32KB） */
  reqHeaders?: [string, string][]
  reqBody?: string
}

export interface DesktopAppInfo {
  version: string
  platform: string
  userData: string
  isPackaged: boolean
  safeStorageAvailable?: boolean
}

/* ---------------- 平台连接（D06：安装包限定同源会话通道） ---------------- */

export interface DesktopPlatformInfo {
  configured: boolean
  baseUrl: string
}

export interface DesktopPlatformConfigureResult {
  ok: boolean
  baseUrl?: string
  error?: string
}

export interface DesktopPlatformRequest {
  requestId: string
  method: string
  path: string
  headers?: [string, string][]
  bodyText?: string
  bodyBase64?: string
  contentType?: string
  responseType?: 'text' | 'base64'
  timeoutMs?: number
}

export interface DesktopPlatformError {
  phase: string
  message: string
  timeout?: boolean
  aborted?: boolean
  network?: boolean
}

export interface DesktopPlatformResponse {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  bodyText?: string
  bodyBase64?: string
  error?: DesktopPlatformError
}

export interface DesktopPlatformTestSteps {
  meta: boolean
  me: boolean
  csrfCookie: boolean
}

export interface DesktopPlatformTestResult {
  ok: boolean
  steps: DesktopPlatformTestSteps
  meta: boolean
  me: boolean
  csrfCookie: boolean
  error?: string
}

export interface DesktopApi {
  isDesktop: true
  version: string
  app: {
    info(): Promise<DesktopAppInfo>
    openExternal(url: string): Promise<void>
    showItemInFolder(path: string): Promise<void>
    onMenu(cb: (action: string) => void): () => void
    onDeepLink(cb: (url: string) => void): () => void
  }
  net: {
    request(payload: DesktopNetRequest): Promise<DesktopNetResult>
    cancel(id: string): Promise<void>
    download(payload: DesktopNetRequest, defaultName: string): Promise<DesktopDownloadResult>
    cookies(): Promise<DesktopCookie[]>
    clearCookies(): Promise<void>
    wsConnect(payload: DesktopWsConnectRequest): Promise<DesktopWsConnectResult>
    wsSend(id: string, text: string): Promise<void>
    wsClose(id: string): Promise<void>
    tcpConnect(payload: DesktopTcpConnectRequest): Promise<DesktopTcpConnectResult>
    tcpSend(id: string, dataBase64: string): Promise<void>
    tcpClose(id: string): Promise<void>
    grpcServices(proto: string): Promise<DesktopGrpcServicesResult>
    grpcInvoke(payload: DesktopGrpcInvokeRequest): Promise<DesktopGrpcInvokeResult>
    grpcCancel(id: string): Promise<void>
    onEvent(cb: (e: DesktopNetEvent) => void): () => void
  }
  platform: {
    info(): Promise<DesktopPlatformInfo>
    configure(baseUrl: string): Promise<DesktopPlatformConfigureResult>
    request(payload: DesktopPlatformRequest): Promise<DesktopPlatformResponse>
    cancel(requestId: string): Promise<void>
    test(): Promise<DesktopPlatformTestResult>
  }
  workspace: {
    openDirectory(): Promise<string | null>
    authorize(root: string): Promise<{ ok: boolean; normalized?: string; error?: string }>
    chooseSavePath(defaultName?: string): Promise<string | null>
    load(root: string): Promise<DesktopWorkspaceLoad>
    sync(root: string, payload: DesktopSyncPayload): Promise<DesktopSyncResult>
    watch(root: string): Promise<void>
    unwatch(): Promise<void>
    recent(): Promise<string[]>
    addRecent(root: string): Promise<string[]>
    reveal(path: string): Promise<void>
    onCloseRequest?(cb: (
      action: 'flush' | 'copy' | 'cancel',
      start: (info: {workspace: string; seq: number}) => void,
    ) => Promise<{ok: boolean; workspace: string; seq: number; persisted: number}>): () => void
    onChanged(cb: (paths: string[]) => void): () => void
  }
  fs: {
    openFile(): Promise<{ path: string; name: string; size: number } | null>
    saveAs(defaultName: string, content: string): Promise<string | null>
  }
  secrets: {
    get(key: string): Promise<string | null>
    set(key: string, value: string): Promise<boolean>
    remove(key: string): Promise<void>
    available(): Promise<boolean>
    mode(): Promise<{ available: boolean; backend: 'safeStorage' | 'none' }>
  }
  mock: {
    start(config: DesktopMockConfig): Promise<DesktopMockStatus>
    stop(): Promise<DesktopMockStatus>
    status(): Promise<DesktopMockStatus>
    onRequest(cb: (hit: DesktopMockHit) => void): () => void
  }
  sync: {
    gitVersion(): Promise<{ ok: boolean; version?: string; error?: string }>
    git(
      args: string[],
      opts?: { cwd?: string; timeoutMs?: number },
    ): Promise<{ ok: boolean; code: number; stdout: string; stderr: string; error?: string }>
  }
}

declare global {
  interface Window {
    specferry?: DesktopApi
  }
}
