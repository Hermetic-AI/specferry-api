/**
 * Postman Collection v2.1 导出与导入（纯函数，双向）。
 * 导出：集合 → collection JSON；分组 → item folder；request 带 method / url / header / body。
 *       SSE / WS / MCP / A2A 非 HTTP 请求跳过并报告。
 * 导入：Collection v2.1 / v2.0 的 JSON → 接口列表；递归遍历 item（folder / request / 嵌套）、
 *       从 {{var}} / :var 路径识别 Path 参数、request.auth 转认证字段。
 *       Postman 环境变量 / Global Variables 不在 collection 文件里（那是单独的 env JSON），
 *       导入时 {{baseUrl}} 原样保留由用户后续配置。
 */
import { groups } from '@/mocks/apis'
import type { ApiItem, AuthConfig, BodyFieldRow, BodyType, HttpMethod, ParamRow } from '@/mocks/apis'
import { methods } from '@/mocks/apis'
import type { Environment } from '@/mocks/project'
import { isPlaceholderSecretValue, SECRET_MASK } from '@/vars/mask'
import { displayUrl, sensitiveVariableKeys } from '@/vars/sanitize'
import type { ConversionResult, ImportPreview } from './types'

/* ================================================================== */
/* 导出                                                                */
/* ================================================================== */

/** Postman 可承载的方法（含 HEAD / OPTIONS；SSE 在 v2.1 无标准表达，跳过） */
const POSTMAN_METHODS: ApiItem['m'][] = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS']

/** 导出单接口请求体（json / text / xml / form-urlencoded / multipart / graphql / binary） */
function toPmBody(
  x: ApiItem,
  warnings: string[],
  counters: { files: number; disabled: number },
): Record<string, unknown> | undefined {
  const type: BodyType = x.bodyType ?? (x.body?.trim() ? 'json' : 'none')
  if (type === 'none') return undefined
  if (type === 'form-urlencoded') {
    const rows = x.bodyFields ?? []
    if (!rows.length) return undefined
    return {
      mode: 'urlencoded',
      urlencoded: rows.map(([name, value, , note, off]) => ({
        key: name,
        value,
        description: note || undefined,
        disabled: off ? true : undefined,
      })),
    }
  }
  if (type === 'multipart') {
    const rows = x.bodyFields ?? []
    if (!rows.length) return undefined
    return {
      mode: 'formdata',
      formdata: rows.map(([name, value, kind, note, off]) => {
        if (kind === 'file') {
          counters.files++
          return {
            key: name,
            type: 'file',
            src: [],
            description: note || undefined,
            disabled: off ? true : undefined,
          }
        }
        return {
          key: name,
          value,
          type: 'text',
          description: note || undefined,
          disabled: off ? true : undefined,
        }
      }),
    }
  }
  if (type === 'binary') {
    counters.files++
    return { mode: 'file', file: { src: '' } }
  }
  if (type === 'graphql') {
    return {
      mode: 'graphql',
      graphql: {
        query: x.graphqlQuery ?? '',
        variables: x.graphqlVars && x.graphqlVars.trim() ? x.graphqlVars : '{}',
      },
    }
  }
  // json / text / xml → raw
  if (!x.body?.trim()) return undefined
  const lang = type === 'json' ? 'json' : type === 'xml' ? 'xml' : 'text'
  return { mode: 'raw', raw: x.body, options: { raw: { language: lang } } }
}

/** 导出单接口认证（继承集合不写 request.auth，由用户集合级配置决定；无需认证显式写 noauth） */
function toPmAuth(x: ApiItem): Record<string, unknown> | undefined {
  switch (x.auth) {
    case '无需认证':
      return { type: 'noauth' }
    case 'Bearer Token':
      return {
        type: 'bearer',
        bearer: [{ key: 'token', value: x.token || '<bearer-token>', type: 'string' }],
      }
    case 'Basic Auth': {
      const cfg = x.authConfig ?? {}
      return {
        type: 'basic',
        basic: [
          { key: 'username', value: cfg.username ?? '', type: 'string' },
          { key: 'password', value: cfg.password ?? '', type: 'string' },
        ],
      }
    }
    case 'API Key': {
      const cfg = x.authConfig ?? {}
      return {
        type: 'apikey',
        apikey: [
          { key: 'key', value: cfg.apiKeyName ?? '', type: 'string' },
          { key: 'value', value: cfg.apiKeyValue ?? '', type: 'string' },
          { key: 'in', value: cfg.apiKeyIn === 'query' ? 'query' : 'header', type: 'string' },
        ],
      }
    }
    default:
      // 继承集合：不导出 request.auth
      return undefined
  }
}

/** Postman query 参数项 */
interface PmQuery {
  key: string
  value: string
  description?: string
  disabled?: boolean
}

/** Postman URL 结构（{{baseUrl}} 作为 host 变量段） */
function toPmUrl(x: ApiItem): Record<string, unknown> {
  const raw = x.url
  const withoutHost = x.url.replace(/^\{\{baseUrl\}\}/, '')
  const path = withoutHost
    .split('/')
    .filter(Boolean)
    .map((seg) => seg.replace(/^\{(\w+)\}$/, ':$1')) // OpenAPI 风格 {var} → Postman :var
  const query: PmQuery[] = x.params
    .filter((r) => !r[4] && r[0] && r[2] === 'Query')
    .map(([name, value, , note]) => ({ key: name, value, description: note || undefined }))
  return {
    raw: raw + (query.length ? '?' + query.map((q) => `${q.key}=${q.value}`).join('&') : ''),
    host: ['{{baseUrl}}'],
    path,
    query: query.length ? query : undefined,
    variable: x.params
      .filter((r) => !r[4] && r[0] && r[2] === 'Path')
      .map(([name, value, , note]) => ({ key: name, value, description: note || undefined })),
  }
}

/** 导出集合为 Postman Collection v2.1（JSON 文本 + 结构化对象） */
export function exportPostman(
  apis: ApiItem[],
  opts: { title?: string; baseUrl?: string } = {},
): ConversionResult {
  const warnings: string[] = []
  const skipped: string[] = []
  let disabledRows = 0
  let hasBearer = false
  const counters = { files: 0, disabled: 0 }

  /** 分组 → folder item */
  const folders: Record<string, unknown>[] = []
  for (let g = 0; g < groups.length; g++) {
    const inGroup = apis.filter((x) => x.g === g)
    if (!inGroup.length) continue
    const items: Record<string, unknown>[] = []
    for (const x of inGroup) {
      if (!POSTMAN_METHODS.includes(x.m)) {
        skipped.push(`${x.m} · ${x.name}（${x.url}）`)
        continue
      }
      if (x.auth === 'Bearer Token' || x.auth === '继承集合') hasBearer = true
      disabledRows += [...x.params, ...x.headers, ...(x.bodyFields ?? [])].filter((r) => r[4]).length
      const body = toPmBody(x, warnings, counters)
      const auth = toPmAuth(x)
      items.push({
        name: x.name,
        request: {
          method: x.m,
          header: x.headers
            .filter((r) => !r[4] && r[0])
            .map(([name, value, , note]) => ({ key: name, value, description: note || undefined })),
          url: toPmUrl(x),
          description: x.description || undefined,
          auth,
          body,
        },
        response: [],
      })
    }
    if (items.length) folders.push({ name: groups[g] ?? '未分组', item: items })
  }

  if (skipped.length)
    warnings.push(
      `Postman Collection 不承载 SSE/WS/MCP/A2A 语义：${skipped.length} 个接口被跳过，详见损失清单`,
    )
  if (disabledRows) warnings.push(`${disabledRows} 行被禁用的参数/请求头/表单字段未生效或按禁用导出`)
  if (counters.files) warnings.push(`${counters.files} 个文件字段仅导出占位（不包含本机路径或文件内容），导入后需重新选择文件`)
  if (hasBearer)
    warnings.push('Bearer Token 认证导出为 token 变量提示，token 本体不导出为可用凭据')
  warnings.push('前后脚本、断言、Mock 配置不在 Postman 导出范围内')

  const collection: Record<string, unknown> = {
    info: {
      _postman_id: crypto.randomUUID?.() ?? String(Date.now()),
      name: opts.title ?? 'SpecFerry 集合',
      schema: 'https://schema.getpostman.com/json/collection/v2.1.0/collection.json',
      description: [
        '由 SpecFerry 导出。',
        opts.baseUrl ? `默认环境：${opts.baseUrl}（对应 {{baseUrl}} 变量）。` : '',
      ]
        .filter(Boolean)
        .join(' '),
    },
    item: folders,
    auth: hasBearer
      ? { type: 'bearer', bearer: [{ key: 'token', value: '<bearer-token>', type: 'string' }] }
      : undefined,
  }
  const clean = JSON.parse(JSON.stringify(collection)) as Record<string, unknown>
  return { text: JSON.stringify(clean, null, 2), data: clean, warnings, skipped }
}

/* ================================================================== */
/* 导入                                                                */
/* ================================================================== */

/** Postman header 项 */
interface PmHeader {
  key?: string
  value?: string
  disabled?: boolean
  description?: string
}

/** Postman URL 结构（两种形态：纯字符串 或 对象 { raw, host[], path[], query[] }） */
type PmUrl =
  | string
  | {
      raw?: string
      host?: string[]
      path?: string[]
      query?: Array<{ key?: string; value?: string; disabled?: boolean }>
      variable?: Array<{ key?: string; value?: string }>
    }

/** Postman body 结构 */
interface PmBody {
  mode?: 'raw' | 'urlencoded' | 'formdata' | 'graphql' | 'file'
  raw?: string
  urlencoded?: Array<{
    key?: string
    value?: string
    disabled?: boolean
    type?: string
    description?: string
  }>
  formdata?: Array<{
    key?: string
    value?: string
    src?: string | string[]
    type?: 'file' | 'text'
    disabled?: boolean
    description?: string
  }>
  graphql?: unknown
  file?: { src?: string; contentType?: string }
  options?: { raw?: { language?: string } }
}

/** Postman request 对象 */
interface PmRequest {
  method?: string
  url?: PmUrl
  header?: PmHeader[] | string
  body?: PmBody
  auth?: PmAuth
  description?: string
}

/** Postman auth 结构 */
interface PmAuth {
  type?: 'apikey' | 'awsv4' | 'basic' | 'bearer' | 'digest' | 'edgegrid' | 'hawk' | 'noauth' | 'oauth1' | 'oauth2'
  apikey?: Array<{ key: string; value: string }>
  basic?: Array<{ key: string; value: string }>
  bearer?: Array<{ key: string; value: string }>
}

/** Postman item（folder 或 request） */
interface PmItem {
  name?: string
  item?: PmItem[] // folder
  request?: PmRequest // request
  variable?: unknown[]
  event?: unknown[] // 脚本（不导入）
  response?: unknown[]
}

/**
 * 递归遍历 Postman item 树，收集所有 request item。
 * folder → 归入当前分组；request → 转 ApiItem；嵌套 folder 用 "/" 拼成分组路径。
 */
function walkPostmanItems(
  items: PmItem[] | undefined,
  groupPath: string[],
  allApis: ApiItem[],
  warnings: string[],
): void {
  if (!items?.length) return
  for (const item of items) {
    const childPath = [...groupPath, item.name ?? '未命名']
    if (item.item?.length) {
      // folder：递归
      walkPostmanItems(item.item, childPath, allApis, warnings)
    } else if (item.request) {
      const api = postmanItemToApi(item, groupPath, warnings)
      if (api) allApis.push(api)
    }
  }
}

/** 根据 folder 路径确定 SpecFerry 分组下标与子目录路径（不认识的 folder 归入第 0 组） */
function resolveGroupPath(groupPath: string[]): { g: number; folder: string } {
  const gi = groupPath.findIndex((seg) => groups.includes(seg.trim()))
  if (gi >= 0) {
    const folder = groupPath
      .filter((_, i) => i !== gi)
      .map((s) => s.trim())
      .filter(Boolean)
      .join('/')
    return { g: groups.indexOf(groupPath[gi]!.trim()), folder }
  }
  const folder = groupPath
    .map((s) => s.trim())
    .filter(Boolean)
    .join('/')
  return { g: 0, folder }
}

/** URL 路径占位符归一：`:id` / `{id}` → `{{id}}`（只处理路径部分，不碰查询串与协议） */
function convertPathPlaceholders(u: string): string {
  const schemeIdx = u.indexOf('://')
  const searchFrom = schemeIdx >= 0 ? schemeIdx + 3 : 0
  const hostEnd = schemeIdx >= 0 ? u.indexOf('/', searchFrom) : 0
  const head = hostEnd >= 0 ? u.slice(0, hostEnd) : u
  const rest = hostEnd >= 0 ? u.slice(hostEnd) : ''
  const qIdx = rest.indexOf('?')
  const pathPart = qIdx >= 0 ? rest.slice(0, qIdx) : rest
  const tail = qIdx >= 0 ? rest.slice(qIdx) : ''
  const fixed = pathPart
    .replace(/:([A-Za-z_]\w*)/g, '{{$1}}')
    .replace(/(^|[^{])\{([A-Za-z_]\w*)\}(?!\})/g, '$1{{$2}}')
  return head + fixed + tail
}

/**
 * 把 Postman 的 URL 两种形态统一成：{ urlStr, pathVars, query, cookies }。
 * - URL 对象：host[].join(".") + "/" + path[].join("/") → path；query[] → ParamRow
 * - URL 字符串：按 "?" 分拆 → path / query；支持 :var 与 {{var}} 写法
 */
function normalizePostmanUrl(url: PmUrl | undefined): {
  urlStr: string
  query: ParamRow[]
  pathVars: ParamRow[]
} {
  let urlStr = ''
  const query: ParamRow[] = []
  const pathVars: ParamRow[] = []

  if (!url) return { urlStr: '', query, pathVars }

  if (typeof url === 'string') {
    urlStr = url
  } else if (url && typeof url === 'object') {
    const host = (url.host ?? []).filter(Boolean).join('.')
    const path = (url.path ?? []).filter(Boolean).join('/')
    urlStr = url.raw || (host + (path ? '/' + path : ''))
    // query 对象形式（禁用行保留并标记 off）
    for (const q of url.query ?? []) {
      if (!q) continue
      const key = q.key ?? ''
      if (!key) continue
      query.push([key, q.value ?? '', 'Query', '', q.disabled ? true : undefined] as ParamRow)
    }
    // variable 对象形式（Postman 路径变量）
    for (const v of url.variable ?? []) {
      if (!v) continue
      const key = v.key ?? ''
      if (!key) continue
      pathVars.push([key, v.value ?? '{{' + key + '}}', 'Path', ''] as ParamRow)
    }
  }

  // 路径参数识别：:var → {{var}}，{var} → {{var}}
  const pathMatch = urlStr.match(/^https?:\/\/[^/]+(\/[^?]*)?/)
  const pathOnly = pathMatch?.[1] ?? '/'
  for (const m of pathOnly.matchAll(/:(\w+)/g)) {
    if (!pathVars.some((p) => p[0] === m[1]))
      pathVars.push([m[1]!, '{{' + m[1] + '}}', 'Path', ''] as ParamRow)
  }
  for (const m of pathOnly.matchAll(/\{\{(\w+)\}\}/g)) {
    if (!pathVars.some((p) => p[0] === m[1]))
      pathVars.push([m[1]!, '{{' + m[1] + '}}', 'Path', ''] as ParamRow)
  }

  // 从 URL 字符串里拆 query（如果 URL 是纯字符串且还没解析）
  if (typeof url === 'string' || !(url && typeof url === 'object' && (url.query?.length || url.variable?.length))) {
    const qIdx = urlStr.indexOf('?')
    if (qIdx >= 0 && query.length === 0) {
      const qs = urlStr.slice(qIdx + 1)
      for (const pair of qs.split('&').filter(Boolean)) {
        const eq = pair.indexOf('=')
        const k = eq < 0 ? pair : pair.slice(0, eq)
        const v = eq < 0 ? '' : pair.slice(eq + 1)
        if (k)
          query.push([
            decodeURIComponent(k),
            decodeURIComponent(v.replaceAll('+', ' ')),
            'Query',
            '',
          ] as ParamRow)
      }
    }
  }

  return { urlStr, query, pathVars }
}

/** Postman request header → ParamRow（跳过 disabled；Authorization 单独处理） */
function normalizePostmanHeaders(
  header: PmHeader[] | string | undefined,
): { headers: ParamRow[]; auth: string; token: string; authConfig: AuthConfig; cookies: ParamRow[] } {
  const result: ParamRow[] = []
  let auth = ''
  let token = ''
  let authConfig: AuthConfig = {}
  const cookies: ParamRow[] = []

  if (typeof header === 'string') {
    // Postman v2.0 有时 header 是字符串
    for (const line of header.split('\n').filter(Boolean)) {
      const m = line.match(/^([^:]+):\s*(.*)$/)
      if (m) result.push([m[1]!.trim(), m[2]!.trim(), 'Header', ''] as ParamRow)
    }
    return { headers: result, auth, token, authConfig, cookies }
  }

  for (const h of header ?? []) {
    if (!h || h.disabled) continue
    const name = h.key ?? ''
    const value = h.value ?? ''
    if (!name) continue
    const lk = name.toLowerCase()

    if (lk === 'authorization') {
      const parts = value.trim().split(/\s+/)
      const scheme = parts[0]?.toLowerCase() ?? ''
      if (scheme === 'bearer') {
        auth = 'Bearer Token'
        token = parts.slice(1).join(' ') || '{{accessToken}}'
      } else if (scheme === 'basic') {
        auth = 'Basic Auth'
        const raw = parts.slice(1).join(' ')
        try {
          const decoded = atob(raw)
          const ci = decoded.indexOf(':')
          authConfig =
            ci >= 0
              ? { username: decoded.slice(0, ci), password: decoded.slice(ci + 1) }
              : { username: decoded, password: '' }
        } catch {
          /* 非法 base64：保留原头，交由用户重填 */
          result.push([name, value, 'Header', h.description ?? ''] as ParamRow)
          auth = ''
        }
      } else if (scheme) {
        // 未知认证方案保留为原始请求头，避免丢凭据
        result.push([name, value, 'Header', h.description ?? ''] as ParamRow)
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
    result.push([name, value, 'Header', h.description ?? ''] as ParamRow)
  }
  return { headers: result, auth, token, authConfig, cookies }
}

/** Postman request.auth → { auth, token, authConfig }（noauth 显式关闭认证；不支持方案列入 warnings） */
function normalizePostmanAuth(
  authObj: PmAuth | undefined,
  existingAuth: string,
  existingToken: string,
  existingConfig: AuthConfig,
  warnings: string[],
  requestName: string,
): { auth: string; token: string; authConfig: AuthConfig } {
  if (authObj?.type === 'noauth')
    return { auth: '无需认证', token: '', authConfig: {} }
  if (!authObj || existingAuth)
    return {
      auth: existingAuth || '无需认证',
      token: existingToken,
      authConfig: existingConfig,
    }
  switch (authObj.type) {
    case 'bearer': {
      const tokenPair = authObj.bearer?.find((p) => p.key === 'token')
      return {
        auth: 'Bearer Token',
        token: tokenPair?.value || '{{accessToken}}',
        authConfig: {},
      }
    }
    case 'basic': {
      const user = authObj.basic?.find((p) => p.key === 'username')?.value ?? ''
      const pass = authObj.basic?.find((p) => p.key === 'password')?.value ?? ''
      return { auth: 'Basic Auth', token: '', authConfig: { username: user, password: pass } }
    }
    case 'apikey': {
      const name = authObj.apikey?.find((p) => p.key === 'key')?.value ?? ''
      const value = authObj.apikey?.find((p) => p.key === 'value')?.value ?? ''
      const where = (authObj.apikey?.find((p) => p.key === 'in')?.value ?? 'header').toLowerCase()
      return {
        auth: 'API Key',
        token: '',
        authConfig: {
          apiKeyName: name,
          apiKeyValue: value,
          apiKeyIn: where === 'query' ? 'query' : 'header',
        },
      }
    }
    default: {
      warnings.push(
        `请求「${requestName}」的认证方案 ${authObj.type ?? '未知'} 暂不支持映射，已设为“无需认证”`,
      )
      return { auth: '无需认证', token: '', authConfig: {} }
    }
  }
}

/** Postman request.body → 结构化请求体（表单只进入 bodyFields，不再混入 URL 参数） */
function normalizePostmanBody(
  body: PmBody | undefined,
  requestName: string,
  warnings: string[],
): {
  bodyType: BodyType
  body: string
  bodyFields: BodyFieldRow[]
  graphqlQuery?: string
  graphqlVars?: string
} {
  if (!body) return { bodyType: 'none', body: '', bodyFields: [] }
  const mode = body.mode ?? 'raw'

  if (mode === 'raw') {
    const raw = body.raw ?? ''
    if (!raw.trim()) return { bodyType: 'none', body: '', bodyFields: [] }
    const lang = (body.options?.raw?.language ?? '').toLowerCase()
    const trimmed = raw.trim()
    if (lang === 'json' || trimmed.startsWith('{') || trimmed.startsWith('[')) {
      try {
        return {
          bodyType: 'json',
          body: JSON.stringify(JSON.parse(raw), null, 2),
          bodyFields: [],
        }
      } catch {
        return { bodyType: lang === 'json' ? 'json' : 'text', body: raw, bodyFields: [] }
      }
    }
    if (lang === 'xml' || trimmed.startsWith('<'))
      return { bodyType: 'xml', body: raw, bodyFields: [] }
    return { bodyType: 'text', body: raw, bodyFields: [] }
  }

  if (mode === 'urlencoded') {
    const rows: BodyFieldRow[] = []
    for (const p of body.urlencoded ?? []) {
      if (!p) continue
      const key = p.key ?? ''
      if (!key) continue
      rows.push([
        key,
        p.value ?? '',
        'text',
        p.description ?? '',
        p.disabled ? true : undefined,
      ])
    }
    return { bodyType: 'form-urlencoded', body: '', bodyFields: rows }
  }

  if (mode === 'formdata') {
    const rows: BodyFieldRow[] = []
    let fileRows = 0
    for (const p of body.formdata ?? []) {
      if (!p) continue
      const key = p.key ?? ''
      if (!key) continue
      if (p.type === 'file') {
        fileRows++
        rows.push([
          key,
          '',
          'file',
          p.description || '待重新选择文件',
          p.disabled ? true : undefined,
        ])
      } else {
        rows.push([
          key,
          p.value ?? '',
          'text',
          p.description ?? '',
          p.disabled ? true : undefined,
        ])
      }
    }
    if (fileRows)
      warnings.push(
        `请求「${requestName}」含 ${fileRows} 个文件字段：已保留字段与待重选提示，导入后需重新选择文件`,
      )
    return { bodyType: 'multipart', body: '', bodyFields: rows }
  }

  if (mode === 'graphql') {
    let query = ''
    let vars = '{}'
    const g = body.graphql
    if (typeof g === 'string') {
      query = g
    } else if (g && typeof g === 'object') {
      const go = g as { query?: unknown; variables?: unknown }
      query = typeof go.query === 'string' ? go.query : ''
      if (typeof go.variables === 'string') {
        vars = go.variables.trim() || '{}'
      } else if (go.variables && typeof go.variables === 'object') {
        try {
          vars = JSON.stringify(go.variables, null, 2)
        } catch {
          vars = '{}'
        }
      }
    }
    if (!query.trim()) {
      warnings.push(`请求「${requestName}」GraphQL 请求体缺少 query，已保留空查询`)
    }
    return { bodyType: 'graphql', body: '', bodyFields: [], graphqlQuery: query, graphqlVars: vars }
  }

  if (mode === 'file') {
    warnings.push(`请求「${requestName}」二进制文件正文无法随集合传递：已标记待重新选择文件`)
    return {
      bodyType: 'binary',
      body: '',
      bodyFields: [['file', '', 'file', '待重新选择文件']],
    }
  }

  warnings.push(`请求「${requestName}」的请求体类型 ${String(mode)} 暂不支持，已忽略正文`)
  return { bodyType: 'none', body: '', bodyFields: [] }
}

/** 单个 Postman request item → ApiItem */
function postmanItemToApi(
  item: PmItem,
  groupPath: string[],
  warnings: string[],
): ApiItem | null {
  const req = item.request
  if (!req || typeof req !== 'object') return null

  const methodRaw = String(req.method ?? 'GET').toUpperCase()
  // method 可能含数组或别的奇怪值
  if (!methods.includes(methodRaw as HttpMethod)) {
    warnings.push(`请求「${item.name}」方法 ${methodRaw} 不支持，已跳过`)
    return null
  }
  const method = methodRaw as HttpMethod

  const { urlStr, query, pathVars } = normalizePostmanUrl(req.url)
  if (!urlStr) {
    warnings.push(`请求「${item.name}」缺少 URL，已跳过`)
    return null
  }

  const isAbsolute = /^https?:\/\//i.test(urlStr)
  const withBase = isAbsolute ? urlStr : '{{baseUrl}}' + (urlStr.startsWith('/') ? urlStr : '/' + urlStr)
  const finalUrl = convertPathPlaceholders(withBase)
  if (!isAbsolute) warnings.push(`${item.name ?? '请求'} 使用相对地址，已加 {{baseUrl}} 前缀`)

  // headers / auth / cookies
  const {
    headers,
    auth: headerAuth,
    token: headerToken,
    authConfig: headerAuthConfig,
    cookies,
  } = normalizePostmanHeaders(req.header)
  const {
    auth: finalAuth,
    token: finalToken,
    authConfig: finalAuthConfig,
  } = normalizePostmanAuth(
    req.auth,
    headerAuth,
    headerToken,
    headerAuthConfig,
    warnings,
    item.name ?? '未命名',
  )

  // body
  const bodyInfo = normalizePostmanBody(req.body, item.name ?? '未命名', warnings)
  const { g, folder } = resolveGroupPath(groupPath)

  // params 汇总（pathVars → query（URL 解析 + Postman query 项，保留禁用行） → cookies）；
  // 表单值只进入 bodyFields，不再混入 URL / query
  const params: ParamRow[] = [
    ...pathVars,
    ...query.filter((q) => !pathVars.some((pv) => pv[0] === q[0])),
    ...cookies,
  ]

  return {
    g,
    folder,
    m: method,
    name: item.name ?? `${method} ${urlStr.slice(0, 40)}`,
    url: finalUrl,
    params,
    headers,
    body: bodyInfo.body,
    bodyType: bodyInfo.bodyType,
    bodyFields: bodyInfo.bodyFields,
    graphqlQuery: bodyInfo.graphqlQuery ?? '',
    graphqlVars: bodyInfo.graphqlVars ?? '{}',
    auth: finalAuth,
    token: finalToken,
    authConfig: finalAuthConfig,
    description: typeof req.description === 'string' ? req.description : '',
    pre: '',
    post: '',
    assert: '',
    config: null,
  }
}

/**
 * 导入 Postman Collection v2.x。
 * 递归遍历 item 树（folder → 嵌套 folder → request），每个 request → ApiItem。
 * 支持 v2.1 和 v2.0（结构兼容）。URL 字符串/对象、header 数组/字符串、
 * body raw/urlencoded/formdata、auth bearer/basic/apikey 均识别。
 */
export function parsePostman(text: string): ImportPreview {
  const warnings: string[] = []
  let root: unknown
  try {
    root = JSON.parse(text)
  } catch (e) {
    return {
      apis: [],
      warnings: ['Postman Collection 不是合法 JSON：' + (e instanceof Error ? e.message : '')],
    }
  }
  if (!root || typeof root !== 'object')
    return { apis: [], warnings: ['根节点应为对象'] }

  const r = root as { info?: Record<string, unknown>; item?: PmItem[] }
  const info = r.info
  const name = typeof info?.name === 'string' ? info.name : 'Postman Collection'
  const schemaUrl = String((info as Record<string, unknown>)?.schema ?? '')
  if (!r.item || !Array.isArray(r.item))
    return { apis: [], warnings: ['缺少 item 数组（Postman Collection v2.x 结构）'] }

  const versionMatch = schemaUrl.match(/v(\d+\.\d+)/)
  const version = versionMatch?.[1] ?? '2.x'
  warnings.push(`集合「${name}」v${version}，开始递归解析 ${r.item.length} 个顶层 item`)

  const apis: ApiItem[] = []
  walkPostmanItems(r.item, [], apis, warnings)

  // 去重键包含分组与目录：不同目录下的同名请求分别保留，不提前合并
  const seen = new Set<string>()
  const deduped: ApiItem[] = []
  for (const a of apis) {
    const key = `${a.g}|${a.folder ?? ''}|${a.m}|${a.url}|${a.name}`
    if (!seen.has(key)) {
      seen.add(key)
      deduped.push(a)
    }
  }
  if (deduped.length !== apis.length)
    warnings.push(`发现 ${apis.length - deduped.length} 个同目录完全相同的请求，已去重`)

  if (!deduped.length) warnings.push('Collection 中没有可导入的 HTTP 请求')
  return { apis: deduped, warnings }
}

/** 判断文本是否看起来像 Postman Collection（info._postman_id / info.schema） */
export function looksLikePostman(text: string): boolean {
  const trimmed = text.trim()
  if (!trimmed.startsWith('{')) return false
  // 检测 Postman Collection 的 info 字段
  return /"info"\s*:\s*\{[\s\S]*?"_postman_id"\s*:/.test(trimmed) || /"schema"\s*:\s*"https:\/\/schema\.getpostman\.com/.test(trimmed)
}

/** 导出一份 Postman 环境文件（默认对 secret 变量输出占位值） */
export function exportPostmanEnv(
  env: Environment,
  opts: { includeSecrets?: boolean } = {},
): string {
  const sensitive = sensitiveVariableKeys(env.vars)
  const data = {
    id: env.id,
    name: env.name,
    _postman_variable_scope: 'environment',
    values: env.vars.map((v) => ({
      key: v.key,
      value: opts.includeSecrets ? v.value
        : sensitive.has(v.key) && v.value ? SECRET_MASK : displayUrl(v.value),
      type: v.secret ? 'secret' : 'default',
      enabled: v.enabled !== false,
    })),
  }
  return JSON.stringify(data, null, 2)
}

/** 解析 Postman 环境文件（{ name, values:[{ key, value, enabled, type }] }） */
export function parsePostmanEnv(text: string): {
  env?: Environment
  warnings: string[]
} {
  const warnings: string[] = []
  let root: unknown
  try {
    root = JSON.parse(text)
  } catch (e) {
    return { warnings: ['Postman 环境文件不是合法 JSON：' + (e instanceof Error ? e.message : '')] }
  }
  if (!root || typeof root !== 'object' || Array.isArray(root))
    return { warnings: ['Postman 环境文件根节点应为对象'] }
  let obj = root as Record<string, unknown>
  if (obj.environment && typeof obj.environment === 'object')
    obj = obj.environment as Record<string, unknown>
  const values = Array.isArray(obj.values) ? obj.values : null
  if (!values) return { warnings: ['缺少 values 数组（不是 Postman 环境文件）'] }
  const name =
    typeof obj.name === 'string' && obj.name.trim() ? obj.name.trim() : 'Postman 环境'
  const vars: Environment['vars'] = []
  let placeholder = 0
  for (const row of values) {
    if (!row || typeof row !== 'object') continue
    const o = row as Record<string, unknown>
    const key = typeof o.key === 'string' ? o.key : ''
    if (!key.trim()) continue
    const value = o.value == null ? '' : String(o.value)
    if (isPlaceholderSecretValue(value)) placeholder++
    vars.push({
      key,
      value,
      secret: o.type === 'secret' || o.secret === true,
      enabled: o.enabled !== false,
      note: '',
    })
  }
  if (placeholder) warnings.push(`${placeholder} 个占位值变量导入时不会覆盖本地真值`)
  return {
    env: {
      id: 'env-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6),
      name,
      vars,
    },
    warnings,
  }
}

/** 导入格式能力说明 */
export const POSTMAN_LOSS_NOTES = [
  'SSE / WS / MCP / A2A 非 HTTP 请求不在 Collection v2.x 内',
  '表单（urlencoded / formdata）值仅保留在请求体，不混入 URL 参数；禁用行保留为未启用',
  'formdata / file 文件字段只保留字段与待重选提示，不包含本机路径或文件内容',
  'GraphQL 查询与变量保留；认证支持 noauth / bearer / basic / apikey，其它方案（oauth2 / awsv4 等）在预览中列警告并设为无需认证',
  'event（pre-request / test 脚本）不导入——Postman 脚本是 Postman 引擎专用语法',
  'collection 级 Global Variables / Env Variables 不在 Collection 文件中，{{xxx}} 原样保留（环境请用环境文件导入）',
  'request.auth 继承集合的接口导出时不写 request.auth；token 等密钥仅以占位提示导出，不导出可用凭据',
]
