/**
 * 调试执行引擎公共类型（docs/02 §1 执行端与网络位置 / §2.2 HTTP·WebSocket·SSE）。
 * 纯前端引擎：不引入任何依赖，浏览器原生 API 为主。
 * 铁律（docs/02 §1）：执行端显式选择，禁止静默切换网络路径；失败必须标注阶段，
 * 浏览器观测不到的分段诚实标记为 null（UI 显示"浏览器不可测"）。
 */

/**
 * 执行端：
 * - browser：浏览器直连（fetch/WS，受 CORS 与混合内容限制）
 * - proxy：开发代理（经 Vite dev server 同源转发，仅开发态可用，绕过浏览器 CORS；不支持 WS）
 * - sim：模拟执行
 * - agent：本地 Agent（桌面壳原生网络栈：Node http/https/ws，支持代理、证书、Cookie、任意请求头）
 */
export type ExecMode = 'browser' | 'proxy' | 'sim' | 'agent'

/** 协议种类：由接口的 method/协议归一而来（HTTP/SSE/WS/MCP/A2A/SIO/WEBHOOK/TCP/GRPC/DUBBO） */
export type ExecKind = 'http' | 'sse' | 'ws' | 'mcp' | 'a2a' | 'sio' | 'webhook' | 'tcp' | 'grpc' | 'dubbo'

/**
 * 失败阶段。浏览器侧的取值约束：
 * - dns/tls/connect 无法从 fetch TypeError 中区分，统一归入 cors 或 network 并在文案说明"浏览器不可测"；
 * - protocol 用于拿到响应但不符合协议（JSON-RPC 错误、非事件流等）。
 */
export type ExecPhase =
  'dns' | 'connect' | 'tls' | 'cors' | 'timeout' | 'network' | 'abort' | 'protocol'

/** 阶段中文标签（失败卡直接使用） */
export const PHASE_LABEL: Record<ExecPhase, string> = {
  dns: 'DNS 解析失败',
  connect: '连接失败',
  tls: 'TLS 握手失败',
  cors: '跨域被拦截（CORS）',
  timeout: '请求超时',
  network: '网络错误',
  abort: '已取消',
  protocol: '协议错误',
}

/**
 * 分阶段处置建议（D06）：失败卡按 errorPhase 给出针对性下一步，
 * 不再统一显示 CORS 泛化文案。浏览器 fetch 无法区分 dns/connect/tls，
 * 这三阶段共用「浏览器不可测」口径并指向本地 Agent。
 */
export const PHASE_ADVICE: Record<ExecPhase, string> = {
  dns: '检查域名拼写与网络 DNS（浏览器侧无法区分 DNS / 连接 / TLS，三者统一报网络错误时建议用桌面客户端「本地 Agent」实测定位）。',
  connect: '目标主机可能未启动或端口不通：确认服务已运行、端口与协议（http/https）正确；浏览器无法进一步定位，建议桌面客户端「本地 Agent」。',
  tls: '证书无效、自签名或协议不匹配：浏览器无法跳过证书校验，桌面客户端「本地 Agent」可配置信任代理 / 证书后重试。',
  cors: '服务端未返回允许的跨域响应头：请目标服务加上 CORS 允许，或用桌面客户端「本地 Agent」绕过；开发期可切「开发代理」同源转发。',
  timeout: '响应超过超时上限：检查目标是否慢查询 / 挂起，或在请求设置里调大超时时间；流式接口确认服务端有持续输出。',
  network: '浏览器侧网络错误（含 DNS / 连接 / TLS，浏览器不可细分）：确认本机网络与目标可达性，建议桌面客户端「本地 Agent」实测定位。',
  abort: '请求已被取消（手动停止 / 页面切换 / 超时中止），无需处理，重新发送即可。',
  protocol: '已收到响应但不符合协议约定（如 JSON-RPC 错误、非事件流 Content-Type）：核对接口协议版本与端点路径是否匹配。',
}

/** 实际执行器（历史/报告记录用）：浏览器直连 / 开发代理 / 本地 Agent / 桌面原生协议 / 模拟 */
export type ExecutorKind = 'browser' | 'proxy' | 'agent' | 'native' | 'sim'

/** 单跳重定向记录（D09 / F07）：时间线展示目标、方法、状态与已移除的敏感头名 */
export interface ExecRedirectHop {
  url: string
  method: string
  status: number
  location?: string
  removedHeaders?: string[]
}

/** 执行请求：变量已解析、启用行已过滤、凭据已就绪 */
export interface ExecRequest {
  /** HTTP 方法或协议语义方法（SSE 实际取 GET/POST，WS 为握手 GET，MCP/A2A 固定 POST） */
  method: string
  url: string
  headers: [string, string][]
  /** 请求体 / WS 首条消息文本 / MCP tools/call 参数 JSON / A2A 消息文本 */
  body?: string
  /** 请求体构造阶段的客户端校验错误（GraphQL 变量非法 / 缺文件等，阻止发送） */
  bodyError?: string
  /** Bearer 凭据：不含未解析 {{var}} 时注入 Authorization */
  token?: string
  /** 超时毫秒（docs/02 §2.2：默认连接 10s、普通请求 60s；流式走空闲语义，此处统一超时） */
  timeoutMs?: number
  /** MCP/A2A 子操作：MCP 'list'=tools/list 'call'=tools/call；A2A 'card'=拉取 Agent Card 'send'=message/send */
  op?: 'list' | 'call' | 'card' | 'send'
  /** MCP initialize protocolVersion / A2A-Version（缺省用引擎内置默认） */
  version?: string
  /** 经开发代理转发（仅执行引擎内部标注，用于区分网络错误文案） */
  proxied?: boolean
  /** 本地 Agent 原生执行时可选：请求体类型与结构化表单（multipart / 文件上传） */
  bodyType?: string
  bodyFields?: ExecFormField[]
  /** 二进制文件上传（base64 或桌面本机路径） */
  binaryFilePath?: string
  binaryFileName?: string
  binaryMime?: string
  binaryBase64?: string
  /** 是否跟随 3xx 重定向（默认 true） */
  followRedirects?: boolean
  /* —— 特殊协议字段（协议配置经 buildRequestAt 归一并做变量解析后传入） —— */
  /** Socket.IO：服务端 path（默认 /socket.io）；TCP：无 */
  socketPath?: string
  /** Socket.IO：底层 transports（websocket / polling） */
  transports?: string
  /** Socket.IO：首条消息 emit 的事件名 */
  event?: string
  /** TCP：消息编码 text / hex（收发一致） */
  encoding?: string
  /** gRPC：.proto 定义内容（粘贴或本机文件） */
  proto?: string
  /** gRPC / Dubbo：全限定服务名 */
  service?: string
  /** gRPC / Dubbo：方法名 */
  rpc?: string
  /** gRPC：附加 metadata（JSON 键值对） */
  metadata?: string
  /** Dubbo 泛化：参数类型列表（逗号分隔） */
  paramTypes?: string
  /** Dubbo：协议版本（2.x telnet / 2.7 qos） */
  dubboVersion?: string
}

/** multipart / 表单字段（本地 Agent 原生请求使用；浏览器侧由 FormData 承载） */
export interface ExecFormField {
  name: string
  value?: string
  kind: 'text' | 'file'
  filePath?: string
  fileName?: string
  mime?: string
  fileBase64?: string
  /** 文件缓存缺失（刷新后需重新选择） */
  missing?: boolean
}

/** 流式帧：SSE 事件 / WS 消息 / 阶段标记的统一时间线单元 */
export interface ExecEvent {
  /** 到达时间戳（performance 相对时刻与 Date.now() 皆可，UI 只用于展示顺序与间隔） */
  t: number
  kind: 'status' | 'headers' | 'data' | 'message' | 'close' | 'error'
  /**
   * 语义随 kind：
   * status → statusText；headers → 'response'；message → SSE 事件名 / WS 方向 'send'|'recv'；close → 关闭原因
   */
  name?: string
  /** status → 状态码；headers → [k,v][]；message/data → 文本；error → 错误说明 */
  data?: unknown
  /** 原始报文片段（协议诊断用，可缺省） */
  raw?: string
  /** SSE 的 lastEventId（WHATWG 事件流算法 id 字段） */
  id?: string
  /** SSE 的 retry 字段（仅接受 ASCII 数字） */
  retryMs?: number
  /** 该帧来自 SSE 事件流（含 SSE 协议与 HTTP 返回 text/event-stream 的自动识别） */
  sse?: boolean
}

/** 耗时分段：null = 浏览器不可测（跨源且无 Timing-Allow-Origin，或模拟执行无真实网络） */
export interface ExecTiming {
  /** 总耗时 ms（始终可测） */
  total: number
  dns: number | null
  tcp: number | null
  tls: number | null
  wait: number | null
  download: number | null
}

/** 执行错误：phase 标注阶段，message 面向用户（含下一步建议） */
export interface ExecError {
  phase: ExecPhase
  message: string
}

/** WS 会话句柄：连接建立后继续收发（发送编辑区消息 / 主动断开） */
export interface WsSession {
  send(text: string): void
  close(): void
}

/** 执行结果：拿到响应（含 4xx/5xx）即 ok；网络层失败 ok:false 且 error 标注阶段 */
export interface ExecResult {
  ok: boolean
  /** 网络层失败时缺省（HTTP 语义状态码；WS 建连成功为 101） */
  status?: number
  statusText?: string
  headers: [string, string][]
  /** 响应正文文本（超限截断；流式协议为空，帧在 events） */
  body?: string
  /** 二进制响应原始字节 base64（图片 / 文件预览用；文本响应可缺省） */
  bodyBase64?: string
  bodySize?: number
  /** 正文超过预览上限被截断 */
  bodyTruncated?: boolean
  timing: ExecTiming
  /** 全部帧（含连接建立/关闭标记）；同时经 hooks.onFrame 实时回调 */
  events: ExecEvent[]
  error?: ExecError
  /** 协议自动识别：响应被判定为 SSE 事件流并按帧流式解析（HTTP 协议收到 text/event-stream 时） */
  stream?: 'sse'
  /** 仅 WS：会话句柄，供后续发送/断开；连接关闭后失效 */
  session?: WsSession
  /** 最终响应地址（跟随重定向后） */
  finalUrl?: string
  /** 重定向中间跳转（不跟随时可读取的 3xx 或原生通道逐跳记录） */
  redirects?: ExecRedirectHop[]
}

/** 独立完整下载通道结果（F14：不进入响应快照/历史） */
export interface ExecDownloadResult {
  ok: boolean
  path?: string
  name?: string
  size?: number
  sha256?: string
  cancelled?: boolean
  error?: string
}

/** MCP/A2A 传输抽象请求：浏览器 fetch 与桌面原生通道共用同一 JSON-RPC 协议层 */
export interface ExecTransportRequest {
  url: string
  method: string
  headers: [string, string][]
  body?: string
  timeoutMs?: number
  followRedirects?: boolean
  signal?: AbortSignal
  /** 响应为 text/event-stream 时按帧挑选本次请求的 JSON-RPC 响应文本（找不到返回 null 继续读） */
  pickSseFrame?: (data: string) => string | null
}

export interface ExecTransportResponse {
  status: number
  statusText: string
  headers: [string, string][]
  text: string
  truncated?: boolean
  finalUrl?: string
}

export type ExecHttpTransport = (req: ExecTransportRequest) => Promise<ExecTransportResponse>

/** 传输层错误（区分阶段，浏览器 CORS 与原生网络错误文案不同） */
export class ExecTransportError extends Error {
  readonly phase: ExecPhase
  constructor(phase: ExecPhase, message: string) {
    super(message)
    this.name = 'ExecTransportError'
    this.phase = phase
  }
}

/** 执行钩子：帧回调（实时推进 UI）+ 取消信号 */
export interface ExecHooks {
  onFrame?: (e: ExecEvent) => void
  signal?: AbortSignal
}

/** 执行钩子别名（保持对外契约命名灵活） */
export type ExecHookOptions = ExecHooks

/** 执行入口（index.ts）：按执行端 + 协议分发 */
export type ExecuteFn = (
  mode: ExecMode,
  kind: ExecKind,
  req: ExecRequest,
  hooks?: ExecHooks,
) => Promise<ExecResult>
