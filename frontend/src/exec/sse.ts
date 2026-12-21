/**
 * SSE 执行器（docs/02 §2.2 SSE 选型）：fetch 流式 + WHATWG 事件流算法增量解析。
 * - 不用 EventSource：支持 POST + Authorization + JSON body，取消即断（AbortController）。
 * - 跨 chunk 缓冲：以行为单位分割（CR/LF/CRLF，块尾孤立 CR 保留待下一块拼接），
 *   首个 BOM 剥除，增量 UTF-8 解码（TextDecoder stream 模式）。
 * - 字段：首个冒号分隔 field/value，仅移除值开头一个空格；`:` 开头为注释心跳（不派发业务帧）。
 * - 多行 data 用 LF 拼接；event 缺省 message；id 忽略含 NUL 的值、空 id 可清除；
 *   retry 只接受 ASCII 数字；空行提交——仅 data 缓冲非空才派发，单个空 data 行仍产生空消息。
 * - EOF 未闭合帧只标残片（close 帧 name='residual'），不派发业务帧。
 */
import type { ExecEvent, ExecHooks, ExecRequest, ExecResult } from './types'
import { ProxyError, proxyErrorMessage } from './proxy'
import { buildFetchBody } from './fetchbody'

/** 解析出的单条 SSE 事件（派发前形态） */
export interface SseFrame {
  event: string
  data: string
  id: string
  retryMs?: number
  /** 该帧的 SSE 原文（保留原始字段行，供 UI 提取 SSE 格式展示） */
  raw?: string
}

/**
 * WHATWG 事件流增量解析器。feed() 喂增量文本，onFrame() 回调完整事件。
 * 独立导出供 MCP Streamable HTTP（响应可能为单请求专属 SSE）复用。
 */
export class SseFrameParser {
  private buf = ''
  private event = ''
  private data: string[] = []
  private id = ''
  private retryMs: number | undefined
  private raw: string[] = []
  private started = false

  constructor(private readonly onFrame: (f: SseFrame) => void) {}

  feed(chunk: string): void {
    if (!this.started) {
      // 首个 BOM 剥除（docs/02 §2.2：处理首个 BOM）
      this.started = true
      chunk = chunk.replace(/^\uFEFF/, '')
    }
    this.buf += chunk
    let work = this.buf
    // 块尾孤立 CR 可能与下一块的 LF 组成 CRLF，先扣下不发
    const holdCr = work.endsWith('\r') ? 1 : 0
    work = work
      .slice(0, work.length - holdCr)
      .replaceAll('\r\n', '\n')
      .replaceAll('\r', '\n')
    const lines = work.split('\n')
    this.buf = (lines.pop() ?? '') + (holdCr ? '\r' : '')
    for (const line of lines) this.line(line)
  }

  /** 流结束：返回未派发的残片（有缓冲但无空行收尾），并复位缓冲 */
  end(): SseFrame | null {
    const residual = this.event || this.data.length ? this.snapshot() : null
    this.buf = ''
    this.event = ''
    this.data = []
    this.raw = []
    return residual
  }

  private snapshot(): SseFrame {
    return {
      event: this.event || 'message',
      data: this.data.join('\n'),
      id: this.id,
      retryMs: this.retryMs,
      raw: this.raw.length ? this.raw.join('\n') : undefined,
    }
  }

  private line(line: string): void {
    if (line === '') return this.dispatch()
    if (line.startsWith(':')) return // 注释心跳：不计业务帧（docs/02 测试用例）
    const ci = line.indexOf(':')
    const field = ci < 0 ? line : line.slice(0, ci)
    let value = ci < 0 ? '' : line.slice(ci + 1)
    if (value.startsWith(' ')) value = value.slice(1) // 仅移除一个空格
    if (field === 'event') {
      this.event = value
      this.raw.push(line)
    } else if (field === 'data') {
      this.data.push(value)
      this.raw.push(line)
    } else if (field === 'id') {
      // id 含 NUL 忽略；空 id 清除（WHATWG）
      if (!value.includes('\0')) {
        this.id = value
        this.raw.push(line)
      }
    } else if (field === 'retry') {
      // retry 只接受 ASCII 数字
      if (/^\d+$/.test(value)) {
        this.retryMs = Number(value)
        this.raw.push(line)
      }
    }
  }

  private dispatch(): void {
    // 只有 data 缓冲非空才派发（单个空 data 行 data=['']，同样派发为空消息）
    if (!this.data.length) {
      this.event = ''
      this.raw = []
      return
    }
    const frame = this.snapshot()
    this.event = ''
    this.data = []
    this.raw = []
    this.onFrame(frame)
  }
}

/** SSE 原始报文预览上限（与 HTTP 响应正文上限一致） */
export const SSE_PREVIEW_LIMIT = 1024 * 1024

/** 单帧的 SSE 原文（优先保留解析到的原始字段行，缺省按字段重建） */
export function sseFrameText(f: SseFrame): string {
  if (f.raw) return f.raw
  const lines: string[] = []
  if (f.event && f.event !== 'message') lines.push('event: ' + f.event)
  if (f.id) lines.push('id: ' + f.id)
  if (f.retryMs !== undefined) lines.push('retry: ' + f.retryMs)
  for (const part of f.data.split('\n')) lines.push('data: ' + part)
  return lines.join('\n')
}

/** SSE 帧 → 统一流式事件（execSse / HTTP 自动识别 / 桌面原生共用） */
export function sseFrameEvent(f: SseFrame): ExecEvent {
  return {
    t: Date.now(),
    kind: 'message',
    name: f.event,
    data: f.data,
    id: f.id,
    retryMs: f.retryMs,
    raw: sseFrameText(f),
    sse: true,
  }
}

export interface SseStreamResult {
  rawText: string
  truncated: boolean
  bytes: number
  residual: SseFrame | null
}

/** 增量读取响应体并解析 SSE（TextDecoder stream 模式；首个 BOM 由解析器剥除） */
export async function readSseStream(
  body: ReadableStream<Uint8Array>,
  emit: (f: SseFrame) => void,
  limit = SSE_PREVIEW_LIMIT,
): Promise<SseStreamResult> {
  const parser = new SseFrameParser(emit)
  const dec = new TextDecoder()
  const reader = body.getReader()
  const pieces: string[] = []
  let kept = 0
  let bytes = 0
  let truncated = false
  const pushText = (text: string): void => {
    if (!text) return
    parser.feed(text)
    if (kept < limit) {
      const room = limit - kept
      const piece = text.length <= room ? text : text.slice(0, room)
      pieces.push(piece)
      kept += piece.length
      if (piece.length < text.length) truncated = true
    } else {
      truncated = true
    }
  }
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    if (!value || value.byteLength === 0) continue
    bytes += value.byteLength
    pushText(dec.decode(value, { stream: true }))
  }
  pushText(dec.decode())
  const residual = parser.end()
  return { rawText: pieces.join(''), truncated, bytes, residual }
}

const STREAM_METHODS = ['GET', 'HEAD']

export async function execSse(req: ExecRequest, hooks: ExecHooks = {}): Promise<ExecResult> {
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  const ctrl = new AbortController()
  let cancelled = false
  const onOuter = (): void => {
    cancelled = true
    ctrl.abort()
  }
  hooks.signal?.addEventListener('abort', onOuter)
  if (hooks.signal?.aborted) onOuter()
  const t0 = performance.now()

  try {
    const headers = new Headers(req.headers)
    if (req.token && !headers.has('Authorization'))
      headers.set('Authorization', 'Bearer ' + req.token)
    if (!headers.has('Accept')) headers.set('Accept', 'text/event-stream')
    const method = normalizeMethod(req.method)
    const built = buildFetchBody(req)
    if (built.error) throw new ProxyError(built.error)
    const body = STREAM_METHODS.includes(method) ? undefined : built.body
    if (body !== undefined) {
      if (built.isFormData) headers.delete('Content-Type')
      else if (built.contentType && !headers.has('Content-Type'))
        headers.set('Content-Type', built.contentType)
    }
    const res = await fetch(req.url, {
      // SSE 实际 HTTP 方法：SSE 协议条目的 method 字段不是 HTTP 方法，按配置传输归一
      method,
      headers,
      body,
      signal: ctrl.signal,
      credentials: 'omit',
      redirect: req.followRedirects === false ? 'manual' : 'follow',
    })
    const proxyErr = await proxyErrorMessage(res)
    if (proxyErr) throw new ProxyError(proxyErr)
    emit({ t: performance.now(), kind: 'status', data: res.status, name: res.statusText })
    const headerRows: [string, string][] = [...res.headers.entries()]
    emit({ t: performance.now(), kind: 'headers', name: 'response', data: headerRows })

    if (!res.body) {
      return finish(
        {
          ok: res.ok,
          status: res.status,
          statusText: res.statusText,
          headers: headerRows,
          body: '',
          bodySize: 0,
          timing: timing(t0),
          events,
        },
        {
          phase: 'protocol',
          message: '响应无内容流（Content-Type 非 text/event-stream 或响应为空）',
        },
      )
    }
    const streamed = await readSseStream(res.body, (f) => emit(sseFrameEvent(f)))
    // EOF 未闭合帧只标残片，不派发
    const residual = streamed.residual
    emit({
      t: performance.now(),
      kind: 'close',
      name: residual ? 'residual' : 'eof',
      data: residual ? `残片未派发：${residual.event} · ${residual.data.slice(0, 80)}` : '流结束',
    })
    return {
      ok: true,
      status: res.status,
      statusText: res.statusText,
      headers: headerRows,
      body: streamed.rawText,
      bodySize: streamed.bytes,
      bodyTruncated: streamed.truncated,
      timing: timing(t0),
      events,
    }
  } catch (err) {
    emit({ t: performance.now(), kind: 'close', name: cancelled ? 'cancel' : 'error' })
    const error = cancelled
      ? { phase: 'abort' as const, message: '已取消订阅' }
      : err instanceof ProxyError
        ? { phase: 'connect' as const, message: err.message }
        : err instanceof TypeError
        ? {
            phase: 'cors' as const,
            message:
              '无法建立事件流：目标未允许跨域（CORS）或主机不可达（浏览器不可测区分）。' +
              '若目标是内网或本机服务，请改用本地 Agent（桌面壳）或模拟执行。',
          }
        : { phase: 'network' as const, message: err instanceof Error ? err.message : String(err) }
    return {
      ok: false,
      status: 0,
      statusText: '',
      headers: [],
      body: '',
      bodySize: 0,
      timing: timing(t0),
      events,
      error,
    }
  } finally {
    hooks.signal?.removeEventListener('abort', onOuter)
  }
}

/** SSE 条目 method 归一：SSE/空 → GET；显式 POST 配置保留 */
function normalizeMethod(m: string): string {
  const upper = m.toUpperCase()
  return upper === 'SSE' || upper === '' ? 'GET' : upper
}

function timing(t0: number): ExecResult['timing'] {
  // SSE 是长连接：只报总耗时；分段语义不属于单次订阅（浏览器也不可测流式分段）
  return {
    total: Math.round(performance.now() - t0),
    dns: null,
    tcp: null,
    tls: null,
    wait: null,
    download: null,
  }
}

function finish(r: ExecResult, error: { phase: 'protocol'; message: string }): ExecResult {
  return { ...r, ok: false, error }
}
