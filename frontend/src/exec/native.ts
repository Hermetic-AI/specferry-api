/**
 * 本地 Agent 执行器（桌面端原生网络栈，经 Electron preload IPC 转发到主进程 Node http/https/ws）。
 * - HTTP/SSE：主进程 Node http(s) 发起（不受 CORS 限制，可设置任意请求头 / 代理 / 证书 / Cookie）
 * - WS：主进程原始 WebSocket 客户端（支持握手请求头 / Cookie / 代理 / 自签证书）
 * - MCP/A2A：经 main 进程 Node http(s) 原生传输（F08：支持 TLS / 代理 / Cookie / 超时 / 取消 / 任意头）
 * 失败阶段由主进程按错误码归一（dns/connect/tls/timeout/abort/network/protocol）。
 */
import { desktopApi } from '@/desktop'
import { desktopSettings } from '@/desktop/settings'
import type {
  DesktopNetEvent,
  DesktopNetRequest,
  DesktopNetResult,
  DesktopWsConnectResult,
} from '@/desktop/types'
import type {
  ExecDownloadResult,
  ExecEvent,
  ExecHooks,
  ExecHttpTransport,
  ExecKind,
  ExecPhase,
  ExecRedirectHop,
  ExecRequest,
  ExecResult,
  ExecTiming,
  ExecTransportRequest,
  ExecTransportResponse,
  WsSession,
} from './types'
import { ExecTransportError, PHASE_LABEL } from './types'
import { SseFrameParser, SSE_PREVIEW_LIMIT, sseFrameEvent } from './sse'

export function desktopAvailable(): boolean {
  return !!desktopApi()
}

let seq = 0
function nextId(prefix: string): string {
  seq += 1
  return `${prefix}-${Date.now().toString(36)}-${seq}`
}

const EMPTY_TIMING: ExecTiming = { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null }

function normalizePhase(raw: string | undefined): ExecPhase {
  const p = (raw ?? '').toLowerCase()
  if (
    p === 'dns' ||
    p === 'connect' ||
    p === 'tls' ||
    p === 'timeout' ||
    p === 'abort' ||
    p === 'cors' ||
    p === 'network' ||
    p === 'protocol'
  )
    return p as ExecPhase
  if (p === 'enotfound' || p === 'eai_again') return 'dns'
  if (p === 'econnrefused' || p === 'econnreset' || p === 'ehostunreach') return 'connect'
  if (p.includes('cert') || p.includes('tls') || p.includes('ssl')) return 'tls'
  if (p === 'etimedout' || p === 'timeout') return 'timeout'
  return 'network'
}

function mapTiming(t: DesktopNetResult['timing'] | undefined, fallbackTotal: number): ExecTiming {
  if (!t) return { ...EMPTY_TIMING, total: fallbackTotal }
  return {
    total: t.total ?? fallbackTotal,
    dns: t.dns ?? null,
    tcp: t.tcp ?? null,
    tls: t.tls ?? null,
    wait: t.wait ?? null,
    download: t.download ?? null,
  }
}

function basePayload(req: ExecRequest, id: string): Record<string, unknown> {
  const s = desktopSettings
  return {
    id,
    method: req.method,
    url: req.url,
    headers: req.headers,
    body: req.body,
    bodyType: req.bodyType,
    formFields: req.bodyFields,
    binaryFilePath: req.binaryFilePath,
    binaryFileName: req.binaryFileName,
    binaryMime: req.binaryMime,
    binaryBase64: req.binaryBase64,
    timeoutMs: req.timeoutMs ?? s.timeoutMs ?? 60_000,
    followRedirects: req.followRedirects !== false,
    rejectUnauthorized: s.rejectUnauthorized !== false,
    proxyUrl: s.proxyUrl.trim() || undefined,
    caCert: s.caPath.trim() || undefined,
    clientCert: s.certPath.trim() || undefined,
    clientKey: s.keyPath.trim() || undefined,
    pfx: s.pfxPath.trim() || undefined,
    pfxPassword: s.pfxPassword || undefined,
  }
}

/**
 * 原生 HTTP 执行：HTTP / SSE 走同一流式通道。
 * - 主进程以 stream 模式推送 status / headers / chunk；渲染侧按 Content-Type 判定是否按 SSE 解析
 * - HTTP 接口收到 text/event-stream 时同样实时产出 SSE 帧（stream:'sse'）
 * - 非事件流响应仍由主进程聚合后返回正文
 */
async function execNativeHttp(
  req: ExecRequest,
  hooks: ExecHooks,
  kind: 'http' | 'sse',
): Promise<ExecResult> {
  const api = desktopApi()
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  if (!api) {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: { phase: 'network', message: '桌面桥不可用' },
    }
  }
  const id = nextId(kind)
  const t0 = performance.now()
  let cancelled = false
  let status = 0
  let statusText = ''
  let respHeaders: [string, string][] = []
  /** 是否按 SSE 事件流解析：SSE 协议始终解析；HTTP 在响应头显示 text/event-stream 时切换 */
  let sseActive = kind === 'sse'
  let rawText = ''
  let rawTruncated = false
  let statusEmitted = false
  let headersEmitted = false
  const parser = new SseFrameParser((f) => emit(sseFrameEvent(f)))
  const off = api.net.onEvent((e: DesktopNetEvent) => {
    if (e.id !== id) return
    if (e.type === 'status' && typeof e.status === 'number') {
      status = e.status
      statusText = e.statusText ?? ''
      statusEmitted = true
      emit({ t: performance.now(), kind: 'status', data: e.status, name: statusText })
    } else if (e.type === 'headers' && Array.isArray(e.headers)) {
      respHeaders = e.headers
      const ct = respHeaders.find(([k]) => k.toLowerCase() === 'content-type')?.[1] ?? ''
      if (ct.toLowerCase().includes('text/event-stream')) sseActive = true
      headersEmitted = true
      emit({ t: performance.now(), kind: 'headers', name: 'response', data: e.headers })
    } else if (e.type === 'chunk' && typeof e.text === 'string') {
      if (!sseActive) return
      parser.feed(e.text)
      if (rawText.length < SSE_PREVIEW_LIMIT) {
        const room = SSE_PREVIEW_LIMIT - rawText.length
        const piece = e.text.length <= room ? e.text : e.text.slice(0, room)
        rawText += piece
        if (piece.length < e.text.length) rawTruncated = true
      } else {
        rawTruncated = true
      }
    }
  })
  const onAbort = (): void => {
    cancelled = true
    void api.net.cancel(id)
  }
  hooks.signal?.addEventListener('abort', onAbort)
  if (hooks.signal?.aborted) onAbort()

  try {
    const payload = { ...basePayload(req, id), stream: true }
    const rawResult = await api.net.request(payload as Parameters<typeof api.net.request>[0])
    const r = rawResult as DesktopNetResult & { redirects?: ExecRedirectHop[]; finalUrl?: string }
    const nativeRedirects: ExecRedirectHop[] | undefined = Array.isArray(r.redirects)
      ? r.redirects.map((h) => ({
          url: h.url,
          method: h.method,
          status: h.status,
          location: (h as unknown as { location?: string }).location,
          removedHeaders: h.removedHeaders,
        }))
      : req.followRedirects === false && [301, 302, 303, 307, 308].includes(r.status)
        ? [
            {
              url: req.url,
              method: req.method,
              status: r.status,
              location: r.headers.find(([k]) => k.toLowerCase() === 'location')?.[1],
            },
          ]
        : undefined
    const emitNativeRedirects = (): void => {
      for (const h of nativeRedirects ?? [])
        emit({
          t: performance.now(),
          kind: 'message',
          name: 'redirect',
          data:
            `${h.status} ${h.method} ${h.url}` +
            (h.removedHeaders?.length ? ` · 已移除请求头 ${h.removedHeaders.join(', ')}` : ''),
        })
    }
    if (kind === 'sse' || sseActive) {
      const residual = parser.end()
      if (!status && r.status) status = r.status
      if (!statusText && r.statusText) statusText = r.statusText
      if (!respHeaders.length && r.headers?.length) respHeaders = r.headers
      if (!statusEmitted)
        emit({ t: performance.now(), kind: 'status', data: status, name: statusText })
      if (!headersEmitted)
        emit({ t: performance.now(), kind: 'headers', name: 'response', data: respHeaders })
      emitNativeRedirects()
      emit({
        t: performance.now(),
        kind: 'close',
        name: residual ? 'residual' : 'eof',
        data: residual ? `残片未派发：${residual.event} · ${residual.data.slice(0, 80)}` : '流结束',
      })
      const ct = respHeaders.find(([k]) => k.toLowerCase() === 'content-type')?.[1] ?? ''
      if (kind === 'sse' && r.ok && !ct.toLowerCase().includes('text/event-stream')) {
        return {
          ok: false,
          status: r.status,
          statusText: r.statusText,
          headers: r.headers,
          body: '',
          bodySize: 0,
          timing: mapTiming(r.timing, Math.round(performance.now() - t0)),
          events,
          error: {
            phase: 'protocol',
            message: `响应不是事件流（Content-Type: ${ct || '未提供'}）。SSE 需要 text/event-stream`,
          },
        }
      }
      return {
        ok: r.ok,
        status: r.status,
        statusText: r.statusText,
        headers: respHeaders.length ? respHeaders : r.headers,
        body: rawText,
        bodySize: r.bodySize || rawText.length,
        bodyTruncated: rawTruncated || !!r.truncated,
        timing: mapTiming(r.timing, Math.round(performance.now() - t0)),
        events,
        stream: 'sse',
        finalUrl: r.finalUrl,
        redirects: nativeRedirects,
        error: r.error
          ? {
              phase: cancelled ? 'abort' : normalizePhase(r.error.phase),
              message: cancelled ? '已取消订阅' : r.error.message,
            }
          : undefined,
      }
    }
    // 非事件流 HTTP：统一按终态输出事件时间线
    if (!statusEmitted)
      emit({ t: performance.now(), kind: 'status', data: r.status, name: r.statusText })
    if (!headersEmitted && r.headers.length)
      emit({ t: performance.now(), kind: 'headers', name: 'response', data: r.headers })
    emitNativeRedirects()
    if (r.error) emit({ t: performance.now(), kind: 'error', data: r.error.message })
    else emit({ t: performance.now(), kind: 'close', name: 'done' })
    const result: ExecResult = {
      ok: r.ok,
      status: r.status,
      statusText: r.statusText,
      headers: r.headers,
      body: r.bodyText,
      bodyBase64: r.bodyBase64,
      bodySize: r.bodySize,
      bodyTruncated: r.truncated,
      timing: mapTiming(r.timing, Math.round(performance.now() - t0)),
      events,
      finalUrl: r.finalUrl,
      redirects: nativeRedirects,
      error: r.error
        ? {
            phase: cancelled ? 'abort' : normalizePhase(r.error.phase),
            message: cancelled ? '请求已取消' : r.error.message,
          }
        : undefined,
    }
    return result
  } catch (err) {
    emit({ t: performance.now(), kind: 'error', data: '本地 Agent 执行失败' })
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
      events,
      error: { phase: 'network', message: err instanceof Error ? err.message : String(err) },
    }
  } finally {
    off()
    hooks.signal?.removeEventListener('abort', onAbort)
  }
}

/** 原生 WebSocket：主进程握手（可带请求头 / Cookie / 代理 / 证书），消息事件经 IPC 推送 */
async function execNativeWs(req: ExecRequest, hooks: ExecHooks): Promise<ExecResult> {
  const api = desktopApi()
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  if (!api) {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: { phase: 'network', message: '桌面桥不可用' },
    }
  }
  let target: URL
  try {
    target = new URL(req.url)
  } catch {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: { phase: 'protocol', message: 'WebSocket 地址无效：' + req.url },
    }
  }
  if (target.protocol !== 'ws:' && target.protocol !== 'wss:') {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: {
        phase: 'protocol',
        message: `WebSocket 地址必须以 ws:// 或 wss:// 开头（当前 ${target.protocol}//）`,
      },
    }
  }
  const id = nextId('ws')
  const t0 = performance.now()
  emit({ t: Date.now(), kind: 'status', data: 0, name: 'connecting' })

  let session: WsSession | null = null
  let settled = false
  let off: (() => void) | undefined
  let closedOnce = false
  const cleanup = (): void => {
    off?.()
    off = undefined
  }

  return new Promise<ExecResult>((resolve) => {
    const finishFail = (phase: ExecPhase, message: string): void => {
      if (settled) return
      settled = true
      cleanup()
      emit({ t: Date.now(), kind: 'error', data: message })
      resolve({
        ok: false,
        status: 0,
        statusText: '',
        headers: [],
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
        error: { phase, message },
      })
    }

    off = api.net.onEvent((e: DesktopNetEvent) => {
      if (e.id !== id) return
      if (e.type === 'ws-message') {
        const dir = (e.name === 'send' ? 'send' : 'recv') as 'send' | 'recv'
        emit({ t: Date.now(), kind: 'message', name: dir, data: e.text ?? '' })
      } else if (e.type === 'ws-close') {
        if (closedOnce) return
        closedOnce = true
        emit({
          t: Date.now(),
          kind: 'close',
          name: 'closed',
          data: `连接关闭 · ${e.code ?? 1000}${e.reason ? ' · ' + e.reason : ''}`,
        })
        session = null
        cleanup()
      } else if (e.type === 'ws-error') {
        emit({ t: Date.now(), kind: 'error', data: e.message ?? 'WebSocket 错误' })
      }
    })

    const onAbort = (): void => {
      if (session) {
        session.close()
        return
      }
      void api.net.wsClose(id)
      finishFail('abort', '已取消')
    }
    hooks.signal?.addEventListener('abort', onAbort)

    const payload = {
      id,
      url: req.url,
      headers: req.headers,
      timeoutMs: req.timeoutMs ?? desktopSettings.timeoutMs ?? 60_000,
      rejectUnauthorized: desktopSettings.rejectUnauthorized !== false,
      proxyUrl: desktopSettings.proxyUrl.trim() || undefined,
      caCert: desktopSettings.caPath.trim() || undefined,
      clientCert: desktopSettings.certPath.trim() || undefined,
      clientKey: desktopSettings.keyPath.trim() || undefined,
      pfx: desktopSettings.pfxPath.trim() || undefined,
      pfxPassword: desktopSettings.pfxPassword || undefined,
    }
    void api.net
      .wsConnect(payload)
      .then((r: DesktopWsConnectResult) => {
        if (settled) return
        if (!r.ok) {
          finishFail(normalizePhase(r.error?.phase), r.error?.message ?? 'WebSocket 连接失败')
          return
        }
        settled = true
        emit({ t: Date.now(), kind: 'status', data: 101, name: 'Switching Protocols' })
        session = {
          send: (text) => {
            if (!session) return
            void api.net.wsSend(id, text)
            emit({ t: Date.now(), kind: 'message', name: 'send', data: clip(text) })
          },
          close: () => {
            void api.net.wsClose(id)
          },
        }
        resolve({
          ok: true,
          status: 101,
          statusText: 'Switching Protocols',
          headers: r.headers ?? [],
          body: '',
          bodySize: 0,
          timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
          events,
          session,
        })
        const first = req.body?.trim()
        if (first) session.send(first)
      })
      .catch((err: unknown) => {
        finishFail('network', err instanceof Error ? err.message : String(err))
      })
  })
}

function clip(text: string, max = 400): string {
  return text.length > max ? text.slice(0, max) + '…' : text
}

/** 解析 TCP 类地址：tcp://host:port / dubbo://host:port / host:port */
function parseHostPort(raw: string): { host: string; port: number } | null {
  const s = raw.trim().replace(/^[a-z][a-z0-9+.-]*:\/\//i, '').replace(/\/+$/, '')
  const m = s.match(/^\[?([^\]/]+?)\]?:(\d+)$/)
  if (!m) return null
  const port = Number(m[2])
  if (!m[1] || !port || Number.isNaN(port)) return null
  return { host: m[1], port }
}

function bytesToBase64(bytes: Uint8Array): string {
  let bin = ''
  for (const b of bytes) bin += String.fromCharCode(b)
  return btoa(bin)
}

function base64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64)
  const out = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i)
  return out
}

/** 发送文本按编码转 base64（text = UTF-8 / hex = 16 进制，空白忽略） */
function encodeOut(text: string, encoding: string): string {
  if (encoding === 'hex') {
    const clean = text.replace(/\s+/g, '')
    if (!/^[0-9a-fA-F]*$/.test(clean) || clean.length % 2 !== 0) return ''
    const bytes = new Uint8Array(clean.length / 2)
    for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16)
    return bytesToBase64(bytes)
  }
  return bytesToBase64(new TextEncoder().encode(text))
}

/** 收到字节按编码转展示文本 */
function decodeIn(data: string, encoding: string): string {
  const bytes = base64ToBytes(data)
  if (encoding === 'hex')
    return [...bytes].map((b) => b.toString(16).padStart(2, '0').toUpperCase()).join(' ')
  return new TextDecoder('utf-8', { fatal: false }).decode(bytes)
}

/** 原始 TCP 客户端（桌面端 net.Socket；建连即返回会话句柄，同 WS 语义） */
async function execNativeTcp(req: ExecRequest, hooks: ExecHooks): Promise<ExecResult> {
  const api = desktopApi()
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  if (!api) return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'network', message: '桌面桥不可用' } }
  const hp = parseHostPort(req.url)
  if (!hp) {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: { phase: 'protocol', message: 'TCP 地址无效：需要 tcp://host:port 或 host:port（当前 ' + req.url + '）' },
    }
  }
  const encoding = req.encoding === 'hex' ? 'hex' : 'text'
  const id = nextId('tcp')
  const t0 = performance.now()
  emit({ t: Date.now(), kind: 'status', data: 0, name: 'connecting' })
  return new Promise<ExecResult>((resolve) => {
    let settled = false
    let session: WsSession | null = null
    let off: (() => void) | undefined
    const fail = (phase: ExecPhase, message: string): void => {
      if (settled) return
      settled = true
      off?.()
      emit({ t: Date.now(), kind: 'error', data: message })
      resolve({ ok: false, headers: [], bodySize: 0, timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) }, events, error: { phase, message } })
    }
    off = api.net.onEvent((e: DesktopNetEvent) => {
      if (e.id !== id) return
      if (e.type === 'tcp-open') {
        settled = true
        emit({ t: Date.now(), kind: 'status', data: 200, name: 'connected' })
        session = {
          send: (text) => {
            const b64 = encodeOut(text, encoding)
            if (!b64) {
              emit({ t: Date.now(), kind: 'error', data: encoding === 'hex' ? 'HEX 编码无效：需要成对 0-9a-f，空白忽略' : '发送内容编码失败' })
              return
            }
            void api.net.tcpSend(id, b64)
            emit({ t: Date.now(), kind: 'message', name: 'send', data: clip(text) })
          },
          close: () => {
            void api.net.tcpClose(id)
          },
        }
        resolve({
          ok: true,
          status: 200,
          statusText: 'Connected',
          headers: [],
          body: '',
          bodySize: 0,
          timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
          events,
          session,
        })
        const first = req.body?.trim()
        if (first) session.send(first)
      } else if (e.type === 'tcp-data') {
        emit({ t: Date.now(), kind: 'message', name: 'recv', data: decodeIn(e.data ?? '', encoding) })
      } else if (e.type === 'tcp-close') {
        emit({ t: Date.now(), kind: 'close', name: 'closed', data: '连接关闭' })
        session = null
        off?.()
        off = undefined
      } else if (e.type === 'tcp-error') {
        emit({ t: Date.now(), kind: 'error', data: e.message ?? 'TCP 错误' })
      }
    })
    hooks.signal?.addEventListener('abort', () => {
      void api.net.tcpClose(id)
      fail('abort', '已取消')
    }, { once: true })
    void api.net
      .tcpConnect({ id, host: hp.host, port: hp.port, timeoutMs: req.timeoutMs })
      .then((r) => {
        if (!r.ok) fail(normalizePhase(r.error?.phase), r.error?.message ?? 'TCP 连接失败')
      })
      .catch((err: unknown) => fail('network', err instanceof Error ? err.message : String(err)))
  })
}

/** gRPC 调用（主进程 @grpc/grpc-js；一元与 server streaming） */
async function execNativeGrpc(req: ExecRequest, hooks: ExecHooks): Promise<ExecResult> {
  const api = desktopApi()
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  if (!api) return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'network', message: '桌面桥不可用' } }
  if (!req.proto?.trim())
    return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'protocol', message: '缺少 Proto 定义：请在「Proto 定义」页签粘贴 .proto 内容或选择文件' } }
  if (!req.service?.trim() || !req.rpc?.trim())
    return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'protocol', message: '缺少服务名或方法名' } }
  const t0 = performance.now()
  const id = nextId('grpc')
  const tls = {
    rejectUnauthorized: desktopSettings.rejectUnauthorized !== false,
    caCert: desktopSettings.caPath.trim() || undefined,
    clientCert: desktopSettings.certPath.trim() || undefined,
    clientKey: desktopSettings.keyPath.trim() || undefined,
  }
  const payload = {
    id,
    proto: req.proto,
    address: req.url.replace(/^(?:grpcs?|https?|tls):\/\//i, ''),
    service: req.service,
    method: req.rpc,
    message: req.body ?? '{}',
    metadata: req.metadata,
    timeoutMs: req.timeoutMs,
    useTls: /^(?:grpcs|https|tls):\/\//i.test(req.url),
    tls,
  }
  const netExt = api.net as typeof api.net & { grpcCancel?: (id: string) => Promise<void> }
  const onAbort = (): void => {
    void netExt.grpcCancel?.(id)
  }
  hooks.signal?.addEventListener('abort', onAbort)
  if (hooks.signal?.aborted) onAbort()
  emit({ t: Date.now(), kind: 'status', data: 0, name: 'invoking' })
  try {
    const r = await api.net.grpcInvoke(payload as Parameters<typeof api.net.grpcInvoke>[0])
    for (const ev of r.events ?? []) emit({ t: Date.now(), kind: 'message', name: ev.name, data: ev.data })
    if (!r.ok && hooks.signal?.aborted) {
      return {
        ok: false,
        headers: [],
        bodySize: 0,
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
        error: { phase: 'abort', message: '已取消' },
      }
    }
    const rExt = r as typeof r & { redirects?: ExecRedirectHop[]; finalUrl?: string }
    if (!r.ok) {
      return {
        ok: false,
        headers: [],
        bodySize: 0,
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
        error: { phase: normalizePhase(r.error?.phase), message: r.error?.message ?? 'gRPC 调用失败' },
      }
    }
    emit({ t: Date.now(), kind: 'status', data: 200, name: r.statusText })
    return {
      ok: true,
      status: 200,
      statusText: r.statusText,
      headers: r.headers,
      body: r.bodyText ?? '',
      bodySize: r.bodySize,
      timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
      events,
      finalUrl: rExt.finalUrl,
      redirects: rExt.redirects,
    }
  } catch (err) {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
      events,
      error: {
        phase: hooks.signal?.aborted ? 'abort' : 'network',
        message: hooks.signal?.aborted
          ? '已取消'
          : err instanceof Error
            ? err.message
            : String(err),
      },
    }
  } finally {
    hooks.signal?.removeEventListener('abort', onAbort)
  }
}

/** Dubbo 泛化调用（Dubbo 2.x legacy Telnet 2222：invoke / ls 命令） */
async function execNativeDubbo(req: ExecRequest, hooks: ExecHooks): Promise<ExecResult> {
  const api = desktopApi()
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  if (!api) return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'network', message: '桌面桥不可用' } }
  const hp = parseHostPort(req.url)
  if (!hp) {
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: EMPTY_TIMING,
      events,
      error: { phase: 'protocol', message: 'Dubbo 地址无效：需要 dubbo://host:port 或 host:port（当前 ' + req.url + '）' },
    }
  }
  const isList = req.op === 'list'
  if (!isList && (!req.service?.trim() || !req.rpc?.trim()))
    return { ok: false, headers: [], bodySize: 0, timing: EMPTY_TIMING, events, error: { phase: 'protocol', message: '缺少服务全名或方法名（如 com.demo.UserService / getUser）' } }
  const command = isList
    ? 'ls\r\n'
    : `invoke ${req.service}.${req.rpc}(${req.body ?? '[]'})\r\n`
  const id = nextId('dubbo')
  const t0 = performance.now()
  emit({ t: Date.now(), kind: 'status', data: 0, name: 'connecting' })
  return new Promise<ExecResult>((resolve) => {
    let settled = false
    let idleTimer: number | undefined
    let buffer = ''
    let overallTimer: number | undefined = undefined
    const finishOk = (body: string): void => {
      if (settled) return
      settled = true
      window.clearTimeout(idleTimer)
      window.clearTimeout(overallTimer)
      off()
      void api.net.tcpClose(id)
      emit({ t: Date.now(), kind: 'close', name: 'closed', data: 'Telnet 会话结束' })
      resolve({
        ok: true,
        status: 200,
        statusText: 'Telnet OK',
        headers: [],
        body,
        bodySize: body.length,
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
      })
    }
    const fail = (phase: ExecPhase, message: string): void => {
      if (settled) return
      settled = true
      window.clearTimeout(idleTimer)
      window.clearTimeout(overallTimer)
      off()
      void api.net.tcpClose(id)
      emit({ t: Date.now(), kind: 'error', data: message })
      resolve({ ok: false, headers: [], bodySize: 0, timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) }, events, error: { phase, message } })
    }
    const armIdle = (): void => {
      // 空闲收集：600ms 无新数据即认为响应完整
      window.clearTimeout(idleTimer)
      idleTimer = window.setTimeout(() => {
        if (buffer.trim()) finishOk(buffer)
        else fail('protocol', '连接后无响应数据')
      }, 600)
    }
    const off = api.net.onEvent((e: DesktopNetEvent) => {
      if (e.id !== id) return
      if (e.type === 'tcp-open') {
        emit({ t: Date.now(), kind: 'status', data: 200, name: 'connected' })
        const b64 = bytesToBase64(new TextEncoder().encode(command))
        void api.net.tcpSend(id, b64)
        emit({ t: Date.now(), kind: 'message', name: 'send', data: clip(command.trim()) })
        armIdle()
      } else if (e.type === 'tcp-data') {
        buffer += decodeIn(e.data ?? '', 'text')
        armIdle()
      } else if (e.type === 'tcp-error') {
        emit({ t: Date.now(), kind: 'error', data: e.message ?? 'TCP 错误' })
      } else if (e.type === 'tcp-close' && !settled) {
        fail('connect', '连接在收到响应前关闭')
      }
    })
    overallTimer = window.setTimeout(() => {
      if (buffer.trim()) finishOk(buffer)
      else fail('timeout', 'Dubbo Telnet 调用超时')
    }, req.timeoutMs ?? 15000)
    hooks.signal?.addEventListener('abort', () => fail('abort', '已取消'), { once: true })
    void api.net
      .tcpConnect({ id, host: hp.host, port: hp.port, timeoutMs: req.timeoutMs })
      .then((r) => {
        if (!r.ok) fail(normalizePhase(r.error?.phase), r.error?.message ?? 'TCP 连接失败')
      })
      .catch((err: unknown) => fail('network', err instanceof Error ? err.message : String(err)))
  })
}

/**
 * F08：MCP/A2A 桌面原生传输（经主进程 Node http(s)，支持 TLS / 代理 / Cookie / 超时 / 取消 / 任意头）。
 * 与浏览器 fetch 传输返回同一 ExecTransportResponse，协议层（JSON-RPC）完全复用。
 * 错误统一抛 ExecTransportError（phase + 明确 Agent 网络/协议文案，区别于浏览器 CORS 提示）。
 */
export function createNativeTransport(baseReq: ExecRequest): ExecHttpTransport {
  return async (t: ExecTransportRequest): Promise<ExecTransportResponse> => {
    const api = desktopApi()
    if (!api) {
      throw new ExecTransportError(
        'network',
        '本地 Agent 需要桌面客户端：当前为网页端，无法走原生网络通道，请改用浏览器直连 / 开发代理，或使用桌面应用。',
      )
    }
    const id = nextId('xport')
    const reqForPayload: ExecRequest = {
      ...baseReq,
      url: t.url,
      method: t.method,
      headers: t.headers,
      body: t.body,
      bodyType: undefined,
      bodyFields: undefined,
      binaryBase64: undefined,
      binaryFilePath: undefined,
      timeoutMs: t.timeoutMs ?? baseReq.timeoutMs,
      followRedirects: t.followRedirects !== false,
    }
    const payload = { ...basePayload(reqForPayload, id), stream: true }
    let status = 0
    let statusText = ''
    let headers: [string, string][] = []
    let sseMatched: string | null = null
    let parser: SseFrameParser | null = null
    let settledEarly = false
    let resolveEarly: ((v: ExecTransportResponse) => void) | null = null
    const earlyPromise = new Promise<ExecTransportResponse>((resolve) => {
      resolveEarly = resolve
    })
    const finishEarly = (): void => {
      if (settledEarly || !resolveEarly || sseMatched === null) return
      settledEarly = true
      void desktopApi()?.net.cancel(id)
      resolveEarly({
        status,
        statusText,
        headers,
        text: sseMatched,
        finalUrl: t.url,
      })
    }
    const off = api.net.onEvent((e: DesktopNetEvent) => {
      if (e.id !== id) return
      if (e.type === 'status' && typeof e.status === 'number') {
        status = e.status
        statusText = e.statusText ?? ''
        return
      }
      if (e.type === 'headers' && Array.isArray(e.headers)) {
        headers = e.headers
        const ct = headers.find(([k]) => k.toLowerCase() === 'content-type')?.[1] ?? ''
        if (t.pickSseFrame && ct.toLowerCase().includes('text/event-stream')) {
          const pick = t.pickSseFrame
          parser = new SseFrameParser((f) => {
            const hit = pick(f.data)
            if (hit !== null && hit !== undefined && hit !== '') {
              sseMatched = hit
              finishEarly()
            }
          })
        }
        return
      }
      if (e.type === 'chunk' && typeof e.text === 'string' && parser && !sseMatched) {
        parser.feed(e.text)
      }
    })
    const onAbort = (): void => {
      void api.net.cancel(id)
    }
    t.signal?.addEventListener('abort', onAbort)
    if (t.signal?.aborted) {
      off()
      t.signal?.removeEventListener('abort', onAbort)
      throw new ExecTransportError('abort', '已取消')
    }
    try {
      const requestPromise = api.net
        .request(payload as Parameters<typeof api.net.request>[0])
        .then((raw) => raw as DesktopNetResult & { finalUrl?: string })
      let r: DesktopNetResult & { finalUrl?: string }
      if (t.pickSseFrame) {
        const winner = await Promise.race([
          requestPromise.then((v) => ({ early: false as const, v })),
          earlyPromise.then((v) => ({ early: true as const, v })),
        ])
        if (winner.early) return winner.v
        r = winner.v
      } else {
        r = await requestPromise
      }
      if (r.ok || r.status > 0) {
        return {
          status: r.status || status,
          statusText: r.statusText || statusText,
          headers: r.headers && r.headers.length ? r.headers : headers,
          text: r.bodyText || sseMatched || '',
          truncated: r.truncated,
          finalUrl: r.finalUrl,
        }
      }
      if (t.signal?.aborted || r.error?.phase === 'abort') {
        if (t.signal?.aborted) throw new ExecTransportError('abort', '已取消')
      }
      const ph = normalizePhase(r.error?.phase)
      throw new ExecTransportError(
        ph,
        '本地 Agent 请求失败（' + (PHASE_LABEL[ph] ?? '网络错误') + '）：' + (r.error?.message ?? '未知错误'),
      )
    } catch (err) {
      if (err instanceof ExecTransportError) throw err
      if (t.signal?.aborted) throw new ExecTransportError('abort', '已取消')
      throw new ExecTransportError(
        'network',
        '本地 Agent 执行失败：' + (err instanceof Error ? err.message : String(err)),
      )
    } finally {
      off()
      t.signal?.removeEventListener('abort', onAbort)
    }
  }
}

/** F14：桌面端完整下载（主进程流式写用户选择文件，不把完整 body 回传渲染层） */
export async function nativeDownload(
  req: ExecRequest,
  defaultName: string,
): Promise<ExecDownloadResult> {
  const api = desktopApi()
  if (!api) return { ok: false, error: '本地 Agent 需要桌面客户端（当前为网页端）' }
  const net = api.net
  if (typeof net.download !== 'function')
    return { ok: false, error: '当前桌面客户端版本不支持流式完整下载，请升级桌面应用' }
  const id = nextId('download')
  const payload = basePayload(req, id)
  try {
    const r = await net.download(payload as unknown as DesktopNetRequest, defaultName)
    return {
      ok: !!r.ok,
      path: r.path,
      size: r.size,
      sha256: r.sha256,
      cancelled: r.cancelled,
      error: r.error,
    }
  } catch (err) {
    return {
      ok: false,
      error: '完整下载失败（未自动重发）：' + (err instanceof Error ? err.message : String(err)),
    }
  }
}

/**
 * agent 模式入口：按协议分发到原生执行器。
 * MCP / A2A 走桌面原生 HTTP 传输（复用 JSON-RPC 协议层）；HTTP / SSE / WS 走桌面原生栈；
 * TCP / gRPC / Dubbo 仅桌面可用；Socket.IO 在渲染层直连。
 */
export async function executeNative(
  kind: ExecKind,
  req: ExecRequest,
  hooks: ExecHooks,
): Promise<ExecResult> {
  if (kind === 'ws') return execNativeWs(req, hooks)
  if (kind === 'sse') return execNativeHttp(req, hooks, 'sse')
  if (kind === 'tcp') return execNativeTcp(req, hooks)
  if (kind === 'grpc') return execNativeGrpc(req, hooks)
  if (kind === 'dubbo') return execNativeDubbo(req, hooks)
  if (kind === 'sio') {
    const { execSio } = await import('./sio')
    return execSio(req, hooks)
  }
  if (kind === 'mcp' || kind === 'a2a') {
    const { execMcp } = await import('./mcp')
    const { execA2a } = await import('./a2a')
    const transport = createNativeTransport(req)
    return kind === 'mcp' ? execMcp(req, hooks, transport) : execA2a(req, hooks, transport)
  }
  return execNativeHttp(req, hooks, 'http')
}

