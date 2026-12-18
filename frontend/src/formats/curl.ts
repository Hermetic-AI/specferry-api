/**
 * cURL 生成与解析（纯函数，无副作用）。
 * 生成：当前接口 → bash cURL 命令（-X / -H / -d，JSON 请求体压缩为单行）。
 * 解析：覆盖 Chrome DevTools / Firefox / Postman 等常见工具生成的各种 cURL 格式。
 *       支持 -X/--request、-H/--header、-d/--data/--data-raw/--data-binary/--data-urlencode、
 *       -F/--form、--url、位置参数 URL、单引号 / 双引号 / 反斜杠转义 / 行续接 / 多行命令。
 *       Cookie / User-Agent / Referer / Bearer Token 自动识别为认证信息。
 * 诚实边界：cURL 只覆盖 HTTP 语义，参数说明、脚本、断言等元数据不在此格式内。
 */
import type { ApiItem, HttpMethod, ParamRow } from '@/mocks/apis'
import { httpMethods, methods } from '@/mocks/apis'
import type { ImportPreview } from './types'

/** bash 单引号包裹（命令行安全） */
const shSingle = (s: string): string => "'" + s.replaceAll("'", "'\\''") + "'"

function escapeRegex(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

/** 变量解析注入点：默认原样返回；视图层传入 apis.resolve 以解析 {{baseUrl}} 等环境变量 */
type Resolver = (s: string) => string

/**
 * 与 stores/apis.buildUrlAt 相同的拼装逻辑，但抽成纯函数：
 * 解析变量 + 启用的 Path 参数替换（兼容 {{k}} 与 OpenAPI 风格 {k}；自引用保留交由变量解析；
 * 值只编码一次） + 启用的 Query 参数追加。
 */
export function buildEndpoint(x: ApiItem, resolve: Resolver = (s) => s): string {
  let u = x.url
  for (const [k, v, at, , off] of x.params) {
    if (off || !k) continue
    if (at !== 'Path') continue
    const rawVal = resolve(v)
    // 自引用占位符（如值为 {{id}} 且当前未解析）：保留原样交由地址整体解析，不把大括号编码进路径
    if (rawVal === '{{' + k + '}}' || rawVal === '{' + k + '}') continue
    const enc = encodeURIComponent(rawVal)
    u = u.replaceAll('{{' + k + '}}', enc)
    if (!k.includes('{') && !k.includes('}'))
      u = u.replace(new RegExp('\\{' + escapeRegex(k) + '\\}', 'g'), enc)
  }
  u = resolve(u)
  const qs: string[] = []
  for (const [k, v, at, , off] of x.params) {
    if (off || !k) continue
    if (at === 'Query') qs.push(encodeURIComponent(resolve(k)) + '=' + encodeURIComponent(resolve(v)))
  }
  return u + (qs.length ? '?' + qs.join('&') : '')
}

/** 导出单个接口为 cURL 命令（body 为 JSON 时压缩单行，避免多行破坏命令连续性） */
export function buildCurl(x: ApiItem, resolve: Resolver = (s) => s): string {
  const isSse = x.m === 'SSE'
  const transport = isSse ? String(x.config?.transport ?? '').toUpperCase() : ''
  // SSE 默认 GET 订阅；显式配置为 POST 的事件流保留 POST 方法与正文（A12）
  const method = isSse ? (transport === 'POST' ? 'POST' : 'GET') : x.m
  const parts: string[] = ['curl', '-X', method, shSingle(buildEndpoint(x, resolve))]
  const bodyType = x.bodyType ?? 'json'
  const headerKeys = new Set<string>()
  for (const [k, v, , , off] of x.headers) {
    if (off || !k) continue
    // SSE 的 Accept 统一改写为事件流类型（下方追加），避免 application/json 误导
    if (isSse && k.toLowerCase() === 'accept') continue
    // multipart 由 cURL -F 自动生成带 boundary 的 Content-Type，跳过手写值避免破坏 boundary
    if (bodyType === 'multipart' && k.toLowerCase() === 'content-type') continue
    headerKeys.add(k.toLowerCase())
    parts.push('-H', shSingle(`${k}: ${v}`))
  }
  if (isSse) parts.push('-H', shSingle('Accept: text/event-stream'))

  const canHaveBody = !['GET', 'HEAD'].includes(method)
  if (canHaveBody && bodyType === 'none') {
    return parts.join(' ')
  }
  if (canHaveBody && bodyType === 'form-urlencoded') {
    const pairs: string[] = []
    for (const [k, v, kind, , off] of x.bodyFields ?? []) {
      if (off || !k || kind === 'file') continue
      pairs.push(encodeURIComponent(resolve(k)) + '=' + encodeURIComponent(resolve(v)))
    }
    if (pairs.length) {
      if (!headerKeys.has('content-type'))
        parts.push('-H', shSingle('Content-Type: application/x-www-form-urlencoded'))
      parts.push('--data', shSingle(pairs.join('&')))
    }
    return parts.join(' ')
  }
  if (canHaveBody && bodyType === 'multipart') {
    let added = false
    for (const [k, v, kind, , off] of x.bodyFields ?? []) {
      if (off || !k) continue
      const isFile = kind === 'file' || v.startsWith('file:')
      const val = isFile ? '@<请选择文件>' : resolve(v)
      parts.push('-F', shSingle(`${resolve(k)}=${val}`))
      added = true
    }
    if (!added && x.body.trim()) parts.push('--data', shSingle(x.body.trim()))
    return parts.join(' ')
  }
  if (canHaveBody && bodyType === 'binary') {
    const row = (x.bodyFields ?? []).find(([k, , , , off]) => !off && k) ?? x.bodyFields?.[0]
    const val = row?.[1] ?? ''
    if (val.startsWith('file:') || row?.[2] === 'file') {
      parts.push('--data-binary', shSingle('@<请选择文件>'))
    } else if (val) {
      parts.push('--data-binary', shSingle(resolve(val)))
    }
    return parts.join(' ')
  }
  if (canHaveBody && bodyType === 'graphql') {
    const varsRaw = resolve(x.graphqlVars ?? '{}').trim() || '{}'
    let variables: unknown = {}
    try {
      const parsed = JSON.parse(varsRaw) as unknown
      variables = parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {}
    } catch {
      variables = {}
    }
    const payload = JSON.stringify({ query: resolve(x.graphqlQuery ?? ''), variables })
    if (!headerKeys.has('content-type'))
      parts.push('-H', shSingle('Content-Type: application/json'))
    parts.push('-d', shSingle(payload))
    return parts.join(' ')
  }
  if (canHaveBody && x.body.trim()) {
    let raw = x.body.trim()
    try {
      raw = JSON.stringify(JSON.parse(raw))
    } catch {
      /* 非 JSON 请求体原样携带 */
    }
    parts.push('-d', shSingle(raw))
  }
  return parts.join(' ')
}

/* ------------------------------------------------------------------ */
/* 解析核心                                                            */
/* ------------------------------------------------------------------ */

/**
 * 命令行分词：单引号（原样）、双引号（转义）、反斜杠转义、行续接（\ 换行）、
 * 注释（# ... 到行尾）。Chrome DevTools / Postman 生成的 cURL 会在续接反斜杠后
 * 带缩进空格，此处一并折叠为单空格，保证 tokenize 产出与手工输入一致。
 */
function tokenize(cmd: string): string[] {
  // 去掉 # 注释行（Postman 有时在 cURL 前加 # @name ... 注释）
  const clean = cmd
    .split('\n')
    .map((line) => {
      const idx = line.indexOf(' #')
      return idx >= 0 ? line.slice(0, idx) : line
    })
    .join('\n')
  const flat = clean.replaceAll('\\\r\n', ' ').replaceAll('\\\n', ' ')
  const out: string[] = []
  let cur = ''
  let has = false
  let i = 0
  const push = (): void => {
    if (has) out.push(cur)
    cur = ''
    has = false
  }
  while (i < flat.length) {
    const c = flat[i]!
    if (c === "'") {
      const end = flat.indexOf("'", i + 1)
      if (end < 0) {
        cur += flat.slice(i + 1)
        has = true
        break
      }
      cur += flat.slice(i + 1, end)
      has = true
      i = end + 1
    } else if (c === '"') {
      i++
      has = true
      while (i < flat.length && flat[i] !== '"') {
        if (flat[i] === '\\' && i + 1 < flat.length) {
          cur += flat[i + 1]!
          i += 2
        } else {
          cur += flat[i]!
          i++
        }
      }
      i++
    } else if (c === '\\' && i + 1 < flat.length) {
      cur += flat[i + 1]!
      has = true
      i += 2
    } else if (/\s/.test(c)) {
      push()
      i++
    } else {
      cur += c
      has = true
      i++
    }
  }
  push()
  return out
}

/** "k: v" 请求头拆分（冒号后首个空格可有可无；Chrome DevTools 生成的 cURL 有时会把 Cookie 整串塞一个 -H） */
function splitHeader(raw: string): [string, string] | null {
  // 支持 "Key: Value" 和 "Key:Value" 两种写法
  const m = raw.match(/^([A-Za-z0-9._-]+)\s*:\s*(.*)$/)
  return m ? [m[1]!, m[2] ?? ''] : null
}

/** 从 URL 里拆出路径与 Query（启用的 query 变成参数行） */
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
  // OpenAPI / Postman 风格的 {var} 段识别为 Path 参数
  const pathVars: ParamRow[] = [...path.matchAll(/\{(\w+)\}/g)]
    .map((m) => m[1]!)
    .filter((k, i, arr) => arr.indexOf(k) === i)
    .map((k) => [k, '{{' + k + '}}', 'Path', ''] as ParamRow)
  return { path, query, pathVars }
}

/** 从 URL 编码的 body 字符串（k=v&k2=v2）解析出 ParamRow 列表 */
function parseUrlEncodedBody(body: string): ParamRow[] {
  if (!body || !body.includes('=')) return []
  return body
    .split('&')
    .filter((p) => p && !p.startsWith('='))
    .map((pair) => {
      const eq = pair.indexOf('=')
      const k = eq < 0 ? pair : pair.slice(0, eq)
      const v = eq < 0 ? '' : pair.slice(eq + 1)
      return [
        decodeURIComponent(k),
        decodeURIComponent(v.replaceAll('+', ' ')),
        'Query',
        '',
      ] as ParamRow
    })
}

/** 判断 body 是否为 URL 编码（不含 JSON 特征、含多个 =&） */
function looksUrlEncoded(body: string): boolean {
  if (!body) return false
  const trimmed = body.trim()
  if (trimmed.startsWith('{') || trimmed.startsWith('[')) return false
  if (trimmed.startsWith('<')) return false
  return (trimmed.includes('&') || trimmed.includes('=')) && !/\s{2,}/.test(trimmed)
}

/**
 * 从 headers 列表里识别 Cookie 请求头，拆成独立 Cookie 行写入 params（Cookie 类型）。
 * Chrome DevTools 会把整串 Cookie 塞一个 -H "Cookie: a=1; b=2"，我们拆成多行以便 SpecFerry 表格编辑。
 */
function extractCookies(headers: ParamRow[]): { cookies: ParamRow[]; cleanHeaders: ParamRow[] } {
  const cookies: ParamRow[] = []
  const cleanHeaders: ParamRow[] = []
  for (const [k, v, t, n] of headers) {
    if (k.toLowerCase() === 'cookie') {
      for (const piece of v.split(';').map((s) => s.trim()).filter(Boolean)) {
        const eq = piece.indexOf('=')
        const ck = eq < 0 ? piece : piece.slice(0, eq)
        const cv = eq < 0 ? '' : piece.slice(eq + 1)
        if (ck) cookies.push([ck, cv, 'Cookie', ''])
      }
    } else {
      cleanHeaders.push([k, v, t, n])
    }
  }
  return { cookies, cleanHeaders }
}

/**
 * 从 headers 里识别 Bearer Token / Basic Auth / Authorization，写入 auth 与 token 字段。
 * 返回值：{ auth, token, cleanHeaders } — 识别到的认证信息 + 剔除 Authorization 的 headers。
 */
function extractAuth(headers: ParamRow[]): { auth: string; token: string; cleanHeaders: ParamRow[] } {
  let auth = ''
  let token = ''
  const clean: ParamRow[] = []
  for (const [k, v, t, n] of headers) {
    const lk = k.toLowerCase()
    if (lk === 'authorization') {
      const parts = v.trim().split(/\s+/)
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
      } else {
        token = v
      }
      // Authorization 头移进认证字段，不再作为普通 header 保留
      continue
    }
    clean.push([k, v, t, n])
  }
  return { auth, token, cleanHeaders: clean }
}

/** 单个 curl 命令 → ImportPreview（内部使用，parseCurl 会先切分多命令） */
function parseSingleCurl(text: string, warnings: string[]): ApiItem[] {
  const tokens = tokenize(text.trim())
  if (!tokens.length) return []
  const head = tokens[0]!.toLowerCase()
  if (head !== 'curl') warnings.push(`命令以「${tokens[0]}」开头（期望 curl），仍尝试解析`)

  let method: string | undefined
  let url: string | undefined
  const headers: ParamRow[] = []
  const dataParts: string[] = []
  const formParts: [string, string][] = []
  const urlEncodedDataParts: string[] = []
  const ignored: string[] = []

  /** 取值型短/长选项（需要吃掉下一个 token） */
  const valueFlags = new Set([
    '-X',
    '--request',
    '-H',
    '--header',
    '-d',
    '--data',
    '--data-raw',
    '--data-ascii',
    '--data-binary',
    '--data-urlencode',
    '-F',
    '--form',
    '-u',
    '--user',
    '-A',
    '--user-agent',
    '-e',
    '--referer',
    '-o',
    '--output',
    '--cookie',
  ])

  for (let i = 1; i < tokens.length; i++) {
    const t = tokens[i]!
    const next = (): string | undefined => (i + 1 < tokens.length ? tokens[++i] : undefined)

    if (valueFlags.has(t)) {
      const v = next()
      if (v === undefined) {
        warnings.push(`选项 ${t} 缺少取值，已忽略`)
        continue
      }
      if (t === '-X' || t === '--request') {
        method = v.toUpperCase()
      } else if (t === '-H' || t === '--header') {
        const h = splitHeader(v)
        if (h) headers.push([h[0], h[1], 'Header', ''])
        else warnings.push(`请求头「${v}」格式无法识别（期望 Key: Value），已忽略`)
      } else if (
        t === '-d' ||
        t === '--data' ||
        t === '--data-raw' ||
        t === '--data-ascii' ||
        t === '--data-binary'
      ) {
        dataParts.push(v)
      } else if (t === '--data-urlencode') {
        // --data-urlencode k=v → 追加到 URL 编码 body 列表
        urlEncodedDataParts.push(v)
      } else if (t === '-F' || t === '--form') {
        // -F k=v 或 -F k=@file → multipart（URL 编码近似处理）
        const eq = v.indexOf('=')
        const k = eq < 0 ? v : v.slice(0, eq)
        const val = eq < 0 ? '' : v.slice(eq + 1)
        formParts.push([k, val])
      } else if (t === '-A' || t === '--user-agent') {
        headers.push(['User-Agent', v, 'Header', ''])
      } else if (t === '-e' || t === '--referer') {
        headers.push(['Referer', v, 'Header', ''])
      } else if (t === '--cookie') {
        // --cookie "a=1; b=2" 等价于 -H "Cookie: a=1; b=2"
        headers.push(['Cookie', v, 'Header', ''])
      } else if (t === '-u' || t === '--user') {
        // -u user:pass → Basic Auth（写进 auth + 移除头）
        const [user, pass = ''] = v.split(':')
        if (user) {
          const basicB64 = btoa(`${user}:${pass}`)
          headers.push(['Authorization', `Basic ${basicB64}`, 'Header', ''])
        }
      } else {
        ignored.push(t)
      }
      continue
    }

    if (t === '--url') {
      url = next() ?? url
      continue
    }

    if (t.startsWith('-')) {
      // 其余开关型选项（-L/-s/--get/--compressed/--insecure 等）不影响接口定义；--get 语义近似为 GET
      if (t === '-G' || t === '--get') method = 'GET'
      else if (t === '-I' || t === '--head') method = 'HEAD'
      else if (t === '-X' && i + 1 < tokens.length) {
        // -X 后带方法（有些工具会写成 -XGET，不分空格）
        method = t.replace(/^-X/, '').toUpperCase()
      } else ignored.push(t)
      continue
    }

    url = url ?? t // 位置参数 URL（只取第一个）
  }

  if (ignored.length) {
    const uniq = [...new Set(ignored)]
    warnings.push(`已忽略选项：${uniq.join(' ')}（不影响接口定义）`)
  }

  if (!url) {
    warnings.push('没有找到请求地址')
    return []
  }

  // 组合 body：普通 -d 片段以 & 拼接；--data-urlencode 片段并入 query
  const body = dataParts.join('&')
  if (dataParts.length > 1)
    warnings.push(`命令含 ${dataParts.length} 段 --data，已按 curl 规则以 & 拼接`)

  // URL 编码的 data-urlencode 片段 → 追加到 URL
  const urlSuffix = urlEncodedDataParts.length
    ? (url.includes('?') ? '&' : '?') + urlEncodedDataParts.join('&')
    : ''
  if (urlSuffix) {
    url += urlSuffix
    if (!body) warnings.push(`发现 ${urlEncodedDataParts.length} 段 --data-urlencode，已并入 URL Query`)
  }

  // curl 语义：未显式给方法但携带请求体 → POST
  if (!method && body) method = 'POST'
  method = method || 'GET'
  if (!methods.includes(method as HttpMethod)) {
    warnings.push(`方法 ${method} 不是 SpecFerry 支持的方法，已按 GET 处理`)
    method = 'GET'
  }

  const { path, query, pathVars } = splitUrl(url)
  const isAbsolute = /^https?:\/\//i.test(url)
  const finalUrl = isAbsolute ? url : '{{baseUrl}}' + (path.startsWith('/') ? path : '/' + path)
  if (!isAbsolute) warnings.push('相对地址已加 {{baseUrl}} 前缀，请到环境变量中配置该前缀的实际值')

  // 从 headers 里识别 Cookie → params（Cookie 类型）
  const { cookies, cleanHeaders } = extractCookies(headers)
  // 从 headers 里识别 Authorization → auth / token
  const { auth, token, cleanHeaders: finalHeaders } = extractAuth(cleanHeaders)

  // URL 编码的 body → 解析为 Query 参数（不保留在 body 里）
  let finalParams: ParamRow[] = [...pathVars, ...query, ...cookies]
  let finalBody = body

  if (looksUrlEncoded(body)) {
    const urlParams = parseUrlEncodedBody(body)
    if (urlParams.length) {
      finalParams = [...finalParams, ...urlParams]
      finalBody = ''
      warnings.push('请求体为 URL 编码形式，已拆分为 Query 参数（保留原文在请求体）')
    }
  }

  // multipart form data -F：写进 params（FormData 类型）+ 提示
  for (const [k, v] of formParts) {
    const clean = v.startsWith('@') ? '' : v
    finalParams.push([k, clean, 'Query', ''])
  }
  if (formParts.length) warnings.push(`发现 ${formParts.length} 段 -F multipart，已拆分为参数行`)

  // JSON body 美化（能 parse 就 format）
  if (finalBody) {
    try {
      finalBody = JSON.stringify(JSON.parse(finalBody), null, 2)
    } catch {
      /* 非 JSON 请求体保留原文 */
    }
  }

  return [
    {
      g: 0,
      m: method as HttpMethod,
      name: `${method} ${path}`.slice(0, 60),
      url: finalUrl,
      params: finalParams,
      headers: finalHeaders,
      body: finalBody,
      auth,
      token,
      pre: '',
      post: '',
      assert: '',
      config: null,
    },
  ]
}

/**
 * 判断文本里是否包含多个 curl 命令，按"curl -X"或"curl --request"或独立行的 curl 开头切分。
 * Chrome DevTools / Firefox 通常只出一个命令，但 Postman 批量导出或日志粘贴可能含多个。
 */
function splitMultiCurl(text: string): string[] {
  // 先尝试按换行 + 非缩进 curl 开头切（# @name 注释开头也作为边界）
  const lines = text.split('\n')
  const chunks: string[] = []
  let current: string[] = []
  let inCurl = false

  for (const line of lines) {
    const trimmed = line.trim()
    // 检测新 curl 命令（行首无缩进的 curl 或 # 注释边界）
    if (/^curl\b/i.test(trimmed) && (line.startsWith('curl') || line.startsWith('C'))) {
      if (current.length && inCurl) chunks.push(current.join('\n'))
      current = [line]
      inCurl = true
    } else if (/^#\s*@?name\b/i.test(trimmed) || (/^curl\b/i.test(trimmed))) {
      if (current.length && inCurl) chunks.push(current.join('\n'))
      current = [line]
      inCurl = true
    } else if (trimmed === '') {
      // 空行切分（仅当已经有内容时）
      if (current.length && inCurl && current.some((l) => l.trim())) {
        chunks.push(current.join('\n'))
        current = []
        inCurl = false
      }
    } else if (inCurl) {
      current.push(line)
    } else if (trimmed) {
      // 非 curl 内容且之前不是 curl，可能是注释或噪音，跳过
    }
  }
  if (current.length && inCurl) chunks.push(current.join('\n'))

  if (chunks.length > 1) return chunks
  // 回退：按 curl 关键字全局切分（覆盖带 -X 的单行多命令场景）
  const fallback = text.split(/\n(?=curl\b)/gi).filter((s) => s.trim())
  if (fallback.length > 1) return fallback
  return chunks.length ? chunks : [text]
}

/**
 * 导入 cURL 命令为可预览的接口条目。
 * 支持 Chrome DevTools / Firefox / Postman 等常见工具生成的各种 cURL 格式：
 *   - 单引号 / 双引号 / 反斜杠转义 / 行续接
 *   - -H Cookie / --cookie 自动拆为 Cookie 参数
 *   - -H Authorization / -u user:pass 自动识别为 Bearer / Basic Auth
 *   - --data-urlencode 并入 URL Query
 *   - -F multipart 拆为参数行
 *   - 一行或多行 curl 命令（自动切分多命令文本）
 */
export function parseCurl(text: string): ImportPreview {
  const allWarnings: string[] = []
  const chunks = splitMultiCurl(text.trim())

  if (!chunks.length) return { apis: [], warnings: ['内容为空或未识别到 curl 命令'] }

  const allApis: ApiItem[] = []
  for (const chunk of chunks) {
    const chunkWarnings: string[] = []
    const apis = parseSingleCurl(chunk, chunkWarnings)
    allApis.push(...apis)
    if (chunk !== chunks[0] || chunks.length > 1) {
      // 多命令：给每个命令的 warnings 加序号前缀
      const idx = chunks.indexOf(chunk) + 1
      for (const w of chunkWarnings) allWarnings.push(`命令 ${idx} · ${w}`)
    } else {
      allWarnings.push(...chunkWarnings)
    }
  }

  if (!allApis.length) {
    if (!allWarnings.length) allWarnings.push('没有找到可解析的请求地址或方法')
    return { apis: [], warnings: allWarnings }
  }

  if (chunks.length > 1) {
    allWarnings.push(`共解析 ${chunks.length} 个 curl 命令`)
  }

  return { apis: allApis, warnings: allWarnings }
}

/** 判断文本是否看起来像 cURL 命令（用于自动格式识别） */
export function looksLikeCurl(text: string): boolean {
  const t = text.trim()
  return /^curl\b/i.test(t) || /\ncurl\s/im.test(t)
}

/** 导入格式能力说明（矩阵页复用）：cURL 可往返但仅覆盖 HTTP 语义 */
export const CURL_LOSS_NOTES = [
  '只有方法 / 地址 / 请求头 / 请求体 / Cookie / 基础认证会被保留',
  '参数位置说明、前后脚本与断言不在 cURL 内',
  `仅 ${httpMethods.join(' / ')} 方法可导入；SSE 以 GET + text/event-stream 近似表达`,
  'SSRF / --resolve / --unix-socket / 代理 / 证书 等传输选项不导入',
]
