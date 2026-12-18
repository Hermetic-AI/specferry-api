/**
 * 密钥脱敏工具（纯函数）：
 * - secret 标记仅用于界面掩码与导出 / 日志 / 报告脱敏，浏览器本地仍为明文保存（非加密）。
 * - 导出占位值 SECRET_MASK 在导入时视为「占位值」，不覆盖本地真实值。
 */
export const SECRET_MASK = '********'

const PLACEHOLDER_VALUES = new Set([
  SECRET_MASK,
  '********',
  '******',
  '<secret>',
  '<masked>',
  '***',
])

/** 是否为导出 / 迁移用的占位值（导入时不得覆盖本地真值） */
export function isPlaceholderSecretValue(v: unknown): boolean {
  if (typeof v !== 'string') return false
  const t = v.trim()
  return PLACEHOLDER_VALUES.has(t) || /^\*{3,}$/.test(t)
}

/** 将文本中出现的密钥明文替换为掩码（最长优先，避免子串泄漏） */
export function maskText(text: string, secrets: Iterable<string>): string {
  let out = String(text ?? '')
  if (!out) return out
  const list = [...new Set(secrets)]
    .filter((s) => typeof s === 'string' && s.length >= 2)
    .sort((a, b) => b.length - a.length)
  for (const s of list) out = out.split(s).join(SECRET_MASK)
  return out
}

/** 从任意数据中收集 secret 变量的值（用于日志 / 预览脱敏） */
export function collectSecretValues(value: unknown, out: string[] = []): string[] {
  if (!value || typeof value !== 'object') return out
  if (Array.isArray(value)) {
    for (const item of value) collectSecretValues(item, out)
    return out
  }
  const o = value as Record<string, unknown>
  if (o.secret === true && typeof o.value === 'string' && o.value && !isPlaceholderSecretValue(o.value))
    out.push(o.value)
  for (const k of Object.keys(o)) {
    if (k === 'value' && o.secret === true) continue
    const v = o[k]
    if (v && typeof v === 'object') collectSecretValues(v, out)
  }
  return out
}

/**
 * 递归脱敏：把形如 EnvVar（{ key, value, secret: true }）的对象中的 value 替换为掩码。
 * 返回新对象（不修改入参）。
 */
export function maskSecretsDeep<T>(value: T): T {
  if (value === null || value === undefined) return value
  if (Array.isArray(value)) return value.map((v) => maskSecretsDeep(v)) as unknown as T
  if (typeof value !== 'object') return value
  const src = value as Record<string, unknown>
  if (src.secret === true && typeof src.value === 'string' && 'key' in src) {
    return { ...src, value: src.value ? SECRET_MASK : '' } as unknown as T
  }
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(src)) {
    if (typeof v === 'string' && SECRET_AUTH_FIELDS.has(k) && v) {
      out[k] = SECRET_MASK
      continue
    }
    out[k] = maskSecretsDeep(v)
  }
  return out as T
}

/** 导出脱敏：认证配置中的凭据字段（仅在未勾选“包含密钥”时替换为掩码） */
const SECRET_AUTH_FIELDS = new Set([
  'password',
  'apiKeyValue',
  'jwtSecret',
  'jwtToken',
  'oauth2Token',
  'token',
])
