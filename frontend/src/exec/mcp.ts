/**
 * MCP 执行器（docs/02 §3）：现代 Streamable HTTP 传输的 JSON-RPC 2.0。
 * - 单端点 POST，Accept 同列 application/json、text/event-stream；回复为 JSON 或本次请求专属 SSE。
 * - 流程：initialize（能力协商 + Mcp-Session-Id 捕获）→ notifications/initialized → tools/list / tools/call。
 * - initialize 返回的服务端 protocolVersion 优先后续请求的 MCP-Protocol-Version 头。
 * - 区分三层失败：传输错误（ok:false cors/network）、RPC error（ok:false protocol，含 code/message）、
 *   result.isError（工具业务失败，仍 ok:true，正文原样展示供 UI 区分，docs/02 §3.2）。
 * - stdio 传输需本机 Agent（桌面壳），浏览器直连不可用——由 store 在入口拦截，此处只处理 HTTP。
 */
import type {
  ExecEvent,
  ExecHooks,
  ExecHttpTransport,
  ExecRequest,
  ExecResult,
  ExecTiming,
} from './types'
import { createFetchTransport, transportFailure } from './transport'

const DEFAULT_VERSION = '2026-07-28'
const CLIENT_INFO = { name: 'SpecFerry', version: '0.1.0' }

/** 单个 JSON-RPC 响应（只取关心的字段，未识别字段保留在原始正文里） */
interface JsonRpcResponse {
  jsonrpc?: string
  id?: number | string | null
  result?: Record<string, unknown>
  error?: { code?: number; message?: string; data?: unknown }
}

/** 一次 RPC 的传输层结果 */
interface RpcReply {
  status: number
  statusText: string
  headers: [string, string][]
  text: string
  sessionId?: string
}

export async function execMcp(
  req: ExecRequest,
  hooks: ExecHooks = {},
  transport?: ExecHttpTransport,
): Promise<ExecResult> {
  const send = transport ?? createFetchTransport()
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
  const timer = window.setTimeout(() => ctrl.abort(), req.timeoutMs ?? 60_000)
  const t0 = performance.now()
  const requestedVersion = req.version || DEFAULT_VERSION

  const timing = (): ExecTiming => ({
    total: Math.round(performance.now() - t0),
    // JSON-RPC 多次往返的分段对单次"调用"语义无意义，浏览器也无法按 RPC 拆分 resource timing
    dns: null,
    tcp: null,
    tls: null,
    wait: null,
    download: null,
  })

  const fail = (error: NonNullable<ExecResult['error']>, reply?: RpcReply): ExecResult => {
    emit({ t: Date.now(), kind: 'error', data: error.message })
    return {
      ok: false,
      status: reply?.status,
      statusText: reply?.statusText,
      headers: reply?.headers ?? [],
      body: reply?.text ?? '',
      bodySize: reply ? reply.text.length : 0,
      timing: timing(),
      events,
      error,
    }
  }

  try {
    /* ---- 1. initialize：协商版本 + 捕获会话 ---- */
    const initReply = await postRpc(
      req,
      'initialize',
      { protocolVersion: requestedVersion, capabilities: {}, clientInfo: CLIENT_INFO },
      [],
      requestedVersion,
      emit,
      send,
      ctrl.signal,
    )
    const init = checkReply(initReply, 1)
    if ('error' in init) return fail(init.error, initReply)
    const parsedInit = init.parsed
    const serverVersion =
      parsedInit?.result && typeof parsedInit.result.protocolVersion === 'string'
        ? parsedInit.result.protocolVersion
        : requestedVersion
    // 旧 Streamable HTTP 依赖 Mcp-Session-Id 续传；现代实现可选，捕获即复用
    const sessionHeaders: [string, string][] = initReply.sessionId
      ? [['Mcp-Session-Id', initReply.sessionId]]
      : []

    /* ---- 2. notifications/initialized（通知无 id，202 为预期；失败仅告警不中断） ---- */
    try {
      const nReply = await postRpc(
        req,
        'notifications/initialized',
        {},
        sessionHeaders,
        serverVersion,
        emit,
        send,
        ctrl.signal,
      )
      if (!(nReply.status >= 200 && nReply.status < 300))
        emit({
          t: Date.now(),
          kind: 'message',
          name: 'warn',
          data: `initialized 通知返回 ${nReply.status}（继续执行）`,
        })
    } catch {
      emit({
        t: Date.now(),
        kind: 'message',
        name: 'warn',
        data: 'initialized 通知发送失败（继续执行）',
      })
    }

    /* ---- 3. 按子操作发现或调用 ---- */
    if (req.op === 'list') {
      const listReply = await postRpc(
        req,
        'tools/list',
        {},
        sessionHeaders,
        serverVersion,
        emit,
        send,
        ctrl.signal,
      )
      const listed = checkReply(listReply, 2)
      if ('error' in listed) return fail(listed.error, listReply)
      return done(listReply)
    }

    // tools/call：参数取编辑区 JSON；显式工具名由 store 以 __tool 附带
    let args: unknown = {}
    if (req.body && req.body.trim()) {
      try {
        args = JSON.parse(req.body) as unknown
      } catch {
        return fail({ phase: 'protocol', message: '工具参数不是合法 JSON：请检查参数编辑区内容' })
      }
    }
    const toolName =
      isObj(args) && typeof args.__tool === 'string'
        ? args.__tool
        : urlToolName(logicalUrl(req))
    if (!toolName)
      return fail({ phase: 'protocol', message: '未指定工具名：请先在 Tools 列表选择工具' })
    const callReply = await postRpc(
      req,
      'tools/call',
      {
        name: toolName,
        arguments: isObj(args) && '__tool' in args ? omit(args, '__tool') : (args ?? {}),
        _meta: {
          'io.modelcontextprotocol/protocolVersion': serverVersion,
          'io.modelcontextprotocol/clientInfo': CLIENT_INFO,
          'io.modelcontextprotocol/clientCapabilities': {},
        },
      },
      sessionHeaders,
      serverVersion,
      emit,
      send,
      ctrl.signal,
    )
    const called = checkReply(callReply, 3)
    if ('error' in called) return fail(called.error, callReply)
    // 工具业务失败（result.isError = true）作为失败结果透传，不包装成成功或模拟成功
    if (called.parsed?.result?.isError === true) {
      const detail = toolErrorText(called.parsed?.result ?? {})
      emit({
        t: Date.now(),
        kind: 'message',
        name: 'tool-error',
        data: '工具业务失败（result.isError = true）',
      })
      return fail(
        {
          phase: 'protocol',
          message: '工具业务失败（result.isError = true）' + (detail ? '：' + detail : ''),
        },
        callReply,
      )
    }
    return done(callReply)
  } catch (err) {
    return fail(transportFailure(err, { protocol: 'mcp', cancelled }))
  } finally {
    window.clearTimeout(timer)
    hooks.signal?.removeEventListener('abort', onOuter)
  }

  function done(reply: RpcReply): ExecResult {
    return {
      ok: true,
      status: reply.status,
      statusText: reply.statusText,
      headers: reply.headers,
      body: reply.text,
      bodySize: reply.text.length,
      timing: timing(),
      events,
    }
  }

  /** 传输层校验 + JSON-RPC 错误归一 */
  function checkReply(
    reply: RpcReply,
    id: number,
  ): { parsed: JsonRpcResponse | null } | { error: NonNullable<ExecResult['error']> } {
    let parsed: JsonRpcResponse | null = null
    if (reply.text.trim()) {
      try {
        parsed = JSON.parse(reply.text) as JsonRpcResponse
      } catch {
        parsed = null
      }
    }
    if (!(reply.status >= 200 && reply.status < 300))
      return {
        error: {
          phase: 'protocol',
          message: `MCP 端点返回 HTTP ${reply.status}${reply.statusText ? ' ' + reply.statusText : ''}`,
        },
      }
    if (!parsed || typeof parsed !== 'object' || parsed.jsonrpc !== '2.0')
      return {
        error: {
          phase: 'protocol',
          message: '响应不是合法的 JSON-RPC 2.0 报文（检查端点是否为 Streamable HTTP 传输）',
        },
      }
    if (parsed.error)
      return {
        error: {
          phase: 'protocol',
          message: `JSON-RPC 错误 ${parsed.error.code ?? ''}：${parsed.error.message ?? '未知错误'}`,
        },
      }
    // 通知无响应体（202）时 id 为 undefined；有响应体时必须匹配请求 id
    if (parsed.id !== undefined && parsed.id !== id)
      return {
        error: {
          phase: 'protocol',
          message: `响应 id(${String(parsed.id)}) 与请求 id(${id}) 不匹配`,
        },
      }
    return { parsed }
  }
}

/** 发送一条 JSON-RPC 请求/通知；回复为 JSON 或本次请求专属 SSE（分帧中找到匹配 id 的响应即止） */
async function postRpc(
  req: ExecRequest,
  method: string,
  params: unknown,
  sessionHeaders: [string, string][],
  version: string,
  emit: (e: ExecEvent) => void,
  send: ExecHttpTransport,
  signal?: AbortSignal,
): Promise<RpcReply> {
  const isNotification = method.startsWith('notifications/')
  const id = rpcId(method)
  const payload = JSON.stringify(
    isNotification ? { jsonrpc: '2.0', method, params } : { jsonrpc: '2.0', id, method, params },
  )
  emit({ t: Date.now(), kind: 'message', name: 'rpc', data: `→ ${method}` })

  // 请求头按小写归一化后合并（保留调用方自定义头），再覆盖协议必需头
  const headerMap = new Map<string, [string, string]>()
  for (const [k, v] of req.headers) headerMap.set(k.toLowerCase(), [k, v])
  const setHeader = (k: string, v: string): void => {
    headerMap.set(k.toLowerCase(), [k, v])
  }
  if (req.token && !headerMap.has('authorization'))
    setHeader('Authorization', 'Bearer ' + req.token)
  // 规范要求 Accept 同列两种类型；版本与会话头按协商结果携带
  setHeader('Accept', 'application/json, text/event-stream')
  setHeader('Content-Type', 'application/json')
  setHeader('MCP-Protocol-Version', version)
  for (const [k, v] of sessionHeaders) setHeader(k, v)

  const t0 = performance.now()
  const res = await send({
    url: req.url,
    method: 'POST',
    headers: [...headerMap.values()],
    body: payload,
    timeoutMs: req.timeoutMs,
    followRedirects: req.followRedirects !== false,
    signal,
    // 本次请求专属 SSE：逐帧找匹配 id 的 JSON-RPC 响应
    pickSseFrame: isNotification
      ? undefined
      : (data: string): string | null => {
          try {
            const msg = JSON.parse(data) as JsonRpcResponse
            return msg.id === id ? data : null
          } catch {
            return null
          }
        },
  })

  emit({
    t: performance.now(),
    kind: 'message',
    name: 'rpc',
    data: `← ${method} · HTTP ${res.status} · ${Math.round(performance.now() - t0)} ms`,
  })
  const headerRows: [string, string][] = res.headers
  const sessionId =
    headerRows.find(([k]) => k.toLowerCase() === 'mcp-session-id')?.[1] ?? undefined
  return { status: res.status, statusText: res.statusText, headers: headerRows, text: res.text, sessionId }
}

/** 提取 MCP 工具业务错误文本（result.content[].text） */
function toolErrorText(result: Record<string, unknown>): string {
  const content = result.content
  if (!Array.isArray(content)) return ''
  const parts: string[] = []
  for (const c of content) {
    if (isObj(c) && typeof c.text === 'string' && c.text.trim()) parts.push(c.text.trim())
  }
  const text = parts.join(' / ')
  return text.length > 240 ? text.slice(0, 240) + '…' : text
}

/** rpc id 约定：initialize=1 / tools/list=2 / tools/call=3（引擎内固定，与 checkReply 对应） */
function rpcId(method: string): number {
  if (method === 'initialize') return 1
  if (method === 'tools/list') return 2
  return 3
}

/** 逻辑目标地址：开发代理模式下 req.url 为 /__dev-proxy?url=…，还原真实目标 */
function logicalUrl(req: ExecRequest): string {
  if (req.proxied) {
    try {
      const q = new URL(req.url, 'http://localhost').searchParams.get('url')
      if (q) return q
    } catch {
      /* 非法代理地址按原值尝试 */
    }
  }
  return req.url
}

/** URL 末段兜底工具名（/mcp/find_order → find_order；/mcp 视为端点本身） */
function urlToolName(u: string): string {
  const path = u.split('?')[0] ?? ''
  const segs = path.split('/').filter(Boolean)
  const last = segs[segs.length - 1]
  return last && last !== 'mcp' ? last : ''
}

function isObj(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

function omit(obj: Record<string, unknown>, key: string): Record<string, unknown> {
  const clone = { ...obj }
  delete clone[key]
  return clone
}
