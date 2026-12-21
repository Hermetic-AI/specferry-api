/**
 * 分享脱敏与本地备份清洗（纯函数）。
 * 目标：分享副本 / 默认备份中不出现接口级与环境级明文凭据；
 * 变量表达式（{{var}} / ${var}）原样保留；完整备份可在显式确认后绕过。
 */
import { SECRET_MASK, isPlaceholderSecretValue } from '@/vars/mask'

/** 分享文件中凭据的统一占位符（变量表达式形式，可再次导入且不会被当作真实密钥） */
export const SHARE_SECRET_PLACEHOLDER = '{{SECRET}}'

export interface MaskedField {
  path: string
  label: string
  kind: string
  /** false = 无法可靠识别、需人工确认的疑似敏感项（如脚本 / 示例正文疑似硬编码密钥） */
  literal?: boolean
}

const VAR_EXPR_RE = /\{\{[^{}]+\}\}|\$\{[^{}]+\}/g
const VAR_EXPR_TEST_RE = /\{\{[^{}]+\}\}|\$\{[^{}]+\}/
const SCHEME_PREFIX_RE = /^(?:Bearer|Basic|Token|ApiKey|Digest|OAuth)\s*$/i

/** 是否为变量表达式值（整个值只由变量表达式与认证 scheme 前缀组成） */
export function isVariableExpressionValue(v: unknown): boolean {
  if (typeof v !== 'string') return false
  const t = v.trim()
  if (!t || !VAR_EXPR_TEST_RE.test(t)) return false
  const stripped = t.replace(VAR_EXPR_RE, ' ').trim()
  return stripped === '' || SCHEME_PREFIX_RE.test(stripped)
}

/** 是否为分享占位符 / 旧版掩码占位值 */
export function isShareSecretPlaceholder(v: unknown): boolean {
  if (typeof v !== 'string') return false
  const t = v.trim()
  return (
    t === SHARE_SECRET_PLACEHOLDER ||
    t === '${SECRET}' ||
    t === '{{SECRET}}' ||
    t === SECRET_MASK ||
    isPlaceholderSecretValue(t)
  )
}

const SENSITIVE_HEADER_NAMES = new Set([
  'authorization',
  'proxy-authorization',
  'cookie',
  'set-cookie',
  'x-api-key',
  'x-auth-token',
  'x-access-token',
  'x-refresh-token',
  'api-key',
  'apikey',
])
const SENSITIVE_KEY_RE = /(secret|token|password|passwd|pwd|(?:api|private|access|auth|client)[-_ ]?key|authorization|cookie|credential|signature|session[-_]?id|(?:^|[-_])(?:auth|sig|session|jwt|sensitive)(?:$|[-_]))/i
const NON_SECRET_KEY_RE = /^(?:token_?type|oauth2?token_?type|token_?use|api_?key_?in|api_?key_?name|api_?key_?location|in|location|type|algorithm|alg|key_?name|username_?hint|token_?endpoint|authorization_?url)$/i

/** 请求头名是否属于敏感头 */
export function isSensitiveHeaderName(name: string): boolean {
  const n = String(name ?? '').trim().toLowerCase()
  if (!n) return false
  return SENSITIVE_HEADER_NAMES.has(n) || SENSITIVE_KEY_RE.test(n)
}

/** 通用敏感键判定（JSON body / 变量名等） */
export function isSensitiveKeyName(key: string): boolean {
  const k = String(key ?? '').trim()
  if (!k || NON_SECRET_KEY_RE.test(k)) return false
  return SENSITIVE_KEY_RE.test(k)
}

/** authConfig 字段判定：键名含 key/secret/token/password 或 Basic 用户名 */
export function isSensitiveAuthKey(key: string): boolean {
  const k = String(key ?? '').trim()
  if (!k || NON_SECRET_KEY_RE.test(k)) return false
  const l = k.toLowerCase()
  if (l === 'username' || l.startsWith('basic')) return true
  if (/(key|secret|token|password|passwd|pwd|credential)/i.test(k)) return true
  return l === 'value' || l === 'apiKey'.toLowerCase() || l === 'apikeyvalue'
}

/** 参数 / Cookie 键名是否敏感 */
export function isSensitiveParamName(name: string): boolean {
  return isSensitiveKeyName(name)
}

function isObjectRecord(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

function cloneJson<T>(v: T): T {
  if (v === null || v === undefined) return v
  try {
    return JSON.parse(JSON.stringify(v)) as T
  } catch {
    return v
  }
}

/** 敏感字符串值替换为占位符；变量表达式 / 空值 / 已有占位符保持不变 */
function maskLiteralString(
  value: unknown,
  path: string,
  label: string,
  kind: string,
  masked: MaskedField[],
): unknown {
  if (typeof value !== 'string') return value
  if (!value || isVariableExpressionValue(value) || isShareSecretPlaceholder(value)) return value
  masked.push({ path, label, kind })
  return SHARE_SECRET_PLACEHOLDER
}

function authKind(key: string): string {
  const l = key.toLowerCase()
  if (l.includes('password') || l.includes('passwd') || l.includes('pwd') || l.includes('username') || l.includes('basic'))
    return 'basic'
  if (l.includes('apikey') || l.includes('api_key') || l === 'value' || l === 'key') return 'apiKey'
  return 'token'
}

/** 强制将容器内全部字符串叶子替换为占位符（用于 Basic 等整个凭据对象） */
function maskDeepAllStrings(
  value: unknown,
  path: string,
  label: string,
  kind: string,
  masked: MaskedField[],
): unknown {
  if (typeof value === 'string') return maskLiteralString(value, path, label, kind, masked)
  if (Array.isArray(value))
    return value.map((v, i) => maskDeepAllStrings(v, `${path}[${i}]`, label, kind, masked))
  if (isObjectRecord(value)) {
    const out: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(value)) {
      if (NON_SECRET_KEY_RE.test(k)) out[k] = cloneJson(v)
      else out[k] = maskDeepAllStrings(v, `${path}.${k}`, label, kind, masked)
    }
    return out
  }
  return value
}

/** 清洗 authConfig（结构化认证凭据） */
export function sanitizeAuthConfig(
  cfg: unknown,
  basePath = 'authConfig',
  masked: MaskedField[] = [],
): unknown {
  if (!isObjectRecord(cfg)) return cloneJson(cfg)
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(cfg)) {
    const p = `${basePath}.${k}`
    if (NON_SECRET_KEY_RE.test(k)) {
      out[k] = cloneJson(v)
      continue
    }
    if (isSensitiveAuthKey(k)) {
      const kind = authKind(k)
      const label = `认证配置 ${k}`
      if (typeof v === 'string') out[k] = maskLiteralString(v, p, label, kind, masked)
      else if (v === null || v === undefined) out[k] = v
      else out[k] = maskDeepAllStrings(v, p, label, kind, masked)
      continue
    }
    if (isObjectRecord(v)) out[k] = sanitizeAuthConfig(v, p, masked)
    else if (Array.isArray(v)) out[k] = cloneJson(v)
    else out[k] = v
  }
  return out
}

/** 递归脱敏 JSON 值中的敏感键（key 判定按 mode 区分 authConfig / body） */
function sanitizeJsonValue(
  value: unknown,
  basePath: string,
  masked: MaskedField[],
): unknown {
  if (Array.isArray(value))
    return value.map((v, i) => sanitizeJsonValue(v, `${basePath}[${i}]`, masked))
  if (typeof value === 'string') return sanitizeUrlString(value, basePath, masked)
  if (!isObjectRecord(value)) return value
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(value)) {
    const p = `${basePath}.${k}`
    if (isSensitiveKeyName(k)) {
      if (typeof v === 'string') {
        out[k] = maskLiteralString(v, p, `敏感字段 ${k}`, 'body', masked)
      } else if (v === null || v === undefined) out[k] = v
      else {
        masked.push({ path: p, label: `敏感字段 ${k}`, kind: 'body' })
        out[k] = SHARE_SECRET_PLACEHOLDER
      }
      continue
    }
    out[k] = sanitizeJsonValue(v, p, masked)
  }
  return out
}

/** 非 JSON 及截断内容出现凭据字段时，无法可靠判断字段边界，整段留待补填。 */
export function sanitizeJsonText(
  text: string,
  basePath: string,
  masked: MaskedField[],
  kind = 'body',
  mask: (value: string) => string = value => value,
): string {
  const t = String(text ?? '')
  if (!t.trim()) return t
  try {
    JSON.parse(t)
  } catch {
    if (SENSITIVE_KEY_RE.test(stripSafeExpressions(t)) || /\b(?:Basic|Bearer)\s+\S/i.test(t)) {
      masked.push({ path: basePath, label: '含敏感字段的非 JSON 内容', kind })
      return SHARE_SECRET_PLACEHOLDER
    }
    return mask(t)
  }
  // Only rewrite values in validated JSON. A parse/stringify round trip would
  // round large order IDs, remove duplicate keys and reorder numeric keys.
  const tokens = /"(?:\\.|[^"\\])*"(?:\s*:)?|[[\]{}]|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null|[\s,]+/g
  let key = ''
  let hiddenDepth = 0
  return t.replace(tokens, token => {
    const open = token === '[' || token === '{'
    const close = token === ']' || token === '}'
    if (hiddenDepth) {
      if (open) hiddenDepth++
      if (close) hiddenDepth--
      return ''
    }
    if (token.endsWith(':')) {
      key = JSON.parse(token.slice(0, -1))
      return token
    }
    if (/^[\s,]/.test(token)) return token
    const field = key
    key = ''
    const path = field ? basePath + '.' + field : basePath
    const literal = token.startsWith('"')
    if (isSensitiveKeyName(field) && token !== 'null') {
      if (literal) return JSON.stringify(maskLiteralString(JSON.parse(token), path, field, kind, masked))
      if (open) hiddenDepth = 1
      masked.push({ path, label: field, kind })
      return JSON.stringify(SHARE_SECRET_PLACEHOLDER)
    }
    if (!literal) return token
    const value = JSON.parse(token) as string
    const safe = mask(sanitizeUrlString(value, path, masked) as string)
    return safe === value ? token : JSON.stringify(safe)
  })
}

/** 脱敏 URL：userinfo 与敏感 query 参数 */
function sanitizeUrlString(
  url: unknown,
  path: string,
  masked: MaskedField[],
  queryKey?: string,
  depth = 0,
): unknown {
  if (typeof url !== 'string' || !url) return url
  if (!/[?#]|\/\/|%(?:25|3f|2f|23)/i.test(url)) return url
  if (depth >= 6) {
    masked.push({ path, label: '嵌套地址超过检查深度', kind: 'url' })
    return SHARE_SECRET_PLACEHOLDER
  }
  if (!/[?#]|\/\//.test(url)) {
    // Decode only the nested value. Preserve the original bytes for ordinary values.
    try {
      const decoded = decodeURIComponent(url)
      const clean = sanitizeUrlString(decoded, path, masked, queryKey, depth + 1) as string
      return clean === decoded ? url : encodeURIComponent(clean)
    } catch {
      masked.push({ path, label: '嵌套地址编码无效', kind: 'url' })
      return SHARE_SECRET_PLACEHOLDER
    }
  }
  let out = url
  out = out.replace(
    /((?:[a-z][a-z0-9+.-]*:)?\/\/)([^/?#\s]+)@/gi,
    (whole, scheme: string, userinfo: string) => {
      if (isVariableExpressionValue(userinfo) || isShareSecretPlaceholder(userinfo)) return whole
      masked.push({ path, label: 'URL 内嵌凭据', kind: 'url' })
      return `${scheme}${SHARE_SECRET_PLACEHOLDER}@`
    },
  )
  out = out.replace(/([?&#])([^=&#?\s<>]+)=([^&#<>]*)/g, (whole, sep: string, rawKey: string, rawVal: string) => {
    let key = rawKey
    try {
      key = decodeURIComponent(rawKey.replaceAll('+', ' '))
    } catch {
      /* 保留原始键名 */
    }
    if (!rawVal) return whole
    if (!isSensitiveParamName(key) && key !== queryKey) {
      const clean = sanitizeUrlString(rawVal, path, masked, queryKey, depth + 1)
      return sep + rawKey + '=' + clean
    }
    if (isVariableExpressionValue(rawVal) || isShareSecretPlaceholder(rawVal)) return whole
    masked.push({ path, label: `URL 参数 ${key}`, kind: 'param' })
    return `${sep}${rawKey}=${SHARE_SECRET_PLACEHOLDER}`
  })
  return out
}

export function displayUrl(url: string, queryKey?: string): string {
  return sanitizeUrlString(url, 'url', [], queryKey) as string
}

/** 清洗请求头行（ParamRow 元组） */
function sanitizeHeaderRows(rows: unknown, basePath: string, masked: MaskedField[], authName?: string): unknown {
  if (!Array.isArray(rows)) return cloneJson(rows)
  return rows.map((row, i) => {
    if (!Array.isArray(row)) return cloneJson(row)
    const copy = row.slice() as unknown[]
    const name = typeof copy[0] === 'string' ? copy[0] : ''
    if (name && (isSensitiveHeaderName(name) || name.toLowerCase() === authName?.toLowerCase()) && typeof copy[1] === 'string') {
      copy[1] = maskLiteralString(copy[1], `${basePath}[${i}]`, name, 'header', masked)
    } else {
      copy[1] = sanitizeUrlString(copy[1], basePath, masked, authName)
    }
    return copy
  })
}

/** 清洗 params 行：Cookie 位置或敏感键名 */
function sanitizeParamRows(rows: unknown, basePath: string, masked: MaskedField[], authName?: string): unknown {
  if (!Array.isArray(rows)) return cloneJson(rows)
  return rows.map((row, i) => {
    if (!Array.isArray(row)) return cloneJson(row)
    const copy = row.slice() as unknown[]
    const name = typeof copy[0] === 'string' ? copy[0] : ''
    const at = typeof copy[2] === 'string' ? copy[2] : ''
    const sensitive = at.toLowerCase() === 'cookie' || isSensitiveParamName(name) || name === authName
    if (sensitive && typeof copy[1] === 'string') {
      const kind = at.toLowerCase() === 'cookie' ? 'cookie' : 'param'
      copy[1] = maskLiteralString(copy[1], `${basePath}[${i}]`, name || at, kind, masked)
    } else {
      copy[1] = sanitizeUrlString(copy[1], basePath, masked, authName)
    }
    return copy
  })
}

/** 清洗 bodyFields 行（multipart / 表单） */
function sanitizeBodyFields(rows: unknown, basePath: string, masked: MaskedField[]): unknown {
  if (!Array.isArray(rows)) return cloneJson(rows)
  return rows.map((row, i) => {
    // 代码生成器使用 ExecFormField，对外只需要字段类型与名称，不携带本机路径或文件内容。
    if (isObjectRecord(row)) {
      const name = String(row.name ?? '')
      if (row.kind === 'file') return { kind: 'file', name, off: row.off }
      return isSensitiveParamName(name)
        ? { ...row, value: maskLiteralString(row.value, basePath, name, 'body', masked) }
        : { ...row, value: sanitizeUrlString(row.value, basePath, masked) }
    }
    if (!Array.isArray(row)) return cloneJson(row)
    const copy = row.slice() as unknown[]
    const name = typeof copy[0] === 'string' ? copy[0] : ''
    const kind = copy[2] === 'file' ? 'file' : 'text'
    if (kind === 'file' && copy[1]) copy[1] = 'file:{{FILE}}'
    if (kind !== 'file' && name && isSensitiveParamName(name) && typeof copy[1] === 'string') {
      copy[1] = maskLiteralString(copy[1], `${basePath}[${i}]`, name, 'body', masked)
    } else if (kind !== 'file') {
      copy[1] = sanitizeUrlString(copy[1], basePath, masked)
    }
    return copy
  })
}

/** A secret alias also protects its inputs. Visit every referenced key once, even in cycles. */
export function sensitiveVariableKeys(rows: unknown[]) {
  const protectedKeys = new Set<string>()
  const inputs = new Map<string, string[]>()
  for (const row of rows) {
    if (!isObjectRecord(row) || typeof row.key !== 'string') continue
    if (row.secret === true || row.type === 'secret' || isSensitiveParamName(row.key))
      protectedKeys.add(row.key)
    if (typeof row.value !== 'string') continue
    const refs = inputs.get(row.key) ?? []
    for (const match of row.value.matchAll(/\{\{\s*(?:secret:)?([^{}]+?)\s*\}\}/g))
      refs.push(match[1]!.trim())
    inputs.set(row.key, refs)
  }
  for (const key of protectedKeys)
    for (const ref of inputs.get(key) ?? []) protectedKeys.add(ref)
  return protectedKeys
}

/** 清洗变量行（环境 / 全局 / 集合变量）：secret 标记或敏感键名 */
export function sanitizeVariableRows(rows: unknown, basePath = 'vars', masked: MaskedField[] = []): unknown {
  if (!Array.isArray(rows)) return cloneJson(rows)
  const sensitive = sensitiveVariableKeys(rows)
  return rows.map((row, i) => {
    if (!isObjectRecord(row)) return cloneJson(row)
    const copy = { ...row } as Record<string, unknown>
    const key = typeof copy.key === 'string' ? copy.key : ''
    const secret = sensitive.has(key)
    if (!secret && typeof copy.value === 'string') {
      copy.value = sanitizeUrlString(copy.value, basePath, masked)
    } else if (secret && typeof copy.value === 'string') {
      copy.value = maskLiteralString(copy.value, `${basePath}[${i}].value`, key || '变量', 'variable', masked)
    }
    return copy
  })
}

/** 清洗环境列表（分享 / 默认备份）；兼容旧三元组 */
export function sanitizeEnvsForShare(envs: unknown[]): unknown[] {
  return envs.map((env, i) => {
    if (Array.isArray(env)) return env.slice()
    if (!isObjectRecord(env)) return cloneJson(env)
    const out = { ...env } as Record<string, unknown>
    if (Array.isArray(out.vars))
      out.vars = sanitizeVariableRows(out.vars, `envs[${i}].vars`, [])
    return out
  })
}

const HANDLED_API_KEYS = new Set([
  'token', 'authConfig', 'headers', 'params', 'body', 'bodyType', 'bodyFields',
  'graphqlVars', 'config', 'url', 'pre', 'post', 'assert', 'examples', 'assertRules',
])

/** 分享脱敏单条接口：返回新对象与脱敏字段清单 */
export function sanitizeApiForShare(api: unknown): { api: unknown; masked: MaskedField[] } {
  const masked: MaskedField[] = []
  if (!isObjectRecord(api)) return { api: cloneJson(api), masked }
  const out = cloneJson(api) as Record<string, unknown>
  // 1) 接口级 token
  if (typeof out.token === 'string' && out.token.trim()) {
    out.token = maskLiteralString(out.token, 'token', '认证 Token', 'token', masked)
  }
  // 2) 结构化认证配置
  if (out.authConfig !== undefined) out.authConfig = sanitizeAuthConfig(out.authConfig, 'authConfig', masked)
  // 3) 请求头 / 参数 / Cookie
  const authName = isObjectRecord(out.authConfig) && typeof out.authConfig.apiKeyName === 'string'
    ? out.authConfig.apiKeyName : undefined
  if (out.headers !== undefined) out.headers = sanitizeHeaderRows(out.headers, 'headers', masked, authName)
  if (out.params !== undefined) out.params = sanitizeParamRows(out.params, 'params', masked, authName)
  // 4) URL（userinfo / 敏感 query）
  if (typeof out.url === 'string') out.url = sanitizeUrlString(out.url, 'url', masked, authName) as string
  // 5) 请求体
  const bodyType = typeof out.bodyType === 'string' ? out.bodyType : ''
  if (typeof out.body === 'string' && out.body) {
    if (bodyType === 'form-urlencoded' && out.body.includes('=')) {
      out.body = out.body.replace(/(^|&)([^=&]+)=([^&]*)/g, (whole, sep: string, rk: string, rv: string) => {
        let key = rk
        try { key = decodeURIComponent(rk.replaceAll('+', ' ')) } catch { /* keep */ }
        if (!isSensitiveParamName(key)) return sep + rk + '=' + sanitizeUrlString(rv, 'body', masked)
        if (!rv) return whole
        if (isVariableExpressionValue(rv) || isShareSecretPlaceholder(rv)) return whole
        masked.push({ path: 'body', label: key, kind: 'body' })
        return `${sep}${rk}=${SHARE_SECRET_PLACEHOLDER}`
      })
    } else {
      out.body = sanitizeJsonText(out.body, 'body', masked, 'body')
    }
  }
  if (out.bodyFields !== undefined) out.bodyFields = sanitizeBodyFields(out.bodyFields, 'bodyFields', masked)
  if (Array.isArray(out.examples)) {
    out.examples.forEach((ex, i) => {
      if (!isObjectRecord(ex)) return
      if (ex.headers) ex.headers = sanitizeHeaderRows(ex.headers, 'examples[' + i + '].headers', masked, authName)
      if (typeof ex.body === 'string') ex.body = sanitizeJsonText(ex.body, 'examples[' + i + '].body', masked, 'example')
    })
  }
  if (Array.isArray(out.assertRules)) {
    for (const rule of out.assertRules) {
      if (!isObjectRecord(rule) || typeof rule.expr !== 'string') continue
      if ((rule.type === 'header' && (isSensitiveHeaderName(rule.expr) ||
          rule.expr.toLowerCase() === authName?.toLowerCase())) ||
          (rule.type === 'jsonPath' && isSensitiveKeyName(rule.expr))) {
        rule.expected = maskLiteralString(rule.expected, 'assertRules.expected', '敏感字段断言值', 'body', masked)
      }
    }
  }
  if (typeof out.graphqlVars === 'string' && out.graphqlVars) {
    out.graphqlVars = sanitizeJsonText(out.graphqlVars, 'graphqlVars', masked, 'body')
  }
  // 6) 协议配置（token / metadata 等）
  if (isObjectRecord(out.config)) {
    const cfg = { ...out.config } as Record<string, unknown>
    for (const [k, v] of Object.entries(cfg)) {
      const p = `config.${k}`
      if (/token|secret|password|passwd|apikey|api_key|authorization|cookie/i.test(k) && typeof v === 'string') {
        cfg[k] = maskLiteralString(v, p, `协议配置 ${k}`, 'token', masked)
      } else if (k === 'metadata' && typeof v === 'string') {
        cfg[k] = sanitizeJsonText(v, p, masked, 'header')
      }
    }
    out.config = cfg
  }
  // 7) 未识别扩展字段也按敏感键名兜底清洗
  for (const [k, v] of Object.entries(out)) {
    if (HANDLED_API_KEYS.has(k)) continue
    if (isObjectRecord(v) || Array.isArray(v)) out[k] = sanitizeJsonValue(v, k, masked)
  }
  return { api: out, masked }
}

/** 分享脱敏多条接口（路径带 apis[i] 前缀） */
export function sanitizeApisForShare(apis: unknown[]): { apis: unknown[]; masked: MaskedField[] } {
  const masked: MaskedField[] = []
  const list = Array.isArray(apis) ? apis : []
  const out = list.map((api, i) => {
    const r = sanitizeApiForShare(api)
    for (const m of r.masked) masked.push({ ...m, path: `apis[${i}].${m.path}` })
    return r.api
  })
  return { apis: out, masked }
}

function stripSafeExpressions(text: string): string {
  return String(text ?? '')
    .replace(/\{\{[^{}]+\}\}|\$\{[^{}]+\}/g, '')
    .replaceAll(SECRET_MASK, '')
}

function looksLikeSecretLiteral(v: string): boolean {
  const t = v.trim()
  if (!t || isVariableExpressionValue(t) || isShareSecretPlaceholder(t)) return false
  if (/^https?:\/\//i.test(t)) return false
  if (/^(?:application|text|multipart)\/[\w.+-]+(?:\s*;.*)?$/i.test(t)) return false
  return (
    /^[A-Za-z0-9_\-./+=]{12,}$/.test(t) &&
    /\d/.test(t) &&
    /[A-Za-z]/.test(t) &&
    /[-_./+=]/.test(t)
  )
}

/** 启发式：文本中是否疑似含硬编码凭据（仅用于风险提示，不自动改写） */
function hasSuspiciousSecretText(text: string): boolean {
  const t = stripSafeExpressions(text)
  if (!t.trim()) return false
  const patterns: RegExp[] = [
    /(?:bearer|basic)\s+[a-z0-9._~+/=-]{8,}/i,
    /(?:sk|pk|ghp|gho|ghu|ghs|ghr|xox[baprs])[-_][a-z0-9_-]{8,}/i,
    /AKIA[0-9A-Z]{12,}/,
    /-----BEGIN [A-Z ]*PRIVATE KEY-----/,
    /eyJ[a-zA-Z0-9_-]{8,}\.[a-zA-Z0-9_-]{8,}\.[a-zA-Z0-9_-]{4,}/,
    /["']?(?:password|passwd|pwd|secret|token|api[-_]?key)["']?\s*[:=]\s*["'][^"']{3,}["']/i,
    /(?:password|passwd|pwd|secret|token|api[-_]?key)\s*=\s*[A-Za-z0-9_\-+/=]{8,}/i,
    /(?:password|passwd|pwd|secret|token|api[-_]?key)\s*[:=]\s*[A-Za-z0-9_\-+/=]{12,}/i,
  ]
  if (patterns.some((re) => re.test(t))) return true
  const literals = /['"`]([^'"`\n]{8,})['"`]/g
  let m: RegExpExecArray | null
  while ((m = literals.exec(t))) {
    if (looksLikeSecretLiteral(m[1] ?? '')) return true
  }
  return false
}

/** 检查 JSON 文本中是否存在敏感键且值为字面量 */
function jsonHasLiteralSecret(text: string): boolean {
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch {
    return hasSuspiciousSecretText(text)
  }
  const walk = (v: unknown): boolean => {
    if (Array.isArray(v)) return v.some(walk)
    if (!isObjectRecord(v)) return false
    for (const [k, val] of Object.entries(v)) {
      if (isSensitiveKeyName(k)) {
        if (typeof val === 'string' && val && !isVariableExpressionValue(val) && !isShareSecretPlaceholder(val))
          return true
        if (val && typeof val === 'object' && walk(val)) return true
      } else if (walk(val)) return true
    }
    return false
  }
  return walk(parsed) || hasSuspiciousSecretText(text)
}

/**
 * 分享前预览清单：已自动脱敏字段 + 无法可靠识别、需人工确认的疑似风险项（literal:false）。
 */
export function detectShareRisks(api: unknown): MaskedField[] {
  const { masked } = sanitizeApiForShare(api)
  const risks: MaskedField[] = []
  if (!isObjectRecord(api)) return masked
  const addRisk = (path: string, label: string, kind: string) => {
    if (!risks.some((r) => r.path === path && r.kind === kind))
      risks.push({ path, label, kind, literal: false })
  }
  for (const key of ['pre', 'post', 'assert'] as const) {
    const script = (api as Record<string, unknown>)[key]
    if (typeof script === 'string' && script.trim() && hasSuspiciousSecretText(script))
      addRisk(key, '脚本疑似硬编码凭据，无法自动脱敏，请人工确认', 'script')
  }
  if (Array.isArray(api.examples)) {
    api.examples.forEach((ex, i) => {
      if (!isObjectRecord(ex)) return
      if (typeof ex.body === 'string' && ex.body.trim() && jsonHasLiteralSecret(ex.body))
        addRisk(`examples[${i}].body`, '示例正文疑似含凭据，无法自动脱敏，请人工确认', 'example')
      if (Array.isArray(ex.headers)) {
        ;(ex.headers as unknown[]).forEach((h, j) => {
          if (!Array.isArray(h)) return
          const hn = String(h[0] ?? '')
          const hv = String(h[1] ?? '')
          if (!hv) return
          if ((isSensitiveHeaderName(hn) && !isVariableExpressionValue(hv) && !isShareSecretPlaceholder(hv)) ||
            hasSuspiciousSecretText(`${hn}: ${hv}`))
            addRisk(`examples[${i}].headers[${j}]`, `示例响应头 ${hn} 疑似含凭据，请人工确认`, 'example')
        })
      }
    })
  }
  if (Array.isArray(api.headers)) {
    const safeHeaders = new Set([
      'content-type', 'accept', 'accept-language', 'accept-encoding', 'content-length', 'content-encoding',
      'host', 'connection', 'cache-control', 'pragma', 'user-agent', 'referer', 'origin',
      'x-request-id', 'x-trace-id', 'x-correlation-id', 'x-forwarded-for', 'x-real-ip',
      'if-none-match', 'if-modified-since', 'range', 'dnt', 'upgrade-insecure-requests',
    ])
    ;(api.headers as unknown[]).forEach((h, i) => {
      if (!Array.isArray(h) || h[4] === true) return
      const hn = String(h[0] ?? '')
      const hv = String(h[1] ?? '')
      if (!hn || !hv || isSensitiveHeaderName(hn)) return
      if (isVariableExpressionValue(hv) || isShareSecretPlaceholder(hv)) return
      if (!safeHeaders.has(hn.toLowerCase()))
        addRisk(`headers[${i}]`, `自定义请求头 ${hn} 含字面量，无法可靠判断是否含凭据，请人工确认`, 'header')
      else if (hasSuspiciousSecretText(`${hn}: ${hv}`))
        addRisk(`headers[${i}]`, `请求头 ${hn} 疑似含凭据，请人工确认`, 'header')
    })
  }
  if (Array.isArray(api.params)) {
    ;(api.params as unknown[]).forEach((row, i) => {
      if (!Array.isArray(row)) return
      const pn = String(row[0] ?? '')
      const pv = String(row[1] ?? '')
      const pat = String(row[2] ?? '')
      if (!pn || !pv || pat.toLowerCase() === 'cookie' || isSensitiveParamName(pn)) return
      if (!isVariableExpressionValue(pv) && !isShareSecretPlaceholder(pv) && hasSuspiciousSecretText(`${pn}=${pv}`))
        addRisk(`params[${i}]`, `参数 ${pn} 疑似含凭据，请人工确认`, 'param')
    })
  }
  if (typeof api.body === 'string' && api.body.trim()) {
    let jsonOk = false
    try { JSON.parse(api.body); jsonOk = true } catch { jsonOk = false }
    if (!jsonOk && api.bodyType !== 'form-urlencoded' && hasSuspiciousSecretText(api.body))
      addRisk('body', '请求体为非 JSON 文本且疑似含凭据，请人工确认', 'body')
  }
  if (isObjectRecord(api.config)) {
    const meta = api.config.metadata
    if (typeof meta === 'string' && meta.trim() && jsonHasLiteralSecret(meta))
      addRisk('config.metadata', 'metadata 疑似含凭据，请人工确认', 'header')
    const args = api.config.args
    if (Array.isArray(args) && args.some((a) => typeof a === 'string' && hasSuspiciousSecretText(a)))
      addRisk('config.args', '启动参数疑似含凭据，请人工确认', 'script')
  }
  if (typeof api.message === 'string' && api.message.trim() && hasSuspiciousSecretText(api.message))
    addRisk('message', '消息草稿疑似含凭据，请人工确认', 'body')
  return [...masked, ...risks]
}

/** 导入分享文件时：把占位符凭据置空并记录路径（不把占位符当真实密钥恢复） */
export function stripSharePlaceholdersForImport(api: unknown): { api: unknown; cleared: string[] } {
  const cleared: string[] = []
  if (!isObjectRecord(api)) return { api, cleared }
  const out = cloneJson(api) as Record<string, unknown>
  const blank = (v: unknown, path: string): unknown => {
    if (typeof v !== 'string') return v
    if (isShareSecretPlaceholder(v)) {
      cleared.push(path)
      return ''
    }
    return v
  }
  if (typeof out.token === 'string') out.token = blank(out.token, 'token') as string
  if (isObjectRecord(out.authConfig)) {
    const cfg = { ...out.authConfig } as Record<string, unknown>
    for (const [k, v] of Object.entries(cfg)) {
      if (!isSensitiveAuthKey(k)) continue
      if (typeof v === 'string') {
        cfg[k] = blank(v, `authConfig.${k}`)
      } else if (isObjectRecord(v)) {
        const nested = { ...v } as Record<string, unknown>
        for (const [nk, nv] of Object.entries(nested)) {
          if (typeof nv === 'string') nested[nk] = blank(nv, `authConfig.${k}.${nk}`)
          else if (!NON_SECRET_KEY_RE.test(nk)) nested[nk] = v
        }
        cfg[k] = nested
      }
    }
    out.authConfig = cfg
  }
  if (Array.isArray(out.headers)) {
    out.headers = (out.headers as unknown[]).map((row, i) => {
      if (!Array.isArray(row)) return row
      const copy = row.slice() as unknown[]
      if (typeof copy[0] === 'string' && isSensitiveHeaderName(copy[0]) && typeof copy[1] === 'string')
        copy[1] = blank(copy[1], `headers[${i}]`)
      return copy
    })
  }
  if (Array.isArray(out.params)) {
    out.params = (out.params as unknown[]).map((row, i) => {
      if (!Array.isArray(row)) return row
      const copy = row.slice() as unknown[]
      const at = typeof copy[2] === 'string' ? copy[2].toLowerCase() : ''
      if (typeof copy[0] === 'string' && (at === 'cookie' || isSensitiveParamName(copy[0])) && typeof copy[1] === 'string')
        copy[1] = blank(copy[1], `params[${i}]`)
      return copy
    })
  }
  if (Array.isArray(out.bodyFields)) {
    out.bodyFields = (out.bodyFields as unknown[]).map((row, i) => {
      if (!Array.isArray(row)) return row
      const copy = row.slice() as unknown[]
      if (typeof copy[0] === 'string' && isSensitiveParamName(copy[0]) && typeof copy[1] === 'string')
        copy[1] = blank(copy[1], `bodyFields[${i}]`)
      return copy
    })
  }
  if (typeof out.body === 'string' && out.body.trim()) {
    if (isShareSecretPlaceholder(out.body)) {
      out.body = blank(out.body, 'body')
    } else {
      try {
        const parsed = JSON.parse(out.body) as unknown
        const walk = (v: unknown, p: string): unknown => {
          if (Array.isArray(v)) return v.map((x, i) => walk(x, `${p}[${i}]`))
          if (!isObjectRecord(v)) return v
          const o: Record<string, unknown> = {}
          for (const [k, val] of Object.entries(v)) {
            if (isSensitiveKeyName(k)) {
              if (typeof val === 'string') o[k] = blank(val, `${p}.${k}`)
              else o[k] = walk(val, `${p}.${k}`)
            } else o[k] = walk(val, `${p}.${k}`)
          }
          return o
        }
        const clean = walk(parsed, 'body')
        if (cleared.some((c) => c.startsWith('body.')))
          out.body = /\n/.test(out.body) ? JSON.stringify(clean, null, 2) : JSON.stringify(clean)
      } catch {
        /* 非 JSON 保留原文 */
      }
    }
  }
  if (typeof out.graphqlVars === 'string' && out.graphqlVars.trim()) {
    try {
      const parsed = JSON.parse(out.graphqlVars) as unknown
      const walk = (v: unknown, p: string): unknown => {
        if (Array.isArray(v)) return v.map((x, i) => walk(x, `${p}[${i}]`))
        if (!isObjectRecord(v)) return v
        const o: Record<string, unknown> = {}
        for (const [k, val] of Object.entries(v)) {
          if (isSensitiveKeyName(k) && typeof val === 'string') o[k] = blank(val, `${p}.${k}`)
          else o[k] = walk(val, `${p}.${k}`)
        }
        return o
      }
      const clean = walk(parsed, 'graphqlVars')
      if (cleared.some((c) => c.startsWith('graphqlVars.'))) out.graphqlVars = JSON.stringify(clean)
    } catch {
      /* ignore */
    }
  }
  if (typeof out.url === 'string') {
    out.url = out.url
      .replace(/([a-z][a-z0-9+.-]*:\/\/)([^/@\s]+)@/gi, (whole, scheme: string, userinfo: string) => {
        if (!isShareSecretPlaceholder(userinfo) && !isShareSecretPlaceholder(decodeURIComponent(userinfo))) return whole
        cleared.push('url')
        return `${scheme}`
      })
      .replace(/([?&])([^=&#?\s]+)=([^&#]*)/g, (whole, sep: string, rk: string, rv: string) => {
        if (!isShareSecretPlaceholder(rv)) return whole
        cleared.push('url')
        return `${sep}${rk}=`
      })
  }
  if (isObjectRecord(out.config) && typeof out.config.token === 'string')
    out.config = { ...out.config, token: blank(out.config.token, 'config.token') }
  return { api: out, cleared }
}

/** 代码生成等场景：对已构造请求再次按敏感头 / JSON body / URL 兜底脱敏 */
export function sanitizeRequestForShare<
  T extends {
    url?: string
    headers?: [string, string][]
    body?: string
    bodyType?: string
    bodyFields?: unknown
  },
>(req: T): T {
  const masked: MaskedField[] = []
  const out = { ...req } as T & Record<string, unknown>
  for (const key of ['binaryBase64', 'binaryFileName', 'binaryFilePath', 'token']) delete out[key]
  if (Array.isArray(req.headers)) {
    out.headers = req.headers.map(([k, v]) => {
      if (isSensitiveHeaderName(k) && typeof v === 'string')
        return [k, maskLiteralString(v, 'headers', k, 'header', masked)] as [string, string]
      return [k, displayUrl(v)] as [string, string]
    })
  }
  if (typeof req.url === 'string') out.url = sanitizeUrlString(req.url, 'url', masked) as string
  if (typeof req.body === 'string' && req.body) {
    if (req.bodyType === 'form-urlencoded' && req.body.includes('=')) {
      out.body = req.body.replace(/(^|&)([^=&]+)=([^&]*)/g, (whole, sep: string, rk: string, rv: string) => {
        let key = rk
        try { key = decodeURIComponent(rk) } catch { /* keep */ }
        if (!isSensitiveParamName(key)) return sep + rk + '=' + sanitizeUrlString(rv, 'body', masked)
        if (!rv) return whole
        if (isVariableExpressionValue(rv) || isShareSecretPlaceholder(rv)) return whole
        return `${sep}${rk}=${SHARE_SECRET_PLACEHOLDER}`
      })
    } else {
      out.body = sanitizeJsonText(req.body, 'body', masked, 'body')
    }
  }
  if (Array.isArray(req.bodyFields)) {
    out.bodyFields = sanitizeBodyFields(req.bodyFields, 'bodyFields', masked)
  }
  return out as T
}

/** 通用深度清洗：敏感键字符串值替换为占位符；secret 标记变量脱敏 */
function genericSanitize(value: unknown, masked: MaskedField[] = [], depth = 0): unknown {
  if (depth > 30) return value
  if (Array.isArray(value)) return value.map((v) => genericSanitize(v, masked, depth + 1))
  if (!isObjectRecord(value)) return value
  if (value.secret === true && typeof value.value === 'string' && 'key' in value) {
    return { ...value, value: maskLiteralString(value.value, String(value.key ?? 'value'), String(value.key ?? '变量'), 'variable', masked) }
  }
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(value)) {
    if (/^(?:url|maskedUrl|finalUrl|location)$/i.test(k) && typeof v === 'string') {
      out[k] = sanitizeUrlString(v, k, masked)
    } else if (k === 'auth' && typeof v === 'string') {
      out[k] = v // 认证方式名称
    } else if (isSensitiveKeyName(k) && typeof v === 'string') {
      out[k] = maskLiteralString(v, k, k, 'auth', masked)
    } else if (
      isSensitiveKeyName(k) &&
      typeof v !== 'boolean' &&
      typeof v !== 'number' &&
      v &&
      typeof v === 'object'
    ) {
      out[k] = maskDeepAllStrings(v, k, k, 'auth', masked)
    } else {
      out[k] = genericSanitize(v, masked, depth + 1)
    }
  }
  return out
}

function sanitizeActionBlocks(blocks: unknown): unknown {
  if (!Array.isArray(blocks)) return cloneJson(blocks)
  return blocks.map((b) => {
    if (!isObjectRecord(b)) return cloneJson(b)
    const out = genericSanitize(b) as Record<string, unknown>
    if (out.type === 'setVar' && typeof out.key === 'string' && isSensitiveParamName(out.key) && typeof out.value === 'string') {
      out.value = maskLiteralString(out.value, `actions.${out.key}`, out.key, 'variable', [])
    }
    return out
  })
}

export function sanitizeCollectionConfigSeg(raw: unknown, prefix: string): unknown {
  if (!isObjectRecord(raw)) return cloneJson(raw)
  const out = genericSanitize(raw) as Record<string, unknown>
  const masked: MaskedField[] = []
  if (typeof out.token === 'string') out.token = maskLiteralString(out.token, `${prefix}.token`, '认证 Token', 'token', masked)
  if (out.authConfig !== undefined) out.authConfig = sanitizeAuthConfig(out.authConfig, `${prefix}.authConfig`, masked)
  const authName = isObjectRecord(out.authConfig) && typeof out.authConfig.apiKeyName === 'string'
    ? out.authConfig.apiKeyName : undefined
  if (out.headers !== undefined) out.headers = sanitizeHeaderRows(out.headers, `${prefix}.headers`, masked, authName)
  if (out.query !== undefined) out.query = sanitizeParamRows(out.query, `${prefix}.query`, masked, authName)
  if (out.variables !== undefined) out.variables = sanitizeVariableRows(out.variables, `${prefix}.variables`, masked)
  if (out.preActions !== undefined) out.preActions = sanitizeActionBlocks(out.preActions)
  if (out.postActions !== undefined) out.postActions = sanitizeActionBlocks(out.postActions)
  if (isObjectRecord(out.folderConfigs)) {
    const folders: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(out.folderConfigs))
      folders[k] = sanitizeCollectionConfigSeg(v, `${prefix}.folderConfigs.${k}`)
    out.folderConfigs = folders
  }
  return out
}

/** 清洗 workbench 类快照（items / collection / 历史等） */
function sanitizeWorkbenchSeg(raw: unknown, prefix: string): unknown {
  if (!isObjectRecord(raw)) return cloneJson(raw)
  const out = genericSanitize(raw) as Record<string, unknown>
  if (Array.isArray(out.items)) out.items = sanitizeApisForShare(out.items).apis
  if (Array.isArray(out.apis)) out.apis = sanitizeApisForShare(out.apis).apis
  if (Array.isArray(out.history)) {
    // A legacy snapshot may predate redirect masking. Never resolve it by a mutable index.
    const names = new Map<string, string>()
    for (const item of Array.isArray(out.items) ? out.items : []) {
      if (isObjectRecord(item) && typeof item.id === 'string' && isObjectRecord(item.authConfig)
          && typeof item.authConfig.apiKeyName === 'string') names.set(item.id, item.authConfig.apiKeyName)
    }
    for (const row of out.history) {
      if (!Array.isArray(row) || !isObjectRecord(row[4])) continue
      const snap = row[4]
      const key = names.get(String(snap.apiId))
      for (const entry of [snap, ...(Array.isArray(snap.redirects) ? snap.redirects : [])]) {
        if (!isObjectRecord(entry)) continue
        for (const field of ['url', 'maskedUrl', 'finalUrl', 'location'])
          if (typeof entry[field] === 'string') entry[field] = displayUrl(entry[field], key)
      }
    }
  }
  if (out.collection !== undefined) out.collection = sanitizeCollectionConfigSeg(out.collection, `${prefix}.collection`)
  return out
}

function sanitizeProjectSeg(raw: unknown): unknown {
  if (!isObjectRecord(raw)) return cloneJson(raw)
  const out = genericSanitize(raw) as Record<string, unknown>
  if (Array.isArray(out.envs)) {
    out.envs = out.envs.map((env, i) => {
      if (Array.isArray(env)) return env.slice()
      if (!isObjectRecord(env)) return env
      const e = { ...env } as Record<string, unknown>
      if (Array.isArray(e.vars)) e.vars = sanitizeVariableRows(e.vars, `project.envs[${i}].vars`, [])
      return e
    })
  }
  if (Array.isArray(out.globalVars)) out.globalVars = sanitizeVariableRows(out.globalVars, 'project.globalVars', [])
  return out
}

function sanitizeDesktopNetSeg(raw: unknown): unknown {
  if (!isObjectRecord(raw)) return cloneJson(raw)
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(raw)) {
    const l = k.toLowerCase()
    // 去掉 PFX 密码、代理认证等凭据
    if (/(password|passwd|pwd|secret|token|credential)/.test(l)) continue
    if (/^proxy.*(auth|user)/.test(l) || l === 'auth' || l === 'proxyheaders') continue
    // 去掉本机路径与最近工作区
    if (/(path|paths|dir|directory|workspace|workspaces|recent)/.test(l)) continue
    if (l === 'proxyurl' && typeof v === 'string') {
      out[k] = v.replace(/^([a-z][a-z0-9+.-]*:\/\/)[^/@\s]+@/i, '$1')
      continue
    }
    out[k] = genericSanitize(v)
  }
  return out
}

/**
 * 本地备份清洗：返回新对象，不修改入参。
 * 处理 workbench.v1 / project.v2 / desktop.net.v1 / branches.v1 / scenarios.v1 与未知域。
 */
export function sanitizeLocalBackup(obj: Record<string, unknown>): Record<string, unknown> {
  if (!isObjectRecord(obj)) return {} as Record<string, unknown>
  const out: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(obj)) {
    if (key === '$schema' || key === 'exportedAt') {
      out[key] = value
      continue
    }
    if (key === 'workbench.v1') {
      out[key] = sanitizeWorkbenchSeg(value, 'workbench.v1')
      continue
    }
    if (key === 'project.v2' || key === 'project.v1') {
      out[key] = sanitizeProjectSeg(value)
      continue
    }
    if (key === 'desktop.net.v1') {
      out[key] = sanitizeDesktopNetSeg(value)
      continue
    }
    if (key === 'branches.v1') {
      if (!isObjectRecord(value)) {
        out[key] = cloneJson(value)
        continue
      }
      const b = genericSanitize(value) as Record<string, unknown>
      if (Array.isArray(b.branches)) {
        b.branches = (b.branches as unknown[]).map((entry, i) => {
          if (!isObjectRecord(entry)) return entry
          const e = { ...entry } as Record<string, unknown>
          if (isObjectRecord(e.apis)) {
            e.apis = sanitizeWorkbenchSeg(e.apis, `branches.v1.branches[${i}].apis`)
          }
          return e
        })
      }
      out[key] = b
      continue
    }
    if (key === 'scenarios.v1') {
      out[key] = genericSanitize(value)
      continue
    }
    // 未知键位：不保留敏感键中的凭据
    out[key] = genericSanitize(value)
  }
  return out
}
