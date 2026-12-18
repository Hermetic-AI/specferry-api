/**
 * HTTP 执行器（docs/02 §1 浏览器直接 fetch 路径 + §2.2）。
 * - AbortController 统一超时/取消；默认 60s（docs/02 §2.2 普通请求上限）。
 * - 响应头经 fetch 可见部分遍历；正文流式读取，超过预览上限截断并标记。
 * - timing 用 Resource Timing 拿 dns/connect/tls；跨源无 Timing-Allow-Origin 时
 *   requestStart 为 0，分段不可观测 → null（UI 显示"浏览器不可测"，docs/02 §2 事件表）。
 * - CORS 失败识别：fetch TypeError + 无响应 → phase 'cors'。浏览器无法区分
 *   DNS 失败/拒绝连接/CORS，文案如实说明两种可能并建议改用本地 Agent 或模拟执行。
 */
import type {
  ExecDownloadResult,
  ExecEvent,
  ExecHooks,
  ExecRedirectHop,
  ExecRequest,
  ExecResult,
  ExecTiming,
} from './types'
import { proxyErrorMessage } from './proxy'
import { readSseStream, sseFrameEvent } from './sse'
import { buildFetchBody } from './fetchbody'
import { bytesToBase64 } from '@/storage/filecache'

/** 响应预览截断阈值（1 MiB；docs/02 §2.2 的 2 MiB 预览上限留作后续配置化） */
const MAX_PREVIEW_BYTES = 1024 * 1024
const DEFAULT_TIMEOUT_MS = 60_000

export async function execHttp(req: ExecRequest, hooks: ExecHooks = {}): Promise<ExecResult> {
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  const ctrl = new AbortController()
  let cancelled = false
  let timedOut = false
  const onOuter = (): void => {
    cancelled = true
    ctrl.abort()
  }
  hooks.signal?.addEventListener('abort', onOuter)
  if (hooks.signal?.aborted) onOuter()
  const timer = window.setTimeout(() => {
    timedOut = true
    ctrl.abort()
  }, req.timeoutMs ?? DEFAULT_TIMEOUT_MS)
  const t0 = performance.now()

  try {
    const headers = new Headers(req.headers)
    if (req.token && !headers.has('Authorization'))
      headers.set('Authorization', 'Bearer ' + req.token)
    const built = buildFetchBody(req)
    if (built.error) {
      const total = Math.round(performance.now() - t0)
      emit({ t: performance.now(), kind: 'error', data: built.error })
      return {
        ok: false,
        headers: [],
        bodySize: 0,
        timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
        events,
        error: { phase: 'protocol', message: built.error },
      }
    }
    const methodUpper = req.method.toUpperCase()
    const hasBody = built.body !== undefined && !['GET', 'HEAD'].includes(methodUpper)
    if (hasBody) {
      if (built.isFormData) headers.delete('Content-Type')
      else if (built.contentType && !headers.has('Content-Type'))
        headers.set('Content-Type', built.contentType)
      else if (!headers.has('Content-Type')) headers.set('Content-Type', 'application/json')
    }

    const follow = req.followRedirects !== false
    const res = await fetch(req.url, {
      method: req.method,
      headers,
      body: hasBody ? built.body : undefined,
      signal: ctrl.signal,
      // 调试客户端不携带页面凭据（docs/02：Cookie Jar 是独立的调试态，非浏览器自动凭据）
      credentials: 'omit',
      // F07：不跟随重定向时显式 manual；浏览器若返回 opaqueredirect（status 0）不可当成功响应
      redirect: follow ? 'follow' : 'manual',
    })
    // 浏览器 manual 重定向：跨源/同源 3xx 往往只暴露 opaque-redirect（status 0, type 'opaqueredirect'）。
    // 这不是成功响应，明确说明限制并引导使用桌面本地 Agent 查看完整跳转详情。
    if (res.type === 'opaqueredirect' || (res.status === 0 && !follow)) {
      const total = Math.round(performance.now() - t0)
      const message =
        '浏览器无法读取 3xx 重定向响应详情（opaque redirect，status 0）：已按「不跟随重定向」处理。' +
        '请在桌面客户端使用「本地 Agent」发送以查看完整状态码、Location 与逐跳详情。'
      emit({ t: performance.now(), kind: 'error', data: message })
      return {
        ok: false,
        status: 0,
        statusText: '',
        headers: [],
        bodySize: 0,
        timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
        events,
        error: { phase: 'protocol', message },
      }
    }
    const proxyErr = await proxyErrorMessage(res)
    if (proxyErr) {
      const total = Math.round(performance.now() - t0)
      emit({ t: performance.now(), kind: 'error', data: '连接失败' })
      return {
        ok: false,
        headers: [],
        bodySize: 0,
        timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
        events,
        error: { phase: 'connect', message: proxyErr },
      }
    }
    const tHeaders = performance.now()
    const headerRows: [string, string][] = [...res.headers.entries()]
    const isRedirectStatus = [301, 302, 303, 307, 308].includes(res.status)
    const location = res.headers.get('location') ?? undefined
    /** 不跟随重定向时可读的 3xx（中间跳转）与最终响应分开记录（F07） */
    const redirects: ExecRedirectHop[] =
      !follow && isRedirectStatus ? [{ url: req.url, method: req.method, status: res.status, location }] : []
    emit({ t: tHeaders, kind: 'status', data: res.status, name: res.statusText })
    emit({ t: tHeaders, kind: 'headers', name: 'response', data: headerRows })
    if (redirects.length)
      emit({
        t: tHeaders,
        kind: 'message',
        name: 'redirect',
        data: `${res.status} ${location ?? '（无 Location）'}（不跟随重定向，已作为中间 3xx 记录）`,
      })

    // 自动识别 SSE：HTTP 接口收到 text/event-stream 时按帧实时解析（与 SSE 协议共用解析器）
    const contentType = (res.headers.get('content-type') ?? '').toLowerCase()
    const sseBody = contentType.includes('text/event-stream') ? res.body : null
    if (sseBody) {
      const streamed = await readSseStream(sseBody, (f) => emit(sseFrameEvent(f)))
      const tEnd = performance.now()
      const total = Math.round(tEnd - t0)
      emit({
        t: tEnd,
        kind: 'close',
        name: streamed.residual ? 'residual' : 'eof',
        data: streamed.residual
          ? `残片未派发：${streamed.residual.event} · ${streamed.residual.data.slice(0, 80)}`
          : '流结束',
      })
      return {
        ok: true,
        status: res.status,
        statusText: res.statusText || (res.ok ? 'OK' : ''),
        headers: headerRows,
        body: streamed.rawText,
        bodySize: streamed.bytes,
        bodyTruncated: streamed.truncated,
        timing: readTiming(req.url, t0, tHeaders, tEnd, total),
        events,
        stream: 'sse',
        finalUrl: res.url || undefined,
        redirects: redirects.length ? redirects : undefined,
      }
    }

    const { text, base64, truncated, sizeBytes, tEnd } = await readBody(res)
    const total = Math.round(performance.now() - t0)
    emit({ t: performance.now(), kind: 'close', name: 'done' })
    return {
      ok: true,
      status: res.status,
      statusText: res.statusText || (res.ok ? 'OK' : ''),
      headers: headerRows,
      body: text,
      bodyBase64: base64,
      bodySize: sizeBytes,
      bodyTruncated: truncated,
      timing: readTiming(req.url, t0, tHeaders, tEnd, total),
      events,
      finalUrl: res.url || undefined,
      redirects: redirects.length ? redirects : undefined,
    }
  } catch (err) {
    const total = Math.round(performance.now() - t0)
    emit({
      t: performance.now(),
      kind: 'error',
      data: cancelled ? '已取消' : timedOut ? '请求超时' : '网络失败',
    })
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
      events,
      error: describeError(err, cancelled, timedOut, req.proxied),
    }
  } finally {
    window.clearTimeout(timer)
    hooks.signal?.removeEventListener('abort', onOuter)
  }
}

/* ---------------- F14：Web 独立完整下载通道（不写入响应快照 / 历史） ---------------- */

interface WritableStreamLike {
  write(chunk: Uint8Array): Promise<void>
  close(): Promise<void>
  abort?(): Promise<void>
}

interface FileHandleLike {
  createWritable(): Promise<WritableStreamLike>
}

type ShowSaveFilePicker = (opts?: {
  suggestedName?: string
  types?: { description?: string; accept: Record<string, string[]> }[]
}) => Promise<FileHandleLike>

function errorName(err: unknown): string {
  return err && typeof err === 'object' && 'name' in err ? String((err as { name?: unknown }).name) : ''
}

function errorMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err)
}

function isCancelError(err: unknown): boolean {
  return errorName(err) === 'AbortError'
}

function isQuotaError(err: unknown): boolean {
  const name = errorName(err)
  const msg = errorMessage(err).toLowerCase()
  return name === 'QuotaExceededError' || msg.includes('quota') || msg.includes('no space')
}

/**
 * Web 端完整下载：优先 showSaveFilePicker 获取可写流并流式写响应（PNG/PDF 等二进制字节一致）；
 * 不支持时退回独立 fetch → Blob → 触发下载。整个过程不进入响应快照，失败/中断不自动重发。
 */
export async function downloadWeb(
  req: ExecRequest,
  defaultName: string,
  signal?: AbortSignal,
): Promise<ExecDownloadResult> {
  const headers = new Headers(req.headers)
  if (req.token && !headers.has('Authorization'))
    headers.set('Authorization', 'Bearer ' + req.token)
  const built = buildFetchBody(req)
  if (built.error) return { ok: false, error: built.error }
  const methodUpper = req.method.toUpperCase()
  const hasBody = built.body !== undefined && !['GET', 'HEAD'].includes(methodUpper)
  if (hasBody) {
    if (built.isFormData) headers.delete('Content-Type')
    else if (built.contentType && !headers.has('Content-Type'))
      headers.set('Content-Type', built.contentType)
    else if (!headers.has('Content-Type')) headers.set('Content-Type', 'application/json')
  }
  const init: RequestInit = {
    method: req.method,
    headers,
    body: hasBody ? built.body : undefined,
    signal,
    credentials: 'omit',
    redirect: 'follow',
  }

  const picker = (window as unknown as { showSaveFilePicker?: ShowSaveFilePicker }).showSaveFilePicker
  let handle: FileHandleLike | undefined
  if (typeof picker === 'function') {
    try {
      handle = await picker.call(window, { suggestedName: defaultName })
    } catch (err) {
      if (isCancelError(err)) return { ok: false, cancelled: true, error: '用户取消了保存' }
      // 非安全上下文 / 权限限制：退回 Blob 下载
      handle = undefined
    }
  }

  if (handle) {
    let writer: WritableStreamLike
    try {
      writer = await handle.createWritable()
    } catch (err) {
      return { ok: false, error: '无法创建写入流：' + errorMessage(err) }
    }
    let res: Response
    try {
      res = await fetch(req.url, init)
    } catch (err) {
      try {
        await writer.abort?.()
      } catch {
        /* 忽略 */
      }
      if (isCancelError(err) || signal?.aborted)
        return { ok: false, cancelled: true, error: '下载已取消' }
      return { ok: false, error: '完整下载请求失败：' + errorMessage(err) }
    }
    const proxyErr = await proxyErrorMessage(res)
    if (proxyErr) {
      try {
        await writer.abort?.()
      } catch {
        /* 忽略 */
      }
      return { ok: false, error: proxyErr }
    }
    let total = 0
    try {
      if (res.body) {
        const reader = res.body.getReader()
        for (;;) {
          const { done, value } = await reader.read()
          if (done) break
          if (!value || value.byteLength === 0) continue
          await writer.write(value)
          total += value.byteLength
        }
      } else {
        const bytes = new Uint8Array(await res.arrayBuffer())
        if (bytes.byteLength) {
          await writer.write(bytes)
          total += bytes.byteLength
        }
      }
      await writer.close()
    } catch (err) {
      try {
        await writer.abort?.()
      } catch {
        /* 忽略 */
      }
      if (isCancelError(err) || signal?.aborted)
        return { ok: false, cancelled: true, error: '下载已取消或写入被中断' }
      if (isQuotaError(err))
        return { ok: false, error: '写入失败：磁盘空间不足或配额不足（' + errorMessage(err) + '）' }
      return { ok: false, error: '写入文件失败（已中止，未自动重发）：' + errorMessage(err) }
    }
    return { ok: true, name: defaultName, path: defaultName, size: total }
  }

  // 回退：独立 fetch 读取完整 Blob（不进入响应快照）
  try {
    const res = await fetch(req.url, init)
    const proxyErr = await proxyErrorMessage(res)
    if (proxyErr) return { ok: false, error: proxyErr }
    const blob = await res.blob()
    const objectUrl = URL.createObjectURL(blob)
    try {
      const a = document.createElement('a')
      a.href = objectUrl
      a.download = defaultName
      a.rel = 'noopener'
      document.body.appendChild(a)
      a.click()
      a.remove()
    } finally {
      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 4000)
    }
    return { ok: true, name: defaultName, size: blob.size }
  } catch (err) {
    if (isCancelError(err) || signal?.aborted)
      return { ok: false, cancelled: true, error: '下载已取消' }
    return { ok: false, error: '完整下载失败（未自动重发）：' + errorMessage(err) }
  }
}

/** 流式读正文；超过预览上限才截断并取消下游（恰好等于上限不算截断） */
async function readBody(res: Response): Promise<{
  text: string
  base64?: string
  truncated: boolean
  sizeBytes: number
  tEnd: number
}> {
  if (!res.body) return { text: '', truncated: false, sizeBytes: 0, tEnd: performance.now() }
  const reader = res.body.getReader()
  const chunks: Uint8Array[] = []
  let kept = 0
  let total = 0
  let truncated = false
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    if (!value || value.byteLength === 0) continue
    total += value.byteLength
    if (kept < MAX_PREVIEW_BYTES) {
      const room = MAX_PREVIEW_BYTES - kept
      const take = value.byteLength <= room ? value : value.subarray(0, room)
      chunks.push(take)
      kept += take.byteLength
    }
    if (total > MAX_PREVIEW_BYTES) {
      truncated = true
      void reader.cancel().catch(() => {})
      break
    }
  }
  const bytes = new Uint8Array(kept)
  let off = 0
  for (const c of chunks) {
    bytes.set(c, off)
    off += c.byteLength
  }
  const contentType = (res.headers.get('content-type') ?? '').toLowerCase()
  const looksText =
    !contentType ||
    /^text\/|json|xml|javascript|ecmascript|x-www-form-urlencoded|event-stream|csv|yaml/.test(
      contentType,
    )
  let text: string | null = null
  if (looksText) {
    try {
      text = new TextDecoder('utf-8', { fatal: true }).decode(bytes)
    } catch {
      text = null
    }
  }
  const binary = text === null
  return {
    text: binary ? '' : (text ?? ''),
    base64: binary ? bytesToBase64(bytes) : undefined,
    truncated,
    sizeBytes: total,
    tEnd: performance.now(),
  }
}

/**
 * Resource Timing 各阶段；无 entry 或 requestStart 为 0（跨源无 TAO 被浏览器置零）
 * 时 dns/tcp/tls 返回 null（浏览器不可测）；wait/download 退化为本地时钟观测值。
 */
function readTiming(
  url: string,
  t0: number,
  tHeaders: number,
  tEnd: number,
  total: number,
): ExecTiming {
  const wait = Math.max(0, Math.round(tHeaders - t0))
  const fallback: ExecTiming = {
    total,
    dns: null,
    tcp: null,
    tls: null,
    wait,
    download: Math.max(0, Math.round(tEnd - tHeaders)),
  }
  const entries = performance.getEntriesByName(url)
  const entry = entries.find((e) => e.startTime >= t0 - 1) as PerformanceResourceTiming | undefined
  // requestStart === 0：跨源且无 Timing-Allow-Origin，浏览器抹去了详细分段
  if (!entry || !(entry.requestStart > 0)) return fallback
  const num = (a: number, b: number): number => Math.max(0, Math.round(b - a))
  const tls =
    entry.secureConnectionStart > 0 ? num(entry.secureConnectionStart, entry.connectEnd) : 0
  const tcp = num(entry.connectStart, entry.connectEnd) - tls
  return {
    total,
    dns: num(entry.domainLookupStart, entry.domainLookupEnd) || null,
    tcp: tcp || null,
    tls: tls || null,
    wait: num(entry.requestStart, entry.responseStart),
    download: num(entry.responseStart, entry.responseEnd) || null,
  }
}

/** 错误归一：取消 > 超时 > TypeError（CORS/网络，浏览器不可区分）> 其他 */
function describeError(
  err: unknown,
  cancelled: boolean,
  timedOut: boolean,
  proxied?: boolean,
): {
  phase: 'abort' | 'timeout' | 'cors' | 'network'
  message: string
} {
  if (cancelled) return { phase: 'abort', message: '请求已取消' }
  if (timedOut)
    return { phase: 'timeout', message: '请求超时（默认 60 秒）。目标服务无响应或网络过慢' }
  if (err instanceof TypeError)
    return proxied
      ? {
          phase: 'network',
          message: '开发代理请求失败：无法连接 Vite 开发服务器（请确认 dev server 正在运行后重试）。',
        }
      : {
          phase: 'cors',
          message:
            '浏览器无法完成请求：目标未允许跨域（CORS），或主机不可达/DNS 失败——浏览器不暴露两者的区别（此分段浏览器不可测）。' +
            '若目标是内网或本机服务，请改用本地 Agent（桌面壳）或模拟执行。',
        }
  return {
    phase: 'network',
    message: err instanceof Error ? err.message : String(err),
  }
}
