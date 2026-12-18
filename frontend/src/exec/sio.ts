/**
 * Socket.IO 执行器（Apifox「Socket.IO」调试）。
 * - 渲染层 socket.io-client 直连（websocket / polling 传输），事件帧经 hooks.onFrame 实时推进
 * - 建连成功即返回会话句柄（同 WS 语义）：send = emit 配置事件；close = 主动断开
 * - 服务端任意事件经 socket.onAny 捕获为消息帧（事件名写入 name）
 * 依赖：socket.io-client（渲染产物打包）。
 */
import { io, type Socket } from 'socket.io-client'
import type {
  ExecEvent,
  ExecHooks,
  ExecRequest,
  ExecResult,
  ExecTiming,
  WsSession,
} from './types'

const EMPTY_TIMING: ExecTiming = { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null }

function fail(events: ExecEvent[], phase: 'protocol' | 'network' | 'timeout', message: string, t0: number): ExecResult {
  return {
    ok: false,
    headers: [],
    bodySize: 0,
    timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
    events,
    error: { phase, message },
  }
}

/** 解析消息文本：合法 JSON 发对象，否则原样发字符串 */
function parsePayload(text: string): unknown {
  try {
    return JSON.parse(text) as unknown
  } catch {
    return text
  }
}

export async function execSio(req: ExecRequest, hooks: ExecHooks = {}): Promise<ExecResult> {
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  const t0 = performance.now()
  let target: URL
  try {
    target = new URL(req.url)
  } catch {
    return fail(events, 'protocol', 'Socket.IO 地址无效：' + req.url, t0)
  }
  if (target.protocol !== 'http:' && target.protocol !== 'https:') {
    return fail(
      events,
      'protocol',
      `Socket.IO 地址须为 http:// 或 https://（当前 ${target.protocol}//）`,
      t0,
    )
  }
  const socket: Socket = io(req.url, {
    path: req.socketPath || '/socket.io',
    transports: req.transports === 'polling' ? ['polling', 'websocket'] : ['websocket'],
    auth: req.token && !req.token.includes('{{') ? { token: req.token } : undefined,
    reconnection: false,
    timeout: req.timeoutMs ?? 60_000,
  })
  emit({ t: Date.now(), kind: 'status', data: 0, name: 'connecting' })

  return new Promise<ExecResult>((resolve) => {
    let settled = false
    let session: WsSession | null = null
    let idleTimer: number | undefined

    const armIdle = (): void => {
      // 长连接空闲语义：建连并收到首帧后，空闲 15s 无新帧即认为本次调试完成
      window.clearTimeout(idleTimer)
      idleTimer = window.setTimeout(() => {
        if (!settled) finish()
      }, 15_000)
    }

    const finish = (): void => {
      if (settled) return
      settled = true
      window.clearTimeout(idleTimer)
      resolve({
        ok: true,
        status: 200,
        statusText: 'Socket.IO connected',
        headers: [],
        bodySize: 0,
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
        session: session ?? undefined,
        stream: undefined,
      })
    }

    const failNow = (phase: 'protocol' | 'network' | 'timeout' | 'abort', message: string): void => {
      if (settled) return
      settled = true
      window.clearTimeout(idleTimer)
      socket.disconnect()
      emit({ t: Date.now(), kind: 'error', data: message })
      resolve({
        ok: false,
        headers: [],
        bodySize: 0,
        timing: { ...EMPTY_TIMING, total: Math.round(performance.now() - t0) },
        events,
        error: { phase, message },
      })
    }

    socket.on('connect', () => {
      emit({
        t: Date.now(),
        kind: 'status',
        data: 200,
        name: 'connected',
      })
      const first = req.body?.trim()
      if (first) {
        const evt = req.event || 'message'
        socket.emit(evt, parsePayload(first))
        emit({ t: Date.now(), kind: 'message', name: 'send · ' + evt, data: first })
      }
      armIdle()
      finish()
    })
    socket.onAny((event: string, ...args: unknown[]) => {
      const data = args.length === 1 ? args[0] : args
      emit({
        t: Date.now(),
        kind: 'message',
        name: 'recv · ' + event,
        data: typeof data === 'string' ? data : JSON.stringify(data, null, 2),
      })
      armIdle()
    })
    socket.on('connect_error', (err: Error) => {
      failNow('network', 'Socket.IO 连接失败：' + (err?.message ?? String(err)))
    })
    socket.on('disconnect', (reason: string) => {
      if (!settled) return failNow('network', '连接被断开：' + reason)
      emit({ t: Date.now(), kind: 'close', name: 'closed', data: reason })
      session = null
    })

    session = {
      send(text: string): void {
        const evt = req.event || 'message'
        socket.emit(evt, parsePayload(text))
        emit({ t: Date.now(), kind: 'message', name: 'send · ' + evt, data: text })
      },
      close(): void {
        socket.disconnect()
        emit({ t: Date.now(), kind: 'close', name: 'closed', data: '手动断开' })
        session = null
      },
    }

    const onAbort = (): void => failNow('abort', '已取消')
    hooks.signal?.addEventListener('abort', onAbort, { once: true })
  })
}
