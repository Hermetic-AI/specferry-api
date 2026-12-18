/**
 * 工作台 → 服务端（apps:server）平台 HTTP 客户端。
 *
 * - 基础路径来自 VITE_API_BASE_URL（开发态 /dev-api 经 Vite 改写为 /api，生产同源 /api），
 *   桌面端可动态读取主进程配置的团队服务地址（getApiBase / syncDesktopPlatformConfig）。
 * - Web：同源请求携带浏览器会话 Cookie；非安全方法（除登录/引导免 CSRF 外）从 `XSRF-TOKEN`
 *   Cookie 读取令牌写入 `X-XSRF-TOKEN`。
 * - 桌面端：当已配置团队服务或运行在打包/文件壳中时，平台请求经主进程 `platform.request`
 *   转发（会话与 CSRF 由主进程处理，渲染进程不再读 Cookie）；支持 binary/raw body 与
 *   text/base64/arrayBuffer 响应。
 * - 统一解析服务端 ApiError（code/message/traceId/timestamp/errors[]），非 JSON 的代理错误
 *   保留状态码与路径，便于区分网关故障与业务拒绝。
 * - 401/403 通过可注册处理器集中通知（登录/引导/me 等匿名端点与 capabilities 自身除外），
 *   避免多处重复判断与循环刷新。
 * - 调试请求（第三方被测目标）不走这里，仍走 @/exec 与桌面执行器。
 */
import { desktopApi } from '@/desktop'

const ENV_BASE_URL = (import.meta.env.VITE_API_BASE_URL || '/api').replace(/\/+$/, '')
const BASE_URL = ENV_BASE_URL

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'

export interface ApiFieldError {
  field: string
  code: string
  message: string
}

export interface ApiErrorPayload {
  code: string
  message: string
  traceId?: string
  timestamp?: string
  errors?: ApiFieldError[]
}

/** 平台 API 统一错误：业务错误、代理错误、网络/超时/取消都在此收敛。 */
export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly traceId: string
  readonly timestamp: string
  readonly errors: ApiFieldError[]
  readonly method: string
  readonly path: string
  readonly rawBody?: string
  readonly network: boolean
  readonly aborted: boolean
  readonly timeout: boolean

  constructor(init: {
    status: number
    code: string
    message: string
    method: string
    path: string
    traceId?: string
    timestamp?: string
    errors?: ApiFieldError[]
    rawBody?: string
    network?: boolean
    aborted?: boolean
    timeout?: boolean
  }) {
    super(init.message)
    this.name = 'ApiError'
    this.status = init.status
    this.code = init.code
    this.traceId = init.traceId ?? ''
    this.timestamp = init.timestamp ?? ''
    this.errors = init.errors ?? []
    this.method = init.method
    this.path = init.path
    this.rawBody = init.rawBody
    this.network = !!init.network
    this.aborted = !!init.aborted
    this.timeout = !!init.timeout
  }

  /** 供界面展示的简短文本（含追踪号，便于复制排查）。 */
  get detail(): string {
    const parts = [`${this.code}`, this.message]
    if (this.traceId) parts.push(`traceId=${this.traceId}`)
    return parts.join(' · ')
  }
}

export function isApiError(err: unknown): err is ApiError {
  return err instanceof ApiError
}

/* ---------------- 桌面端平台连接通道（D06） ---------------- */

export interface DesktopPlatformInfo {
  configured: boolean
  baseUrl: string
}

export interface DesktopPlatformRequestPayload {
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

export interface DesktopPlatformResponse {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  bodyText?: string
  bodyBase64?: string
  error?: { phase: string; message: string; timeout?: boolean; aborted?: boolean; network?: boolean }
}

export interface DesktopPlatformTestResult {
  ok: boolean
  steps: { meta: boolean; me: boolean; csrfCookie: boolean }
  error?: string
}

export interface DesktopPlatformBridge {
  info(): Promise<DesktopPlatformInfo>
  configure(baseUrl: string): Promise<{ ok: boolean; baseUrl?: string; error?: string }>
  request(payload: DesktopPlatformRequestPayload): Promise<DesktopPlatformResponse>
  cancel(requestId: string): Promise<void>
  test(): Promise<DesktopPlatformTestResult>
}

/** 读取桌面壳注入的平台连接通道；网页端或旧壳返回 null。 */
export function desktopPlatformBridge(): DesktopPlatformBridge | null {
  if (typeof window === 'undefined') return null
  const api = desktopApi() as unknown as { platform?: DesktopPlatformBridge } | null
  return api?.platform ?? null
}

let desktopConfig: { known: boolean; configured: boolean; baseUrl: string } = {
  known: false,
  configured: false,
  baseUrl: '',
}

function normalizeBase(base: string): string {
  return base.trim().replace(/\/+$/, '')
}

/** 动态读取当前平台服务基址：桌面端已配置远程服务时使用主进程配置值，否则用环境变量默认值。 */
export function getApiBase(): string {
  if (desktopConfig.configured && desktopConfig.baseUrl) return normalizeBase(desktopConfig.baseUrl)
  return ENV_BASE_URL
}

/** 主进程配置变化后同步渲染进程缓存的平台基址。 */
export function setDesktopPlatformBase(baseUrl: string, configured = true): void {
  const clean = typeof baseUrl === 'string' ? normalizeBase(baseUrl) : ''
  desktopConfig = { known: true, configured: configured && !!clean, baseUrl: configured ? clean : '' }
}

/** 从桌面主进程读取平台连接配置并更新本模块缓存；网页端/无通道返回 null。 */
export async function syncDesktopPlatformConfig(): Promise<DesktopPlatformInfo | null> {
  const bridge = desktopPlatformBridge()
  if (!bridge) {
    desktopConfig = { known: true, configured: false, baseUrl: '' }
    return null
  }
  try {
    const info = await bridge.info()
    const baseUrl = typeof info?.baseUrl === 'string' ? info.baseUrl.trim() : ''
    desktopConfig = { known: true, configured: !!info?.configured && !!baseUrl, baseUrl }
    return { configured: desktopConfig.configured, baseUrl }
  } catch {
    desktopConfig = { known: true, configured: false, baseUrl: '' }
    return null
  }
}

function shouldUseDesktopBridge(): boolean {
  const bridge = desktopPlatformBridge()
  if (!bridge) return false
  if (desktopConfig.configured) return true
  if (typeof location !== 'undefined' && location.protocol === 'file:') return true
  return !import.meta.env.DEV
}

/** 拼出平台接口的完整地址（用于 window.open 等无法走 fetch 的场景；桌面端适配远程服务）。 */
export function apiUrl(path: string): string {
  return `${getApiBase()}${path.startsWith('/') ? path : '/' + path}`
}

/* ---------------- 401 / 403 处理器 ---------------- */

export interface HttpAuthEventInfo {
  path: string
  method: string
  error: ApiError
}

export type UnauthorizedHandler = (info: HttpAuthEventInfo) => void
export type ForbiddenHandler = (info: HttpAuthEventInfo) => void

let unauthorizedHandler: UnauthorizedHandler | null = null
let forbiddenHandler: ForbiddenHandler | null = null

/** 注册平台请求 401 处理器（仅平台资源请求触发，排除登录/引导/me 匿名端点）。 */
export function setUnauthorizedHandler(handler: UnauthorizedHandler | null): void {
  unauthorizedHandler = handler
}

/** 注册平台请求 403 处理器（用于失效并重新拉取当前项目权限，不视为会话失效）。 */
export function setForbiddenHandler(handler: ForbiddenHandler | null): void {
  forbiddenHandler = handler
}

const AUTH_EXEMPT_PATHS = new Set(['/v1/auth/register', '/v1/auth/login', '/v1/auth/bootstrap', '/v1/auth/me'])

function isAuthExemptPath(path: string): boolean {
  const clean = path.split('?')[0] ?? ''
  return AUTH_EXEMPT_PATHS.has(clean)
}

function notifyAuthHandlers(error: ApiError, options: RequestOptions): void {
  if (isAuthExemptPath(error.path)) return
  if (error.status === 401 && !options.suppressUnauthorized) {
    try {
      unauthorizedHandler?.({ path: error.path, method: error.method, error })
    } catch {
      /* 处理器异常不影响原始请求错误 */
    }
  } else if (
    error.status === 403 &&
    !options.suppressForbidden &&
    !error.path.split('?')[0]?.endsWith('/capabilities')
  ) {
    try {
      forbiddenHandler?.({ path: error.path, method: error.method, error })
    } catch {
      /* ignore */
    }
  }
}

export type ResponseMode = 'json' | 'text' | 'blob' | 'arrayBuffer' | 'response'

export interface RequestOptions {
  method?: HttpMethod
  headers?: Record<string, string>
  /** JSON 请求体（自动 JSON.stringify 并补 Content-Type） */
  json?: unknown
  /** 原始请求体（字节/文本/Blob），用于 OpenAPI 原文导入等需保留原始字节的场景 */
  rawBody?: Uint8Array | ArrayBuffer | Blob | string
  contentType?: string
  responseType?: ResponseMode
  signal?: AbortSignal
  /** 仅对非安全方法生效：默认 true；登录/引导/免 CSRF 端点传 false */
  csrf?: boolean
  /** 超时毫秒；超时后按 TIMEOUT 报错（写操作由调用方以幂等键重试） */
  timeoutMs?: number
  /** 不触发全局 401 会话过期处理器（登录/登出/me 或特殊探测） */
  suppressUnauthorized?: boolean
  /** 不触发全局 403 权限刷新处理器 */
  suppressForbidden?: boolean
}

const UNSAFE_METHODS = new Set<HttpMethod>(['POST', 'PUT', 'PATCH', 'DELETE'])

function readCookie(name: string): string | null {
  if (typeof document === 'undefined') return null
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim()
    const eq = trimmed.indexOf('=')
    if (eq < 0) continue
    if (trimmed.slice(0, eq) === name) {
      try {
        return decodeURIComponent(trimmed.slice(eq + 1))
      } catch {
        return trimmed.slice(eq + 1)
      }
    }
  }
  return null
}

/** 写请求前确保 XSRF-TOKEN Cookie 已下发：缺失时先触发一次匿名 GET /v1/meta。 */
async function ensureCsrfToken(signal?: AbortSignal): Promise<string | null> {
  const existing = readCookie('XSRF-TOKEN')
  if (existing) return existing
  try {
    await fetch(apiUrl('/v1/meta'), {
      method: 'GET',
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
      signal,
    })
  } catch {
    /* 触发失败时由后续写请求返回的错误统一呈现 */
  }
  return readCookie('XSRF-TOKEN')
}

function trimSnippet(text: string, max = 200): string {
  const clean = text.replace(/\s+/g, ' ').trim()
  return clean.length > max ? clean.slice(0, max) + '…' : clean
}

/** 解析错误响应：优先统一 ApiError JSON，其次保留状态码/路径/响应片段。 */
export function toApiError(
  status: number,
  method: string,
  path: string,
  headers: Headers,
  rawBody: string,
): ApiError {
  const headerTrace = headers.get('X-Trace-Id') ?? ''
  let payload: Partial<ApiErrorPayload> | null = null
  try {
    const parsed = JSON.parse(rawBody) as unknown
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      payload = parsed as Partial<ApiErrorPayload>
    }
  } catch {
    payload = null
  }
  if (payload && typeof payload.code === 'string' && typeof payload.message === 'string') {
    const errors = Array.isArray(payload.errors)
      ? payload.errors.filter(
          (e): e is ApiFieldError =>
            !!e && typeof e === 'object' && typeof e.field === 'string' && typeof e.message === 'string',
        )
      : []
    return new ApiError({
      status,
      code: payload.code,
      message: payload.message,
      method,
      path,
      traceId: typeof payload.traceId === 'string' ? payload.traceId : headerTrace,
      timestamp: typeof payload.timestamp === 'string' ? payload.timestamp : '',
      errors,
      rawBody: rawBody.slice(0, 1000),
    })
  }
  const snippet = rawBody ? `：${trimSnippet(rawBody)}` : ''
  return new ApiError({
    status,
    code: `HTTP_${status}`,
    message: `请求失败（HTTP ${status} ${path}）${snippet}`,
    method,
    path,
    traceId: headerTrace,
    rawBody: rawBody.slice(0, 1000),
  })
}

function parseFilename(disposition: string | null): string | null {
  if (!disposition) return null
  const star = /filename\*=UTF-8''([^;]+)/i.exec(disposition)
  if (star?.[1]) {
    try {
      return decodeURIComponent(star[1].trim())
    } catch {
      return star[1].trim()
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(disposition)
  return plain?.[1]?.trim() ?? null
}

export function contentDispositionFilename(disposition: string | null): string | null {
  return parseFilename(disposition)
}

function buildBody(
  options: RequestOptions,
  headers: Record<string, string>,
): BodyInit | undefined {
  if (options.json !== undefined) {
    if (!headers['Content-Type']) headers['Content-Type'] = 'application/json'
    return JSON.stringify(options.json)
  }
  if (options.rawBody !== undefined) {
    if (options.contentType && !headers['Content-Type']) headers['Content-Type'] = options.contentType
    if (typeof options.rawBody === 'string') return options.rawBody
    if (options.rawBody instanceof Blob) return options.rawBody
    if (options.rawBody instanceof Uint8Array) {
      // 复制到独立 ArrayBuffer，避免被更宽视图干扰
      return options.rawBody.slice().buffer as ArrayBuffer
    }
    return options.rawBody
  }
  return undefined
}

/* ---------------- 桌面端请求转发辅助 ---------------- */

function genRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `req-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = ''
  const chunk = 0x8000
  for (let i = 0; i < bytes.length; i += chunk) {
    const slice = bytes.subarray(i, i + chunk)
    binary += String.fromCharCode(...slice)
  }
  return btoa(binary)
}

function base64ToBytes(base64: string): Uint8Array {
  const binary = atob(base64)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i)
  return bytes
}

function headersFromPairs(pairs: [string, string][] | undefined): Headers {
  const headers = new Headers()
  for (const [name, value] of pairs ?? []) {
    if (!name) continue
    try {
      headers.append(name, value)
    } catch {
      /* 忽略非法头 */
    }
  }
  return headers
}

async function buildBridgeBody(
  options: RequestOptions,
  headers: Record<string, string>,
): Promise<{ bodyText?: string; bodyBase64?: string }> {
  if (options.json !== undefined) {
    if (!headers['Content-Type']) headers['Content-Type'] = 'application/json'
    return { bodyText: JSON.stringify(options.json) }
  }
  if (options.rawBody !== undefined) {
    if (options.contentType && !headers['Content-Type']) headers['Content-Type'] = options.contentType
    const raw = options.rawBody
    if (typeof raw === 'string') return { bodyText: raw }
    let bytes: Uint8Array
    if (raw instanceof Blob) bytes = new Uint8Array(await raw.arrayBuffer())
    else if (raw instanceof Uint8Array) bytes = raw
    else bytes = new Uint8Array(raw)
    return { bodyBase64: bytesToBase64(bytes) }
  }
  return {}
}

function bridgeResultText(result: DesktopPlatformResponse): string {
  if (typeof result.bodyText === 'string') return result.bodyText
  if (result.bodyBase64) {
    try {
      return new TextDecoder('utf-8').decode(base64ToBytes(result.bodyBase64))
    } catch {
      return ''
    }
  }
  return ''
}

function bridgeResultBytes(result: DesktopPlatformResponse): Uint8Array {
  if (result.bodyBase64) {
    try {
      return base64ToBytes(result.bodyBase64)
    } catch {
      /* 回落文本 */
    }
  }
  const text = typeof result.bodyText === 'string' ? result.bodyText : ''
  return new TextEncoder().encode(text)
}

function makeBridgeResponse(result: DesktopPlatformResponse): Response {
  const headers = headersFromPairs(result.headers)
  const bytes = bridgeResultBytes(result)
  const text = bridgeResultText(result)
  const res = {
    ok: result.ok,
    status: result.status,
    statusText: result.statusText,
    headers,
    url: '',
    redirected: false,
    type: 'basic',
    bodyUsed: false,
    arrayBuffer: async () => bytes.slice().buffer,
    text: async () => text,
    blob: async () =>
      new Blob([bytes.slice().buffer as ArrayBuffer], { type: headers.get('Content-Type') ?? '' }),
    json: async () => JSON.parse(text) as unknown,
    clone() {
      return res
    },
  }
  return res as unknown as Response
}

function makeTimeoutError(method: string, path: string, timeoutMs?: number): ApiError {
  return new ApiError({
    status: 0,
    code: 'TIMEOUT',
    message: timeoutMs
      ? `请求超时（${timeoutMs}ms），结果可能未知，请先核对服务端状态再决定是否重试`
      : '请求超时，结果可能未知，请先核对服务端状态再决定是否重试',
    method,
    path,
    timeout: true,
  })
}

function makeAbortError(method: string, path: string): ApiError {
  return new ApiError({ status: 0, code: 'ABORTED', message: '请求已取消', method, path, aborted: true })
}

async function requestViaDesktopBridge<T>(
  bridge: DesktopPlatformBridge,
  path: string,
  options: RequestOptions,
): Promise<T> {
  const method = options.method ?? 'GET'
  const mode: ResponseMode = options.responseType ?? 'json'
  const headers: Record<string, string> = {
    Accept:
      mode === 'json'
        ? 'application/json'
        : mode === 'text'
          ? 'text/plain, */*'
          : '*/*',
    ...options.headers,
  }
  const { bodyText, bodyBase64 } = await buildBridgeBody(options, headers)
  const requestId = genRequestId()
  let timedOut = false
  let abortedByCaller = false
  let rejectRace: ((err: ApiError) => void) | null = null
  const cancelRace = new Promise<never>((_, reject) => {
    rejectRace = reject
  })
  const cancelBridge = (): void => {
    void bridge.cancel(requestId).catch(() => undefined)
  }
  const onCallerAbort = (): void => {
    if (abortedByCaller) return
    abortedByCaller = true
    cancelBridge()
    rejectRace?.(makeAbortError(method, path))
  }
  const callerSignal = options.signal
  if (callerSignal) {
    if (callerSignal.aborted) {
      abortedByCaller = true
    } else {
      callerSignal.addEventListener('abort', onCallerAbort, { once: true })
    }
  }
  const timer =
    options.timeoutMs && options.timeoutMs > 0
      ? setTimeout(() => {
          if (timedOut) return
          timedOut = true
          cancelBridge()
          rejectRace?.(makeTimeoutError(method, path, options.timeoutMs))
        }, options.timeoutMs)
      : undefined

  try {
    if (abortedByCaller) throw makeAbortError(method, path)
    let result: DesktopPlatformResponse
    try {
      result = await Promise.race([
        bridge.request({
          requestId,
          method,
          path,
          headers: Object.entries(headers),
          ...(bodyText !== undefined ? { bodyText } : {}),
          ...(bodyBase64 !== undefined ? { bodyBase64 } : {}),
          contentType: headers['Content-Type'] ?? '',
          responseType: mode === 'json' || mode === 'text' ? 'text' : 'base64',
          timeoutMs: options.timeoutMs,
        }),
        cancelRace,
      ])
    } catch (err) {
      if (abortedByCaller) throw makeAbortError(method, path)
      if (timedOut) throw makeTimeoutError(method, path, options.timeoutMs)
      if (err instanceof ApiError) throw err
      const detail = err instanceof Error ? err.message : String(err)
      throw new ApiError({
        status: 0,
        code: 'NETWORK_ERROR',
        message: `无法连接服务端（${path}）：${detail}`,
        method,
        path,
        network: true,
      })
    }
    if (abortedByCaller) throw makeAbortError(method, path)
    if (timedOut) throw makeTimeoutError(method, path, options.timeoutMs)

    if (!result.ok) {
      if (result.error) {
        if (result.error.aborted) throw makeAbortError(method, path)
        if (result.error.timeout) throw makeTimeoutError(method, path, options.timeoutMs)
        const detail = `${result.error.phase || 'request'}: ${result.error.message || '未知错误'}`
        throw new ApiError({
          status: 0,
          code: 'NETWORK_ERROR',
          message: `无法连接服务端（${path}）：${detail}`,
          method,
          path,
          network: true,
        })
      }
      const rawText = bridgeResultText(result)
      const responseHeaders = headersFromPairs(result.headers)
      throw toApiError(result.status, method, path, responseHeaders, rawText)
    }

    if (mode === 'response') return makeBridgeResponse(result) as unknown as T
    const bytes = bridgeResultBytes(result)
    if (mode === 'arrayBuffer') {
      return bytes.slice().buffer as unknown as T
    }
    if (mode === 'blob') {
      const contentType = headersFromPairs(result.headers).get('Content-Type') ?? ''
      return new Blob([bytes.slice().buffer as ArrayBuffer], { type: contentType }) as unknown as T
    }
    const text = bridgeResultText(result)
    if (mode === 'text') return text as unknown as T
    if (!text) return undefined as T
    try {
      return JSON.parse(text) as T
    } catch {
      throw new ApiError({
        status: result.status,
        code: 'INVALID_JSON',
        message: `服务端响应不是合法 JSON（${path}）`,
        method,
        path,
        traceId: headersFromPairs(result.headers).get('X-Trace-Id') ?? '',
        rawBody: text.slice(0, 1000),
      })
    }
  } finally {
    if (timer !== undefined) clearTimeout(timer)
    if (callerSignal) callerSignal.removeEventListener('abort', onCallerAbort)
  }
}

async function performRequest<T>(path: string, options: RequestOptions): Promise<T> {
  const method = options.method ?? 'GET'
  const mode: ResponseMode = options.responseType ?? 'json'

  // 桌面端：已配置远程团队服务或打包壳加载时走主进程平台通道
  const bridge = desktopPlatformBridge()
  if (bridge) {
    if (!desktopConfig.known) await syncDesktopPlatformConfig()
    if (shouldUseDesktopBridge()) return requestViaDesktopBridge<T>(bridge, path, options)
  }

  const headers: Record<string, string> = {
    Accept:
      mode === 'json'
        ? 'application/json'
        : mode === 'text'
          ? 'text/plain, */*'
          : '*/*',
    ...options.headers,
  }
  const body = buildBody(options, headers)

  // 超时与调用方取消统一走 AbortController，区分超时与主动取消
  const controller = new AbortController()
  let timedOut = false
  let abortedByCaller = false
  const callerSignal = options.signal
  const onCallerAbort = (): void => {
    abortedByCaller = true
    controller.abort()
  }
  if (callerSignal) {
    if (callerSignal.aborted) {
      abortedByCaller = true
      controller.abort()
    } else {
      callerSignal.addEventListener('abort', onCallerAbort, { once: true })
    }
  }
  const timer =
    options.timeoutMs && options.timeoutMs > 0
      ? setTimeout(() => {
          timedOut = true
          controller.abort()
        }, options.timeoutMs)
      : undefined

  try {
    const unsafe = UNSAFE_METHODS.has(method)
    if (unsafe && options.csrf !== false) {
      const token = await ensureCsrfToken(controller.signal)
      if (token) headers['X-XSRF-TOKEN'] = token
    }

    let response: Response
    try {
      response = await fetch(apiUrl(path), {
        method,
        headers,
        body,
        credentials: 'same-origin',
        signal: controller.signal,
      })
    } catch (err) {
      if (abortedByCaller) throw makeAbortError(method, path)
      if (timedOut) throw makeTimeoutError(method, path, options.timeoutMs)
      const detail = err instanceof Error ? err.message : String(err)
      throw new ApiError({
        status: 0,
        code: 'NETWORK_ERROR',
        message: `无法连接服务端（${path}）：${detail}`,
        method,
        path,
        network: true,
      })
    }

    if (!response.ok) {
      let text = ''
      try {
        text = await response.text()
      } catch {
        text = ''
      }
      throw toApiError(response.status, method, path, response.headers, text)
    }

    if (mode === 'response') return response as unknown as T
    if (mode === 'arrayBuffer') return (await response.arrayBuffer()) as unknown as T
    if (mode === 'blob') return (await response.blob()) as unknown as T
    const text = await response.text()
    if (mode === 'text') return text as unknown as T
    if (!text) return undefined as T
    try {
      return JSON.parse(text) as T
    } catch {
      throw new ApiError({
        status: response.status,
        code: 'INVALID_JSON',
        message: `服务端响应不是合法 JSON（${path}）`,
        method,
        path,
        traceId: response.headers.get('X-Trace-Id') ?? '',
        rawBody: text.slice(0, 1000),
      })
    }
  } finally {
    if (timer !== undefined) clearTimeout(timer)
    if (callerSignal) callerSignal.removeEventListener('abort', onCallerAbort)
  }
}

/**
 * 平台请求入口。
 * @template T 按 responseType 对应的返回类型（json 默认）
 */
export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  try {
    return await performRequest<T>(path, options)
  } catch (err) {
    if (err instanceof ApiError) notifyAuthHandlers(err, options)
    throw err
  }
}

type ExtraOptions = Omit<RequestOptions, 'method' | 'json' | 'rawBody'>

export const http = {
  get: <T>(path: string, options?: ExtraOptions) =>
    request<T>(path, { ...options, method: 'GET' }),
  post: <T>(path: string, json?: unknown, options?: ExtraOptions) =>
    request<T>(path, { ...options, method: 'POST', json }),
  postRaw: <T>(
    path: string,
    rawBody: Uint8Array | ArrayBuffer | Blob | string,
    options?: ExtraOptions,
  ) => request<T>(path, { ...options, method: 'POST', rawBody }),
  put: <T>(path: string, json?: unknown, options?: ExtraOptions) =>
    request<T>(path, { ...options, method: 'PUT', json }),
  patch: <T>(path: string, json?: unknown, options?: ExtraOptions) =>
    request<T>(path, { ...options, method: 'PATCH', json }),
  delete: <T>(path: string, options?: ExtraOptions) =>
    request<T>(path, { ...options, method: 'DELETE' }),
}

export { BASE_URL as API_BASE }
