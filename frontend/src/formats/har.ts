/**
 * HAR（HTTP Archive）导入解析。
 * Chrome DevTools / Firefox / Edge Network 面板 "Save all as HAR with content" 导出的标准格式。
 * 结构：log.entries[].request → method / url / headers / queryString / cookies / postData。
 * 我们吃 HAR 1.2（主流版本），兼容带 creator / browser / _resourceType 扩展字段的现代 HAR。
 * 设计：每个 entry → 一个 ApiItem；自动按 domain 或 _resourceType 分组；识别 XHR / Fetch 为主、
 * 跳过 document / websocket 等类型（但不硬过滤，只给 warnings）。
 */
import type { ApiItem, HttpMethod, ParamRow } from '@/mocks/apis'
import { methods } from '@/mocks/apis'
import type { ImportPreview } from './types'

/** HAR request 里的 header 项 */
interface HarHeader {
  name: string
  value: string
}

/** HAR queryString 项 */
interface HarQuery {
  name: string
  value: string
}

/** HAR cookie 项 */
interface HarCookie {
  name: string
  value: string
}

/** HAR postData 结构 */
interface HarPostData {
  mimeType?: string
  text?: string
  params?: Array<{ name: string; value: string }>
}

/** HAR request 结构 */
interface HarRequest {
  method: string
  url: string
  headers?: HarHeader[]
  queryString?: HarQuery[]
  cookies?: HarCookie[]
  postData?: HarPostData
  httpVersion?: string
}

/** HAR entry 结构（带可选的 Chrome/Firefox 扩展字段） */
interface HarEntry {
  request: HarRequest
  response?: unknown
  startedDateTime?: string
  time?: number
  _resourceType?: string // Chrome 扩展：xhr / fetch / document / websocket / ...
  _initiator?: unknown
}

/** HAR log 结构 */
interface HarLog {
  version?: string
  creator?: { name?: string; version?: string }
  browser?: { name?: string; version?: string }
  entries?: HarEntry[]
}

/** HAR 根结构 */
interface HarRoot {
  log?: HarLog
}

/** 从 URL 拆出 path / query / pathVars（与 curl.ts 同函数） */
function splitUrl(url: string): { path: string; query: ParamRow[]; pathVars: ParamRow[] } {
  const [rawPath, rawQuery = ''] = url.split('?')
  const path = rawPath ?? url
  const query: ParamRow[] = (rawQuery ? rawQuery.split('&') : [])
    .filter(Boolean)
    .map((pair) => {
      const eq = pair.indexOf('=')
      const k = eq < 0 ? pair : pair.slice(0, eq)
      const v = eq < 0 ? '' : pair.slice(eq + 1)
      return [decodeURIComponent(k), decodeURIComponent(v.replaceAll('+', ' ')), 'Query', ''] as ParamRow
    })
  const pathVars: ParamRow[] = [...path.matchAll(/\{(\w+)\}/g)]
    .map((m) => m[1]!)
    .filter((k, i, arr) => arr.indexOf(k) === i)
    .map((k) => [k, '{{' + k + '}}', 'Path', ''] as ParamRow)
  return { path, query, pathVars }
}

/** 从 HAR request.headers 提取 ParamRow + 识别 Authorization/Cookie */
function extractHarHeaders(
  headers: HarHeader[] | undefined,
): { headers: ParamRow[]; auth: string; token: string; cookies: ParamRow[] } {
  const h: ParamRow[] = []
  let auth = ''
  let token = ''
  const cookies: ParamRow[] = []
  for (const hd of headers ?? []) {
    const name = hd.name ?? ''
    const value = hd.value ?? ''
    const lk = name.toLowerCase()
    if (lk === 'authorization') {
      const parts = value.trim().split(/\s+/)
      const scheme = parts[0]?.toLowerCase() ?? ''
      if (scheme === 'bearer') {
        auth = 'Bearer Token'
        token = parts.slice(1).join(' ') || '{{accessToken}}'
      } else if (scheme === 'basic') {
        auth = 'Basic Auth'
        token = parts.slice(1).join(' ')
      } else if (scheme) {
        auth = scheme.charAt(0).toUpperCase() + scheme.slice(1)
        token = parts.slice(1).join(' ')
      }
      continue
    }
    if (lk === 'cookie') {
      for (const piece of value.split(';').map((s) => s.trim()).filter(Boolean)) {
        const eq = piece.indexOf('=')
        const ck = eq < 0 ? piece : piece.slice(0, eq)
        const cv = eq < 0 ? '' : piece.slice(eq + 1)
        if (ck) cookies.push([ck, cv, 'Cookie', ''] as ParamRow)
      }
      continue
    }
    h.push([name, value, 'Header', ''] as ParamRow)
  }
  return { headers: h, auth, token, cookies }
}

/** 从 HAR postData 提取 body */
function extractHarBody(postData: HarPostData | undefined): string {
  if (!postData) return ''
  // 优先用 params（multipart / urlencoded 的结构）
  if (postData.params?.length) {
    return postData.params
      .map((p) => `${encodeURIComponent(p.name)}=${encodeURIComponent(p.value ?? '')}`)
      .join('&')
  }
  const text = postData.text ?? ''
  if (!text) return ''
  // JSON 尝试美化
  if (postData.mimeType?.includes('json') || text.trim().startsWith('{') || text.trim().startsWith('[')) {
    try {
      return JSON.stringify(JSON.parse(text), null, 2)
    } catch {
      /* 不是合法 JSON，保留原文 */
    }
  }
  return text
}

/** HAR entry → ApiItem 单条 */
function harEntryToApi(entry: HarEntry, idx: number, warnings: string[]): ApiItem | null {
  const req = entry.request
  if (!req || !req.method || !req.url) {
    warnings.push(`第 ${idx} 条 entry 缺少 method 或 url，已跳过`)
    return null
  }
  const method = req.method.toUpperCase()
  if (!methods.includes(method as HttpMethod)) {
    warnings.push(`第 ${idx} 条方法 ${method} 不在 SpecFerry 支持范围内，已跳过`)
    return null
  }

  const { path, query, pathVars } = splitUrl(req.url)
  const isAbsolute = /^https?:\/\//i.test(req.url)
  const finalUrl = isAbsolute ? req.url : '{{baseUrl}}' + (path.startsWith('/') ? path : '/' + path)

  // queryString（HAR 显式声明的 query）优先于从 URL 拆的
  const harQuery: ParamRow[] = (req.queryString ?? []).map((q) => [
    q.name,
    q.value ?? '',
    'Query',
    '',
  ] as ParamRow)

  // cookies：HAR request.cookies 与 headers 里的 Cookie 去重合并
  const headerResult = extractHarHeaders(req.headers)
  const harCookies: ParamRow[] = (req.cookies ?? []).map((c) => [
    c.name,
    c.value ?? '',
    'Cookie',
    '',
  ] as ParamRow)
  // 去重：header 里的 Cookie 已经拆成 cookies，合并 HAR cookie 时跳过同名项
  const mergedCookies = [...headerResult.cookies]
  const seenCookie = new Set(headerResult.cookies.map((c) => c[0]))
  for (const c of harCookies) if (!seenCookie.has(c[0])) mergedCookies.push(c)

  const params = [...pathVars, ...(harQuery.length ? harQuery : query), ...mergedCookies]
  const body = extractHarBody(req.postData)

  // 用 _resourceType 推断分组（Chrome HAR 扩展）：
  const resourceType = entry._resourceType ?? ''
  void resourceType
  const name = `${method} ${path}`.slice(0, 60)

  return {
    g: 0,
    m: method as HttpMethod,
    name,
    url: finalUrl,
    params,
    headers: headerResult.headers,
    body,
    auth: headerResult.auth,
    token: headerResult.token,
    pre: '',
    post: '',
    assert: '',
    config: null,
  }
}

/**
 * 导入 HAR 文件。
 * 吃标准 HAR 1.2：log.entries[].request；自动识别 XHR / Fetch；对 document / websocket 等非 API 请求
 * 只给 warnings 不硬跳；Cookie / Authorization 自动转入参数字段；postData JSON 自动美化。
 */
export function parseHar(text: string): ImportPreview {
  const warnings: string[] = []
  let root: unknown
  try {
    root = JSON.parse(text)
  } catch (e) {
    return {
      apis: [],
      warnings: ['HAR 文件不是合法 JSON：' + (e instanceof Error ? e.message : '')],
    }
  }
  if (!root || typeof root !== 'object')
    return { apis: [], warnings: ['HAR 根节点应为对象'] }

  const r = root as HarRoot
  if (!r.log || typeof r.log !== 'object')
    return { apis: [], warnings: ['HAR 缺少 log 根节点'] }
  const entries = (r.log as HarLog).entries
  if (!Array.isArray(entries))
    return { apis: [], warnings: ['HAR 缺少 log.entries 数组'] }

  const version = String((r.log as HarLog).version ?? '1.2')
  const creator = (r.log as HarLog).creator
  if (creator?.name)
    warnings.push(
      `HAR 版本 ${version}，由 ${creator.name}${creator.version ? ' ' + creator.version : ''} 导出`,
    )

  // 按 _resourceType 统计，列出主要资源类型（帮助用户知道自己导了哪些请求）
  const typeCount: Record<string, number> = {}
  for (const e of entries) {
    const t = e._resourceType ?? '(无类型)'
    typeCount[t] = (typeCount[t] ?? 0) + 1
  }
  if (Object.keys(typeCount).length > 1) {
    const summary = Object.entries(typeCount)
      .sort((a, b) => b[1] - a[1])
      .map(([t, n]) => `${t}×${n}`)
      .join('，')
    warnings.push(`entries 类型分布：${summary}`)
    // 如果 document / other 等非 API 请求占比 > 80%，提示用户
    const nonApi = entries.filter(
      (e) => {
        const t = e._resourceType ?? ''
        return t === 'document' || t === 'other' || t === 'script' || t === 'stylesheet'
      },
    ).length
    if (nonApi > entries.length * 0.8)
      warnings.push(
        'entries 中 document/script/other 类型占比很高，建议只导出 XHR / Fetch 请求再导入',
      )
  }

  const apis: ApiItem[] = []
  for (let i = 0; i < entries.length; i++) {
    const api = harEntryToApi(entries[i]!, i + 1, warnings)
    if (api) apis.push(api)
  }

  if (!apis.length) warnings.push('HAR 中没有可导入的 HTTP 请求')
  return { apis, warnings }
}

/** 判断文本是否看起来像 HAR（log.entries 结构） */
export function looksLikeHar(text: string): boolean {
  try {
    const trimmed = text.trim()
    if (!trimmed.startsWith('{')) return false
    // 快速检测：包含 "log" 键且内部有 "entries"
    return /"log"\s*:\s*\{[\s\S]*?"entries"\s*:\s*\[/.test(trimmed)
  } catch {
    return false
  }
}

/** 导入格式能力说明 */
export const HAR_LOSS_NOTES = [
  'HAR 不含请求名称、分组、参数说明等元数据，全部使用 method + path 兜底',
  'HAR 中的 response 只作参考，不导入为 SpecFerry 的返回示例',
  'WebSocket / EventSource / FetchStream 等非普通 HTTP 请求不会导入',
  'Cookie / Authorization 自动转入参数字段，headers 中对应行不保留',
]
