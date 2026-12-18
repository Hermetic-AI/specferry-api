/**
 * MCP/A2A 共用的 HTTP 传输抽象（F08）。
 * - 浏览器 / 开发代理：fetch（受 CORS 限制）
 * - 桌面本地 Agent：native.ts 的 createNativeTransport（主进程 Node http(s)，不受 CORS 限制）
 * 协议层（JSON-RPC 初始化 / 工具调用 / 消息发送）只依赖 ExecHttpTransport，
 * 两侧错误文案明确区分：浏览器提示 CORS / 改用本地 Agent；Agent 提示具体网络/协议错误。
 */
import type {
  ExecHttpTransport,
  ExecPhase,
  ExecTransportRequest,
  ExecTransportResponse,
} from './types'
import { ExecTransportError } from './types'
import { ProxyError, proxyErrorMessage } from './proxy'
import { SseFrameParser } from './sse'

/** 浏览器/开发代理传输：fetch（自动处理请求专属 SSE 响应的匹配帧） */
export function createFetchTransport(): ExecHttpTransport {
  return async (t: ExecTransportRequest): Promise<ExecTransportResponse> => {
    const headers = new Headers()
    for (const [k, v] of t.headers) headers.set(k, v)
    const res = await fetch(t.url, {
      method: t.method,
      headers,
      body: t.body,
      signal: t.signal,
      credentials: 'omit',
      redirect: t.followRedirects === false ? 'manual' : 'follow',
    })
    const proxyErr = await proxyErrorMessage(res)
    if (proxyErr) throw new ProxyError(proxyErr)
    const headerRows: [string, string][] = [...res.headers.entries()]
    const contentType = (res.headers.get('content-type') ?? '').toLowerCase()
    let text = ''
    if (contentType.includes('text/event-stream') && res.body && t.pickSseFrame) {
      const pick = t.pickSseFrame
      const parser = new SseFrameParser((f) => {
        const matched = pick(f.data)
        if (matched !== null && matched !== undefined) text = matched
      })
      const dec = new TextDecoder()
      const reader = res.body.getReader()
      for (;;) {
        const { done, value } = await reader.read()
        if (done) break
        parser.feed(dec.decode(value, { stream: true }))
        if (text) {
          void reader.cancel().catch(() => {})
          break
        }
      }
      if (!text) {
        parser.feed(dec.decode())
        parser.end()
      }
    } else {
      text = await res.text()
    }
    return {
      status: res.status,
      statusText: res.statusText,
      headers: headerRows,
      text,
      finalUrl: res.url || undefined,
    }
  }
}

/** 从 MCP/A2A 传输层异常归一失败结果（区分浏览器 CORS 与本地 Agent 具体错误） */
export function transportFailure(
  err: unknown,
  ctx: { protocol: 'mcp' | 'a2a'; cancelled: boolean },
): { phase: ExecPhase; message: string } {
  if (ctx.cancelled) return { phase: 'abort', message: '已取消' }
  if (err instanceof ExecTransportError) return { phase: err.phase, message: err.message }
  if (err instanceof ProxyError) return { phase: 'connect', message: err.message }
  if (err instanceof TypeError) {
    return {
      phase: 'cors',
      message:
        ctx.protocol === 'mcp'
          ? '无法连接 MCP 服务：目标未允许跨域（CORS）或主机不可达（此分段浏览器不可测）。' +
            'stdio 传输与本机进程需本地 Agent（桌面端原生网络通道）。'
          : '无法访问 A2A 服务：目标未允许跨域（CORS）或主机不可达（此分段浏览器不可测）。' +
            'Card 签名校验与内网直连需本地 Agent（桌面端原生网络通道）。',
    }
  }
  return { phase: 'network', message: err instanceof Error ? err.message : String(err) }
}
