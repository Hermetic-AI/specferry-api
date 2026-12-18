/**
 * SecretRef（密钥引用）稳定 API：
 * - 业务数据（环境变量 / 接口认证 / 集合配置 / 工作区文件 / 备份）中只保存
 *   `sfsecret:<key>` 引用；真实值经桌面端 safeStorage（preload secrets）读写。
 * - 内存缓存：运行时同步解析（resolveRef），async 初始化（initSecrets）批量读入。
 * - Web 端 / safeStorage 不可用：不产生引用（保持明文并由界面诚实标注），
 *   仅当前会话内存缓存可用。
 * - 本文件导出被其他 Agent（执行层 / 格式 / 工作区 / 项目设置）依赖，命名保持稳定。
 */
import { desktopApi } from '@/desktop'
import { isPlaceholderSecretValue } from '@/vars/mask'

export const SECRET_REF_PREFIX = 'sfsecret:'

const VAR_EXPR_RE = /\{\{[\s\S]*?\}\}/

/** 内存密钥缓存：key -> 明文（仅本次渲染进程会话） */
const cache = new Map<string, string>()

/** safeStorage 可用性缓存（null = 尚未探测） */
let availability: boolean | null = null
let probing: Promise<boolean> | null = null
let lastProbeAt = 0
const PROBE_TTL_MS = 15_000

function secretApi() {
  const d = desktopApi()
  return d && d.secrets ? d.secrets : null
}

/** 同步读取当前缓存的可用性（null = 未探测；供序列化热路径判断） */
export function secretsAvailability(): boolean | null {
  return availability
}

/** 同步判断当前是否可安全写入 safeStorage（已探测为可用） */
export function secretsUsableSync(): boolean {
  return availability === true && !!secretApi()
}

/** 探测系统安全密钥存储是否可用（带短 TTL 缓存；不抛异常） */
export async function secretsAvailable(): Promise<boolean> {
  if (availability !== null && Date.now() - lastProbeAt < PROBE_TTL_MS) return availability
  if (probing) return probing
  const api = secretApi()
  if (!api) {
    availability = false
    lastProbeAt = Date.now()
    return false
  }
  probing = (async () => {
    let ok = false
    try {
      ok = !!(await api.available())
    } catch {
      ok = false
    }
    availability = ok
    lastProbeAt = Date.now()
    probing = null
    return ok
  })()
  return probing
}

/** 强制重新探测可用性（设置页状态刷新 / 迁移前调用） */
export async function refreshSecretsAvailability(): Promise<boolean> {
  availability = null
  lastProbeAt = 0
  probing = null
  return secretsAvailable()
}

/** 是否为 SecretRef 字符串 */
export function isSecretRef(v: unknown): v is string {
  return (
    typeof v === 'string' &&
    v.startsWith(SECRET_REF_PREFIX) &&
    v.length > SECRET_REF_PREFIX.length
  )
}

/** 由 key 构造 SecretRef 字符串 */
export function makeSecretRef(key: string): string {
  const k = String(key ?? '').replace(/^sfsecret:/, '')
  return SECRET_REF_PREFIX + k
}

/** 生成稳定密钥 key（按段拼接，去除每段中的冒号避免歧义） */
export function secretKeyFor(parts: (string | number)[]): string {
  return parts
    .map((p) =>
      String(p ?? '')
        .replace(/:/g, '_')
        .trim(),
    )
    .filter((p) => p.length > 0)
    .join(':')
}

/** 从 SecretRef 中取出 key（非 ref 返回空串） */
export function secretKeyFromRef(ref: string): string {
  return isSecretRef(ref) ? ref.slice(SECRET_REF_PREFIX.length) : ''
}

/** 批量读取密钥到内存缓存（去重、逐项容错；已缓存的 key 不重复读取） */
export async function initSecrets(keys: string[]): Promise<void> {
  const api = secretApi()
  if (!api) return
  const list = [...new Set(keys.filter((k) => typeof k === 'string' && k && !cache.has(k)))]
  if (!list.length) return
  await Promise.all(
    list.map(async (key) => {
      try {
        const value = await api.get(key)
        if (typeof value === 'string') cache.set(key, value)
      } catch {
        /* 单项读取失败不影响其余密钥 */
      }
    }),
  )
}

/** 读取内存缓存中的密钥（未缓存返回 undefined） */
export function getCachedSecret(key: string): string | undefined {
  return cache.get(key)
}

/** 仅内存写入（不落盘；用于会话级密钥 / 测试替身） */
export function setCachedSecret(key: string, value: string): void {
  if (!key) return
  if (value === '' || value === undefined || value === null) cache.delete(key)
  else cache.set(key, value)
}

/**
 * 写入密钥：仅桌面且 safeStorage 可用时落盘并缓存，返回 true 表示可用 SecretRef 替代明文；
 * 否则只写内存缓存并返回 false（绝不写明文文件）。
 */
export async function storeSecret(key: string, value: string): Promise<boolean> {
  if (!key) return false
  if (value) cache.set(key, value)
  else cache.delete(key)
  const api = secretApi()
  if (!api) return false
  const okAvail = await secretsAvailable()
  if (!okAvail) return false
  try {
    const ok = await api.set(key, value)
    if (!ok) availability = false
    return !!ok
  } catch {
    return false
  }
}

/**
 * 同步版本写入（热路径：序列化时立即得到是否可替换为引用）。
 * 只有已确认 safeStorage 可用时才返回 true；写入异步进行，失败时保留内存缓存并降级可用性。
 */
export function storeSecretSync(key: string, value: string): boolean {
  if (!key) return false
  const api = secretApi()
  if (!api || !secretsUsableSync()) return false
  if (value) cache.set(key, value)
  else cache.delete(key)
  try {
    void api
      .set(key, value)
      .then((ok) => {
        if (!ok) availability = false
      })
      .catch(() => {
        /* 保留会话内缓存；后续 reload 将提示缺失 */
      })
  } catch {
    return false
  }
  return true
}

/** 删除密钥（缓存与 safeStorage；失败静默） */
export async function removeSecret(key: string): Promise<void> {
  if (!key) return
  cache.delete(key)
  const api = secretApi()
  if (!api) return
  try {
    await api.remove(key)
  } catch {
    /* ignore */
  }
}

/** 解析 SecretRef：非 ref 原样返回；ref 返回缓存值（缺失返回空串，不把占位符当日志/真实值发出） */
export function resolveRef(ref: string): string {
  if (!isSecretRef(ref)) return ref
  return cache.get(ref.slice(SECRET_REF_PREFIX.length)) ?? ''
}

/** 递归收集对象/数组中出现的所有 SecretRef 字符串（去重） */
export function collectRefs(obj: unknown): string[] {
  const out = new Set<string>()
  const walk = (v: unknown): void => {
    if (typeof v === 'string') {
      if (isSecretRef(v)) out.add(v)
      return
    }
    if (!v || typeof v !== 'object') return
    if (Array.isArray(v)) {
      for (const x of v) walk(x)
      return
    }
    for (const x of Object.values(v as Record<string, unknown>)) walk(x)
  }
  walk(obj)
  return [...out]
}

/** 收集 SecretRef 对应的 key（无前缀，可直接传给 initSecrets） */
export function collectRefKeys(obj: unknown): string[] {
  return [...new Set(collectRefs(obj).map((r) => r.slice(SECRET_REF_PREFIX.length)))]
}

/** 扫描对象/数组中缺失（内存缓存没有值）的密钥 key 列表 */
export function scanMissingRefs(obj: unknown): string[] {
  return collectRefKeys(obj).filter((k) => !cache.has(k))
}

/** 深度替换所有字符串（返回新对象，不修改入参） */
export function replaceStringsDeep<T>(obj: T, fn: (s: string) => string): T {
  const walk = (v: unknown): unknown => {
    if (typeof v === 'string') return fn(v)
    if (Array.isArray(v)) return v.map(walk)
    if (v && typeof v === 'object') {
      if (v instanceof Date) return v
      const out: Record<string, unknown> = {}
      for (const [k, val] of Object.entries(v as Record<string, unknown>)) out[k] = walk(val)
      return out
    }
    return v
  }
  return walk(obj) as T
}

/** 深度克隆 JSON 结构 */
function cloneDeep<T>(v: T): T {
  if (Array.isArray(v)) return v.map((x) => cloneDeep(x)) as unknown as T
  if (v && typeof v === 'object') {
    if (v instanceof Date) return new Date(v.getTime()) as unknown as T
    const out: Record<string, unknown> = {}
    for (const [k, val] of Object.entries(v as Record<string, unknown>)) out[k] = cloneDeep(val)
    return out as T
  }
  return v
}

export interface SecretStoreOptions {
  /** 自定义存储回调：返回 true 表示该值已被安全保存，可用引用替代原文 */
  store?: (key: string, value: string) => boolean
  /** 是否连 authConfig.username 一并保护（默认 false） */
  protectUsername?: boolean
}

const SENSITIVE_AUTH_FIELDS = [
  'password',
  'token',
  'apiKey',
  'apiKeyValue',
  'value',
  'jwtToken',
  'jwtSecret',
  'oauth2Token',
] as const

const SENSITIVE_HEADER_NAMES = new Set([
  'authorization',
  'proxy-authorization',
  'cookie',
  'set-cookie',
  'x-api-key',
  'x-auth-token',
  'x-access-token',
  'api-key',
  'x-token',
  'x-csrf-token',
  'x-xsrf-token',
])

function isSensitiveHeaderName(name: string): boolean {
  const n = name.trim().toLowerCase()
  if (!n) return false
  if (SENSITIVE_HEADER_NAMES.has(n)) return true
  return /(?:^|[-_])(token|secret|password|passwd|apikey|api-key|authorization|cookie)(?:$|[-_])/.test(
    n,
  )
}

function isVarExpr(value: string): boolean {
  return VAR_EXPR_RE.test(value)
}

function canProtectValue(value: unknown): value is string {
  return (
    typeof value === 'string' &&
    value.length > 0 &&
    value.trim().length > 0 &&
    !isSecretRef(value) &&
    !isPlaceholderSecretValue(value) &&
    !isVarExpr(value)
  )
}

interface ProtectCtx {
  store: (key: string, value: string) => boolean
  protectedCount: number
  protectUsername: boolean
}

function tryProtect(
  ctx: ProtectCtx,
  key: string,
  value: unknown,
): string | null {
  if (!canProtectValue(value)) return null
  let ok = false
  try {
    ok = ctx.store(key, value) === true
  } catch {
    ok = false
  }
  if (!ok) return null
  // 确保当前会话可立即解析（外部自定义 store 可能只落盘未写缓存）
  if (!cache.has(key)) cache.set(key, value)
  ctx.protectedCount += 1
  return makeSecretRef(key)
}

function normalizeName(v: unknown): string {
  return String(v ?? '')
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, '_')
}

/** 保护 ParamRow 元组或对象行（headers / query）中的敏感字面量 */
function protectHeaderRows(
  ctx: ProtectCtx,
  rows: unknown,
  scope: string,
  field: string,
): void {
  if (!Array.isArray(rows)) return
  rows.forEach((row, idx) => {
    if (Array.isArray(row)) {
      const name = String(row[0] ?? '')
      const at = String(row[2] ?? 'Header').toLowerCase()
      const loc = field === 'headers' ? 'header' : at
      if (loc !== 'header' && loc !== 'cookie') return
      if (!isSensitiveHeaderName(name)) return
      if (!canProtectValue(row[1])) return
      const key = secretKeyFor([scope, `${field}.${idx}.${normalizeName(name) || 'header'}`])
      const ref = tryProtect(ctx, key, row[1])
      if (ref) row[1] = ref
      return
    }
    if (row && typeof row === 'object') {
      const o = row as Record<string, unknown>
      const name = String(o.name ?? o.key ?? '')
      const locRaw = String(o.in ?? o.location ?? o.at ?? (field === 'headers' ? 'Header' : 'Query')).toLowerCase()
      if (locRaw !== 'header' && locRaw !== 'cookie') return
      if (!isSensitiveHeaderName(name)) return
      if (!canProtectValue(o.value)) return
      const key = secretKeyFor([scope, `${field}.${idx}.${normalizeName(name) || 'header'}`])
      const ref = tryProtect(ctx, key, o.value)
      if (ref) o.value = ref
    }
  })
}

/** 保护 variables 行（集合 / 目录变量）中标记 secret 的字面量 */
function protectVariableRows(
  ctx: ProtectCtx,
  rows: unknown,
  scope: string,
  field: string,
): void {
  if (!Array.isArray(rows)) return
  rows.forEach((row, idx) => {
    if (!row || typeof row !== 'object') return
    const o = row as Record<string, unknown>
    const isSecret = o.secret === true || o.type === 'secret'
    if (!isSecret) return
    const keyName = String(o.key ?? idx)
    const key = secretKeyFor([scope, `${field}.${idx}.${normalizeName(keyName) || 'var'}`])
    const ref = tryProtect(ctx, key, o.value)
    if (ref) o.value = ref
  })
}

/** 保护 authConfig 中的敏感字面量 */
function protectAuthConfig(
  ctx: ProtectCtx,
  ac: unknown,
  scope: string,
  prefix = 'authConfig',
): void {
  if (!ac || typeof ac !== 'object' || Array.isArray(ac)) return
  const o = ac as Record<string, unknown>
  for (const f of SENSITIVE_AUTH_FIELDS) {
    if (!(f in o)) continue
    const ref = tryProtect(ctx, secretKeyFor([scope, `${prefix}.${f}`]), o[f])
    if (ref) o[f] = ref
  }
  if (ctx.protectUsername && typeof o.username === 'string') {
    const ref = tryProtect(ctx, secretKeyFor([scope, `${prefix}.username`]), o.username)
    if (ref) o.username = ref
  }
}

/**
 * 保护接口数组中的敏感字面量：深拷贝后通过 store(key,value) 写入安全存储并替换为 SecretRef；
 * 值本身是 {{变量}} 表达式或 store 返回 false 时保持原文（Web 明文，由界面诚实标注）。
 */
export function apiSecretFieldsToRefs(
  apis: unknown[],
  opts?: { store?: (key: string, value: string) => boolean; protectUsername?: boolean },
): { apis: unknown[]; protectedCount: number } {
  const ctx: ProtectCtx = {
    store: opts?.store ?? storeSecretSync,
    protectedCount: 0,
    protectUsername: opts?.protectUsername === true,
  }
  const out = (Array.isArray(apis) ? apis : []).map((raw, idx) => {
    const item = cloneDeep(raw)
    if (!item || typeof item !== 'object' || Array.isArray(item)) return item
    const o = item as Record<string, unknown>
    const apiId = typeof o.id === 'string' && o.id ? o.id : String(idx)
    const scope = secretKeyFor(['api', apiId])
    const tokenRef = tryProtect(ctx, secretKeyFor(['api', apiId, 'token']), o.token)
    if (tokenRef) o.token = tokenRef
    protectAuthConfig(ctx, o.authConfig, scope)
    protectHeaderRows(ctx, o.headers, scope, 'headers')
    protectHeaderRows(ctx, o.params, scope, 'params')
    // body / examples 不自动改写（无法可靠识别），由格式导出清单提示
    return o
  })
  return { apis: out, protectedCount: ctx.protectedCount }
}

/** 深拷贝接口数组并解析其中所有 SecretRef（缺失为空串并可选记录 missing keys） */
export function hydrateApisSecrets<T = unknown>(
  apis: T[],
  opts?: { missing?: string[] },
): T[] {
  return replaceStringsDeep(Array.isArray(apis) ? apis : [], (s) => {
    if (!isSecretRef(s)) return s
    const key = s.slice(SECRET_REF_PREFIX.length)
    const val = cache.get(key)
    if (val === undefined) {
      opts?.missing?.push(key)
      return ''
    }
    return val
  })
}

/**
 * 保护集合配置中的敏感字面量（token / authConfig / 公共请求头 / secret 变量 / 目录配置）。
 * 返回新对象。scope 建议传 collection id（用于生成稳定 key）。
 */
export function collectionSecretsToRefs<T>(
  collection: T,
  opts?: SecretStoreOptions & { scope?: string },
): T {
  const ctx: ProtectCtx = {
    store: opts?.store ?? storeSecretSync,
    protectedCount: 0,
    protectUsername: opts?.protectUsername === true,
  }
  const out = cloneDeep(collection)
  if (!out || typeof out !== 'object' || Array.isArray(out)) return out
  const o = out as Record<string, unknown>
  const scope = secretKeyFor(['collection', opts?.scope || 'active'])
  const protectFields = (target: Record<string, unknown>, subScope: string): void => {
    if (typeof target.token === 'string') {
      const ref = tryProtect(ctx, secretKeyFor([subScope, 'token']), target.token)
      if (ref) target.token = ref
    }
    protectAuthConfig(ctx, target.authConfig, subScope)
    protectHeaderRows(ctx, target.headers, subScope, 'headers')
    protectHeaderRows(ctx, target.query, subScope, 'query')
    protectVariableRows(ctx, target.variables, subScope, 'variables')
  }
  protectFields(o, scope)
  if (o.folderConfigs && typeof o.folderConfigs === 'object' && !Array.isArray(o.folderConfigs)) {
    const fc = o.folderConfigs as Record<string, unknown>
    for (const [path, cfg] of Object.entries(fc)) {
      if (!cfg || typeof cfg !== 'object' || Array.isArray(cfg)) continue
      protectFields(
        cfg as Record<string, unknown>,
        secretKeyFor([scope, 'folders', normalizeName(path)]),
      )
    }
  }
  return out
}

/** 解析集合配置中的所有 SecretRef（返回新对象；缺失记入 missing） */
export function hydrateCollectionSecrets<T>(
  collection: T,
  opts?: { missing?: string[] },
): T {
  return replaceStringsDeep(collection, (s) => {
    if (!isSecretRef(s)) return s
    const key = s.slice(SECRET_REF_PREFIX.length)
    const val = cache.get(key)
    if (val === undefined) {
      opts?.missing?.push(key)
      return ''
    }
    return val
  })
}

// 模块加载时在桌面端预热可用性探测（不阻塞；失败静默）
if (typeof window !== 'undefined' && desktopApi()) {
  void secretsAvailable()
}
