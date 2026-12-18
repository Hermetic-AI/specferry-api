/**
 * WebSocket 执行器（docs/02 §2.2）。
 * - 事件时间线：连接中 → 已连接（101）→ 发送消息 → 收消息 → 关闭/错误，全部产出 ExecEvent。
 * - URL 必须是 ws:// 或 wss://（否则协议错误）；HTTPS 页面连 ws:// 属混合内容会被浏览器拦截，文案注明。
 * - execute() 在建连成功（onopen）即返回结果并附会话句柄；后续收发帧继续经 hooks.onFrame 推送。
 * - 浏览器限制：无法观察握手报文/子协议协商细节，只能观察完整消息（不声称可见 TCP 分片）。
 */
import type { ExecEvent, ExecHooks, ExecRequest, ExecResult, WsSession } from './types'

export async function execWs(req: ExecRequest, hooks: ExecHooks = {}): Promise<ExecResult> {
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    hooks.onFrame?.(e)
  }
  const t0 = performance.now()
  const timing = (): ExecResult['timing'] => ({
    total: Math.round(performance.now() - t0),
    dns: null,
    tcp: null,
    tls: null,
    wait: null,
    download: null,
  })

  const fail = (error: ExecResult['error'], status?: number): ExecResult => {
    emit({ t: Date.now(), kind: 'error', data: error?.message })
    return { ok: false, status, statusText: '', headers: [], timing: timing(), events, error }
  }

  // URL 协议校验：仅 ws:// 与 wss://（docs/02：混合内容限制在 UI 明示）
  let target: URL
  try {
    target = new URL(req.url)
  } catch {
    return fail({ phase: 'protocol', message: 'WebSocket 地址无效：' + req.url })
  }
  if (target.protocol !== 'ws:' && target.protocol !== 'wss:')
    return fail({
      phase: 'protocol',
      message: `WebSocket 地址必须以 ws:// 或 wss:// 开头（当前 ${target.protocol}//）。HTTPS 页面无法连接 ws://（混合内容限制），请使用 wss://`,
    })

  emit({ t: Date.now(), kind: 'status', data: 0, name: 'connecting' })

  return new Promise<ExecResult>((resolve) => {
    let ws: WebSocket
    let settled = false
    let session: WsSession | null = null
    try {
      ws = new WebSocket(req.url)
    } catch {
      resolve(fail({ phase: 'protocol', message: 'WebSocket 地址无效：' + req.url }))
      return
    }

    const onAbort = (): void => {
      try {
        ws.close()
      } catch {
        /* 已关闭 */
      }
    }
    hooks.signal?.addEventListener('abort', onAbort)

    const settle = (r: ExecResult): void => {
      if (settled) return
      settled = true
      hooks.signal?.removeEventListener('abort', onAbort)
      resolve(r)
    }

    ws.onopen = (): void => {
      emit({ t: Date.now(), kind: 'status', data: 101, name: 'Switching Protocols' })
      session = {
        send: (text) => {
          if (ws.readyState !== WebSocket.OPEN) return
          ws.send(text)
          emit({ t: Date.now(), kind: 'message', name: 'send', data: clip(text) })
        },
        close: () => {
          try {
            ws.close()
          } catch {
            /* 已关闭 */
          }
        },
      }
      // 握手成功即返回；后续消息继续经 onFrame 推进 UI
      settle({
        ok: true,
        status: 101,
        statusText: 'Switching Protocols',
        headers: [],
        body: '',
        bodySize: 0,
        timing: timing(),
        events,
        session,
      })
      // 首条消息（编辑区草稿）建连后自动发送
      const first = req.body?.trim()
      if (first) session.send(first)
    }

    ws.onmessage = (e): void => {
      const text = typeof e.data === 'string' ? e.data : `[二进制帧 ${(e.data as Blob).size} 字节]`
      emit({ t: Date.now(), kind: 'message', name: 'recv', data: clip(text) })
    }

    ws.onclose = (e): void => {
      emit({
        t: Date.now(),
        kind: 'close',
        name: 'closed',
        data: `连接关闭 · ${e.code}${e.reason ? ' · ' + e.reason : ''}`,
      })
      session = null
      settle({
        ok: false,
        status: 0,
        statusText: '',
        headers: [],
        timing: timing(),
        events,
        // 建连期间被取消：标注阶段；已建连后的关闭在 open 分支已结算，此处结果被丢弃
        error: hooks.signal?.aborted ? { phase: 'abort', message: '已取消' } : undefined,
      })
    }

    ws.onerror = (): void => {
      // 浏览器不暴露失败细节（DNS/TLS/CORS 不可测）；建连前失败按网络错误归因
      if (!settled)
        settle(
          fail(
            {
              phase: 'network',
              message:
                'WebSocket 连接失败。检查目标是否可达、证书是否有效；HTTPS 页面只能连接 wss://（ws:// 会被混合内容策略拦截）。' +
                '本机/内网服务请改用本地 Agent（桌面壳）或模拟执行。',
            },
            0,
          ),
        )
    }
  })
}

/** 时间线单行截断（超长消息不影响渲染） */
function clip(text: string, max = 240): string {
  return text.length > max ? text.slice(0, max) + '…' : text
}
