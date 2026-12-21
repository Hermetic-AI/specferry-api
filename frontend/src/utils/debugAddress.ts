import type { ParamRow } from '@/mocks/apis'
import { contractPath } from './onlineEdit'

export function debugAddress(input: string) {
  const raw = input.trim()
  if (!/^https?:\/\//i.test(raw) || /[\\\s]/.test(raw)) return
  try {
    const url = new URL(raw)
    if (url.username || url.password) return
    // 不让 URL 构造器把路径占位符编码为 %7B…%7D。
    const base = raw.split(/[?#]/, 1)[0]!
    const endpoint = /^https?:\/\/[^/]+$/i.test(base) ? base + '/' : base
    const path = contractPath(endpoint) || (url.pathname === '/' ? '/' : '')
    if (!path) return
    const query: ParamRow[] = Array.from(
      url.searchParams,
      ([key, value]) => [key, value, 'Query', ''] as ParamRow,
    )
    return { origin: url.origin, path, endpoint, query }
  } catch {
    return
  }
}
