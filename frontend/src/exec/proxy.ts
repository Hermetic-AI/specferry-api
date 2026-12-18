/**
 * 开发态调试代理（对应 vite.config.ts 的 specferry-dev-proxy 中间件）。
 * - 浏览器直连目标接口会被 CORS 拦截；开发服务器同源提供 /__dev-proxy?url=...，
 *   在 Node 侧转发请求并流式回传响应，仅开发环境可用。
 * - 仅改写绝对 http(s) URL；相对地址本来就是同源请求，保持原样。
 */
export const DEV_PROXY_PATH = '/__dev-proxy'

export function toDevProxyUrl(target: string): string {
  if (!/^https?:\/\//i.test(target)) return target
  return `${DEV_PROXY_PATH}?url=${encodeURIComponent(target)}`
}

/** 开发代理连接上游失败时返回的错误说明（非代理响应返回 null） */
export async function proxyErrorMessage(res: Response): Promise<string | null> {
  if (!res.headers.get('x-dev-proxy-error')) return null
  const text = (await res.text()).trim()
  return text || '开发代理无法连接目标服务'
}

/** 开发代理连接上游失败（与目标自身返回的 502 区分） */
export class ProxyError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ProxyError'
  }
}
