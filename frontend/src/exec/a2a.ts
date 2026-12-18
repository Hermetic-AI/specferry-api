/**
 * A2A 执行器（docs/02 §4）：JSON-RPC over HTTPS，协议请求发送 A2A-Version: 1.0。
 * - op 'card'：GET /.well-known/agent-card.json（对应"Agent Card"页签），检查大小后原样返回 JSON。
 * - op 'send'：JSON-RPC message/send——发送面板消息文本组装为 text Part，每条消息分配新 messageId；
 *   直接返回 Message 即本次交互结束，返回 Task 则建立任务卡（正文原样展示）。
 * - 浏览器限制：无法核验 Card 签名、无法选择 supportedInterfaces 绑定（需 Agent/受控网络），如实标注。
 */
import type {
  ExecEvent,
  ExecHooks,
  ExecHttpTransport,
  ExecRequest,
  ExecResult,
  ExecTiming,
  ExecTransportResponse,
} from './types'
import { toDevProxyUrl } from './proxy'
import { createFetchTransport, transportFailure } from './transport'

const A2A_VERSION = '1.0'

interface JsonRpcResp {
  jsonrpc?: string
  id?: number
  result?: Record<string, unknown>
  error?: { code?: number; message?: string }
}

export async function execA2a(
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

  const timing = (): ExecTiming => ({
    total: Math.round(performance.now() - t0),
    dns: null,
    tcp: null,
    tls: null,
    wait: null,
    download: null,
  })

  try {
    if (req.op === 'card') return await fetchCard()
    return await sendMessage()
  } catch (err) {
    return fail(transportFailure(err, { protocol: 'a2a', cancelled }))
  } finally {
    window.clearTimeout(timer)
    hooks.signal?.removeEventListener('abort', onOuter)
  }

  function fail(error: NonNullable<ExecResult['error']>, status?: number, text = ''): ExecResult {
    emit({ t: Date.now(), kind: 'error', data: error.message })
    return {
      ok: false,
      status,
      statusText: '',
      headers: [],
      body: text,
      bodySize: text.length,
      timing: timing(),
      events,
      error,
    }
  }

  /** 逻辑目标地址：开发代理模式下 req.url 为 /__dev-proxy?url=…，还原真实目标 */
  function logicalUrl(): string {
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

  /** 实际请求地址：开发代理模式下重新包一层同源代理 */
  function wireUrl(target: string): string {
    return req.proxied && /^https?:\/\//i.test(target) ? toDevProxyUrl(target) : target
  }

  /** 公共请求：统一走传输抽象（浏览器 fetch / 桌面原生通道） */
  async function httpCall(
    method: string,
    target: string,
    headerList: [string, string][],
    body?: string,
  ): Promise<ExecTransportResponse> {
    return send({
      url: wireUrl(target),
      method,
      headers: headerList,
      body,
      timeoutMs: req.timeoutMs,
      followRedirects: req.followRedirects !== false,
      signal: ctrl.signal,
    })
  }

  function headerMap(): Map<string, [string, string]> {
    const map = new Map<string, [string, string]>()
    for (const [k, v] of req.headers) map.set(k.toLowerCase(), [k, v])
    return map
  }

  /** GET Agent Card（统一头与代理错误检查） */
  async function getCard(cardUrl: string): Promise<ExecTransportResponse> {
    const map = headerMap()
    if (req.token && !map.has('authorization')) map.set('authorization', ['Authorization', 'Bearer ' + req.token])
    map.set('accept', ['Accept', 'application/json'])
    map.set('a2a-version', ['A2A-Version', A2A_VERSION])
    emit({ t: Date.now(), kind: 'message', name: 'card', data: `GET ${cardUrl}` })
    return httpCall('GET', cardUrl, [...map.values()])
  }

  /** Agent Card：GET 用户给定地址；非卡片地址失败时回退到源站 /.well-known/agent-card.json */
  async function fetchCard(): Promise<ExecResult> {
    const base = logicalUrl()
    let res = await getCard(base)
    let cardUrl = base
    const isOk = (r: ExecTransportResponse): boolean => r.status >= 200 && r.status < 300
    if (!isOk(res) && !/\.json$/i.test(safePathname(base))) {
      try {
        const alt = new URL('/.well-known/agent-card.json', base).href
        if (alt !== base) {
          res = await getCard(alt)
          cardUrl = alt
        }
      } catch {
        /* 非法 URL 交由下方 HTTP/协议错误如实返回 */
      }
    }
    const headerRows: [string, string][] = res.headers
    const text = res.text
    emit({ t: performance.now(), kind: 'status', data: res.status, name: res.statusText })
    emit({ t: performance.now(), kind: 'headers', name: 'response', data: headerRows })
    if (!isOk(res))
      return fail(
        {
          phase: 'protocol',
          message: `Agent Card 拉取失败：HTTP ${res.status}${res.statusText ? ' ' + res.statusText : ''}`,
        },
        res.status,
        text,
      )
    try {
      JSON.parse(text) as unknown
    } catch {
      return fail(
        {
          phase: 'protocol',
          message: 'Agent Card 不是合法 JSON（检查端点是否为 /.well-known/agent-card.json）',
        },
        res.status,
        text,
      )
    }
    emit({
      t: performance.now(),
      kind: 'close',
      name: 'done',
      data: cardUrl === base ? 'Agent Card 已读取' : `Agent Card 已读取（${cardUrl}）`,
    })
    return {
      ok: true,
      status: res.status,
      statusText: res.statusText,
      headers: headerRows,
      body: text,
      bodySize: text.length,
      timing: timing(),
      events,
    }
  }

  /** message/send：编辑区消息文本 → text Part；返回 Message（即时回答）或 Task（任务卡） */
  async function sendMessage(): Promise<ExecResult> {
    const text = (req.body ?? '').trim()
    if (!text) return fail({ phase: 'protocol', message: '消息内容为空：请先在"发送消息"页签填写' })
    const originalUrl = logicalUrl()
    let targetUrl = originalUrl
    let sameOrigin = true
    // Agent Card 地址本身不是 RPC 端点：先读 Card，按 supportedInterfaces / url 选择实际 message/send 地址
    if (/\/agent-card\.json$/i.test(safePathname(originalUrl))) {
      const cardRes = await getCard(originalUrl)
      const cardText = cardRes.text
      emit({ t: performance.now(), kind: 'status', data: cardRes.status, name: cardRes.statusText })
      if (!(cardRes.status >= 200 && cardRes.status < 300))
        return fail(
          {
            phase: 'protocol',
            message: `Agent Card 拉取失败：HTTP ${cardRes.status}${cardRes.statusText ? ' ' + cardRes.statusText : ''}`,
          },
          cardRes.status,
          cardText,
        )
      let card: Record<string, unknown> | null = null
      try {
        const p = JSON.parse(cardText) as unknown
        if (p && typeof p === 'object') card = p as Record<string, unknown>
      } catch {
        card = null
      }
      if (!card)
        return fail(
          {
            phase: 'protocol',
            message: '响应不是合法的 JSON-RPC 2.0 报文：Agent Card 不是合法 JSON',
          },
          cardRes.status,
          cardText,
        )
      const endpoint = pickEndpoint(card, originalUrl)
      if (!endpoint)
        return fail(
          {
            phase: 'protocol',
            message: 'Agent Card 缺少可用的 RPC 端点（url / supportedInterfaces）',
          },
          cardRes.status,
          cardText,
        )
      targetUrl = endpoint
      try {
        sameOrigin = new URL(targetUrl).origin === new URL(originalUrl).origin
      } catch {
        sameOrigin = false
      }
      emit({
        t: Date.now(),
        kind: 'message',
        name: 'endpoint',
        data: `Card 指定 RPC 端点 ${targetUrl}`,
      })
    }
    const payload = JSON.stringify({
      jsonrpc: '2.0',
      id: 1,
      method: 'message/send',
      params: {
        message: {
          role: 'user',
          kind: 'message',
          messageId: newMessageId(),
          parts: [{ kind: 'text', text }],
        },
      },
    })
    const map = headerMap()
    // 跨域 Card 端点不继承认证（docs/02 §4：跨域不得继承认证）
    if (!sameOrigin) {
      map.delete('authorization')
      map.delete('cookie')
    }
    if (sameOrigin && req.token && !map.has('authorization'))
      map.set('authorization', ['Authorization', 'Bearer ' + req.token])
    map.set('content-type', ['Content-Type', 'application/json'])
    map.set('accept', ['Accept', 'application/json'])
    map.set('a2a-version', ['A2A-Version', A2A_VERSION])
    emit({
      t: Date.now(),
      kind: 'message',
      name: 'send',
      data: text.length > 120 ? text.slice(0, 120) + '…' : text,
    })
    const res = await httpCall('POST', targetUrl, [...map.values()], payload)
    const headerRows: [string, string][] = res.headers
    const body = res.text
    emit({ t: performance.now(), kind: 'status', data: res.status, name: res.statusText })
    emit({ t: performance.now(), kind: 'headers', name: 'response', data: headerRows })
    if (!(res.status >= 200 && res.status < 300))
      return fail(
        {
          phase: 'protocol',
          message: `message/send 失败：HTTP ${res.status}${res.statusText ? ' ' + res.statusText : ''}`,
        },
        res.status,
        body,
      )
    let parsed: JsonRpcResp | null = null
    try {
      parsed = JSON.parse(body) as JsonRpcResp
    } catch {
      parsed = null
    }
    if (!parsed || parsed.jsonrpc !== '2.0')
      return fail(
        { phase: 'protocol', message: '响应不是合法的 JSON-RPC 2.0 报文' },
        res.status,
        body,
      )
    if (parsed.error)
      return fail(
        {
          phase: 'protocol',
          message: `JSON-RPC 错误 ${parsed.error.code ?? ''}：${parsed.error.message ?? '未知错误'}`,
        },
        res.status,
        body,
      )
    // 任务以 failed / canceled / rejected 结束属业务失败，作为失败结果透传
    if (isTask(parsed.result)) {
      const st = parsed.result?.status as Record<string, unknown> | undefined
      const state = typeof st?.state === 'string' ? st.state : ''
      if (['failed', 'canceled', 'cancelled', 'rejected'].includes(state.toLowerCase())) {
        const detail = taskErrorText(st)
        emit({ t: Date.now(), kind: 'message', name: 'task-error', data: `A2A 任务失败：${state}` })
        return fail(
          {
            phase: 'protocol',
            message: `A2A 任务失败（${state}）` + (detail ? '：' + detail : ''),
          },
          res.status,
          body,
        )
      }
    }
    // 响应报文原样进入事件流，界面时间线可见即时消息 / 任务卡，原始页签展示完整 JSON-RPC
    emit({ t: performance.now(), kind: 'data', name: 'response', data: body })
    const kind = isTask(parsed.result) ? 'task' : 'message'
    emit({
      t: performance.now(),
      kind: 'close',
      name: 'done',
      data: `返回 ${kind === 'task' ? 'Task（任务卡）' : 'Message（即时消息）'}`,
    })
    return {
      ok: true,
      status: res.status,
      statusText: res.statusText,
      headers: headerRows,
      body,
      bodySize: body.length,
      timing: timing(),
      events,
    }
  }
}

/** 从 Agent Card 选择 JSON-RPC 端点：优先 supportedInterfaces 的 jsonrpc 绑定，其次首项，再兜底卡片 url */
function pickEndpoint(card: Record<string, unknown>, cardUrl: string): string | null {
  const ifaces = Array.isArray(card.supportedInterfaces)
    ? card.supportedInterfaces.filter(
        (x): x is Record<string, unknown> =>
          !!x && typeof x === 'object' && typeof (x as Record<string, unknown>).url === 'string',
      )
    : []
  const chosen =
    ifaces.find((x) => /^json-?rpc$/i.test(String(x.protocolBinding ?? ''))) ?? ifaces[0]
  const raw =
    typeof chosen?.url === 'string'
      ? chosen.url
      : typeof card.url === 'string'
        ? card.url
        : ''
  if (!raw) return null
  try {
    return new URL(raw, cardUrl).href
  } catch {
    return null
  }
}

function safePathname(u: string): string {
  try {
    return new URL(u).pathname
  } catch {
    return u.split('?')[0] ?? u
  }
}

/** 提取 A2A 任务失败详情（status.message.parts[].text） */
function taskErrorText(status: Record<string, unknown> | undefined): string {
  const msg = status?.message
  if (!msg || typeof msg !== 'object') return ''
  const parts = (msg as Record<string, unknown>).parts
  if (!Array.isArray(parts)) return ''
  const texts: string[] = []
  for (const p of parts) {
    if (p && typeof p === 'object') {
      const t = (p as Record<string, unknown>).text
      if (typeof t === 'string' && t.trim()) texts.push(t.trim())
    }
  }
  const s = texts.join(' / ')
  return s.length > 240 ? s.slice(0, 240) + '…' : s
}

function isTask(v: unknown): boolean {
  return (
    !!v &&
    typeof v === 'object' &&
    'id' in (v as Record<string, unknown>) &&
    'status' in (v as Record<string, unknown>)
  )
}

/** 每条消息分配新 messageId（docs/02 §4）；非安全上下文无 crypto.randomUUID 时回退随机串 */
function newMessageId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function')
    return crypto.randomUUID()
  return 'msg-' + Math.random().toString(36).slice(2) + '-' + Date.now().toString(36)
}
