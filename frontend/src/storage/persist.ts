import { sameJson } from './merge'
export { mergeById } from './merge'
/**
 * 本地持久化工具（参考 Bruno 的 local-first：数据留在本机，不依赖服务端与账号）
 * - 真源：localStorage，键位统一 `specferry.*`；首次运行用 mocks 作种子
 * - 写入：watch + 防抖序列化；页面隐藏/关闭前强制落盘
 * - 读取损坏（版本迁移/手工改动）时回退种子，保证应用总能打开
 * - 导出默认脱敏 secret 变量；导入先校验全部数据域再写入，任一失败回滚旧状态
 */
import { watch, type WatchSource } from 'vue'
import { maskSecretsDeep, collectSecretValues, maskText, SECRET_MASK } from '@/vars/mask'
import { sanitizeLocalBackup } from '@/vars/sanitize'

const PREFIX = 'specferry.'

/** 读取持久化状态；无数据或损坏时返回种子 */
export function loadLocal<T>(key: string, seed: () => T): T {
  try {
    const raw = localStorage.getItem(PREFIX + key)
    if (raw === null) return seed()
    return JSON.parse(raw) as T
  } catch {
    return seed()
  }
}

interface WriteOutcome {
  ok: boolean
  error?: string
}

/** 每个键最近一次已知的落盘原始值（用于跨标签冲突检测） */
const lastRaw = new Map<string, string | null>()

function writeKeyDetailed(key: string, value: unknown): WriteOutcome {
  try {
    const raw = JSON.stringify(value)
    localStorage.setItem(PREFIX + key, raw)
    lastRaw.set(key, raw)
    return { ok: true }
  } catch (err) {
    return { ok: false, error: err instanceof Error ? err.message : String(err) }
  }
}

function writeKey(key: string, value: unknown): void {
  const r = writeKeyDetailed(key, value)
  if (!r.ok) {
    /* 配额满 / 无痕模式不可写：静默降级为会话内可用 */
  }
}

/** 读取原始 JSON 字符串（不存在返回 null） */
export function readRaw(key: string): string | null {
  try {
    return localStorage.getItem(PREFIX + key)
  } catch {
    return null
  }
}

/** 写入原始 JSON 字符串（返回是否成功） */
export function writeRaw(key: string, raw: string): boolean {
  try {
    localStorage.setItem(PREFIX + key, raw)
    lastRaw.set(key, raw)
    return true
  } catch {
    return false
  }
}

/** 立即写入一个存储键并同步基线（冲突解决后强制采用某一版本时使用） */
export function writeState(key: string, value: unknown): boolean {
  try {
    const raw = JSON.stringify(value)
    localStorage.setItem(PREFIX + key, raw)
    lastRaw.set(key, raw)
    return true
  } catch {
    return false
  }
}

/**
 * 读取原始 JSON：键不存在或解析失败返回 null（loadLocal 的无种子版本）。
 * 结构校验可选：传 validate 谓词时数据形状不符同样返回 null，由调用方兜底。
 */
export function readState<T>(key: string, validate?: (v: unknown) => v is T): T | null {
  try {
    const raw = localStorage.getItem(PREFIX + key)
    if (raw === null) return null
    const parsed = JSON.parse(raw) as unknown
    if (validate && !validate(parsed)) return null
    return parsed as T
  } catch {
    return null
  }
}

/** 写入单键（store 之外的少量一次性写入；常规响应式状态走 persistWatch） */
export function saveState(key: string, value: unknown): void {
  writeKey(key, value)
}

/** 删除单键（清除某个域的数据；清空全部 specferry.* 键位用 clearAll） */
export function removeState(key: string): void {
  try {
    localStorage.removeItem(PREFIX + key)
  } catch {
    /* 无痕模式等场景忽略 */
  }
}

/** 待落盘任务（pagehide / 隐藏页面前统一 flush，防抖窗口内的变更不丢） */
const pending = new Map<string, () => void>()
let flushBound = false
let pageLeaving = false
export function isPageLeaving(): boolean { return pageLeaving }

function bindFlush(): void {
  if (flushBound) return
  flushBound = true
  window.addEventListener('pagehide', () => {
    // 页面离开时不能依赖下一轮异步锁回调。
    pageLeaving = true
    try { flush() } finally { pageLeaving = false }
  })
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') flush()
  })
}

/** 注册一个待落盘任务（自定义持久化逻辑使用） */
export function registerPending(key: string, fn: () => void): void {
  bindFlush()
  pending.set(key, fn)
}

/** 取消待落盘任务 */
export function unregisterPending(key: string): void {
  pending.delete(key)
}

/** 立即落盘全部待写键 */
export function flush(): void {
  const fns = [...pending.values()]
  pending.clear()
  for (const fn of fns) fn()
}

export interface ReconcileContext {
  externalRaw: string
  baseRaw: string | null
  localValue: unknown
}

export interface ReconcileResult {
  /** 采用的结果状态（缺省采用 localValue） */
  value?: unknown
  /** 暂不写入（如等待用户解决冲突） */
  skip?: boolean
}

export interface PersistWatchOptions {
  enabled?: () => boolean
  /** 由业务统一处理手动、防抖与跨页提交 */
  commit?: () => void
  debounceMs?: number
  /**
   * 检测到其他标签已写入（externalRaw 与本标签已知基线不同）时调用。
   * 可返回合并后的状态，或 skip 暂缓本次写入。
   */
  reconcile?: (ctx: ReconcileContext) => ReconcileResult
  /** 监听 storage 事件（其他标签写入时主动触发 reconcile，默认开启） */
  watchStorage?: boolean
}

/**
 * 字段级三路选择（F-04）：相对基线只有一方改动则采用该方；
 * 双方都改记为冲突，采用外部版本并由调用方提示。
 */
export function pickField<T>(
  base: T | undefined,
  local: T | undefined,
  external: T | undefined,
): { value: T | undefined; conflict: boolean } {
  if (sameJson(local, base)) return { value: external, conflict: false }
  if (sameJson(external, base) || sameJson(local, external)) return { value: local, conflict: false }
  return { value: external, conflict: true }
}

/**
 * 防抖 watch 持久化：sources 深度变化 → debounceMs 后写 localStorage。
 * 支持跨标签冲突检测（reconcile）与 storage 事件响应。返回解除函数。
 */
export function persistWatch(
  key: string,
  sources: WatchSource[],
  serialize: () => unknown,
  debounceOrOptions: number | PersistWatchOptions = 300,
): () => void {
  bindFlush()
  const opts: PersistWatchOptions =
    typeof debounceOrOptions === 'number' ? { debounceMs: debounceOrOptions } : debounceOrOptions
  const debounceMs = opts.debounceMs ?? 300
  if (!lastRaw.has(key)) lastRaw.set(key, readRaw(key))

  const runReconcile = (externalRaw: string): void => {
    const baseRaw = lastRaw.get(key) ?? null
    const localValue = serialize()
    const r = opts.reconcile?.({ externalRaw, baseRaw, localValue })
    if (!r || r.skip) return
    const finalValue = r.value !== undefined ? r.value : localValue
    const finalRaw = JSON.stringify(finalValue)
    if (writeRaw(key, finalRaw)) lastRaw.set(key, finalRaw)
  }

  const doWrite = (): void => {
    if (opts.enabled && !opts.enabled()) return
    if (opts.commit) return opts.commit()
    const localValue = serialize()
    const localRaw = JSON.stringify(localValue)
    const baseRaw = lastRaw.get(key) ?? null
    const externalRaw = readRaw(key)
    if (opts.reconcile && externalRaw !== null && externalRaw !== baseRaw) {
      if (externalRaw !== localRaw) runReconcile(externalRaw)
      return
    }
    if (writeRaw(key, localRaw)) lastRaw.set(key, localRaw)
  }

  let timer: number | undefined
  const stop = watch(
    sources,
    () => {
      pending.set(key, doWrite)
      if (timer !== undefined) window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        timer = undefined
        const fn = pending.get(key)
        pending.delete(key)
        fn?.()
      }, debounceMs)
    },
    { deep: true },
  )

  let onStorage: ((e: StorageEvent) => void) | undefined
  if ((opts.commit || opts.reconcile) && opts.watchStorage !== false) {
    onStorage = (e: StorageEvent): void => {
      if (opts.enabled && !opts.enabled()) return
      if (e.key !== PREFIX + key || e.newValue === null) return
      if (opts.commit) return opts.commit()
      if (e.newValue === (lastRaw.get(key) ?? null)) return
      const localRaw = JSON.stringify(serialize())
      if (e.newValue === localRaw) {
        lastRaw.set(key, e.newValue)
        return
      }
      runReconcile(e.newValue)
    }
    window.addEventListener('storage', onStorage)
  }

  return () => {
    stop()
    if (timer !== undefined) window.clearTimeout(timer)
    pending.delete(key)
    if (onStorage) window.removeEventListener('storage', onStorage)
  }
}

export interface ExportAllOptions {
  /** true = 包含明文密钥（完整备份）；缺省 false = 脱敏导出 */
  includeSecrets?: boolean
}

/** 默认备份只导出已知本地域（白名单）；未知键 / 临时键 / 在线草稿不进入默认备份 */
const EXPORT_LOCAL_DOMAINS = [
  'workbench.v1',
  'project.v2',
  'models.v1',
  'branches.v1',
  'scenarios.v1',
  'desktop.net.v1',
] as const

/** desktop.net.v1 只输出与安全相关的跨机可用字段，排除本机路径 / PFX 密码 / 代理凭据 / 最近目录 */
function safeDesktopNetSettings(value: unknown): Record<string, unknown> {
  const src =
    value && typeof value === 'object' && !Array.isArray(value)
      ? (value as Record<string, unknown>)
      : {}
  const out: Record<string, unknown> = {}
  if (typeof src.proxyUrl === 'string') out.proxyUrl = src.proxyUrl
  if (typeof src.rejectUnauthorized === 'boolean')
    out.rejectUnauthorized = src.rejectUnauthorized
  if (typeof src.timeoutMs === 'number') out.timeoutMs = src.timeoutMs
  if (typeof src.mockPort === 'number') out.mockPort = src.mockPort
  return out
}

/**
 * 导出本地备份（导出前先落盘防抖窗口内的待写数据）：
 * - 仅白名单域，不输出未知键 / 临时代码键 / 在线草稿
 * - desktop.net.v1 始终只保留安全字段（不含 pfxPassword / 证书路径 / 最近目录）
 * - 默认脱敏（结构化认证 / 敏感头 / Cookie / secret 变量）；includeSecrets 仅影响业务域
 */
export function exportAll(opts: ExportAllOptions = {}): string {
  flush()
  const includeSecrets = opts.includeSecrets === true
  const rawOut: Record<string, unknown> = {
    $schema: 'specferry.local.v1',
    exportedAt: new Date().toISOString(),
  }
  for (const domain of EXPORT_LOCAL_DOMAINS) {
    const raw = readRaw(domain)
    if (raw === null) continue
    let parsed: unknown = raw
    try {
      parsed = JSON.parse(raw)
    } catch {
      /* 保留原始字符串 */
    }
    rawOut[domain] = domain === 'desktop.net.v1' ? safeDesktopNetSettings(parsed) : parsed
  }
  let out: Record<string, unknown> = rawOut
  if (!includeSecrets) {
    try {
      out = sanitizeLocalBackup(rawOut)
    } catch {
      /* 保守回退 */
    }
    out = maskSecretsDeep(out)
  }
  return JSON.stringify(out, null, 2)
}

/** 在线草稿（specferry-draft.*）单独导出；默认备份不包含（可能含在线对象敏感内容） */
export function collectDrafts(): {
  $schema: 'specferry.drafts.v1'
  exportedAt: string
  drafts: Record<string, unknown>
} {
  const drafts: Record<string, unknown> = {}
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i)
      if (!k || !k.startsWith('specferry-draft.')) continue
      const raw = localStorage.getItem(k)
      if (raw === null) continue
      let parsed: unknown = raw
      try {
        parsed = JSON.parse(raw)
      } catch {
        /* 保留原始字符串 */
      }
      drafts[k] = parsed
    }
  } catch {
    /* 无痕模式等忽略 */
  }
  return {
    $schema: 'specferry.drafts.v1',
    exportedAt: new Date().toISOString(),
    drafts,
  }
}

export interface ImportReport {
  ok: boolean
  error?: string
  /** 写入失败的存储键（相对键名） */
  failedKey?: string
  /** 已处理的存储键 */
  keys?: string[]
}

const KNOWN_DOMAINS: Record<string, (v: unknown) => string | null> = {
  'workbench.v1': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '接口集合数据不是对象'
    const o = v as Record<string, unknown>
    if (!Array.isArray(o.items)) return '接口集合缺少 items 数组'
    if (!Array.isArray(o.opened) || !Array.isArray(o.closed) || !Array.isArray(o.stars))
      return '接口集合缺少 opened/closed/stars 数组'
    if (!Array.isArray(o.history)) return '接口集合缺少 history 数组'
    for (let i = 0; i < o.items.length; i++) {
      const it = o.items[i]
      if (!it || typeof it !== 'object') return `接口第 ${i + 1} 项不是对象`
      const x = it as Record<string, unknown>
      if (typeof x.name !== 'string' || typeof x.url !== 'string')
        return `接口第 ${i + 1} 项缺少 name/url`
      if (typeof x.m !== 'string') return `接口第 ${i + 1} 项缺少方法`
    }
    if (o.collection !== undefined && (!o.collection || typeof o.collection !== 'object'))
      return '集合配置格式非法'
    return null
  },
  'project.v2': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '项目数据不是对象'
    const o = v as Record<string, unknown>
    if (o.envs !== undefined && !Array.isArray(o.envs)) return '环境列表不是数组'
    if (o.globalVars !== undefined && !Array.isArray(o.globalVars)) return '全局变量不是数组'
    if (o.notes !== undefined && (!o.notes || typeof o.notes !== 'object' || Array.isArray(o.notes)))
      return '文档说明格式非法'
    if (
      o.noteVersions !== undefined &&
      (!o.noteVersions || typeof o.noteVersions !== 'object' || Array.isArray(o.noteVersions))
    )
      return '文档说明版本格式非法'
    if (Array.isArray(o.envs)) {
      for (let i = 0; i < o.envs.length; i++) {
        const e = o.envs[i]
        if (Array.isArray(e)) {
          if (e.length < 3 || !e.every((x) => typeof x === 'string'))
            return `环境第 ${i + 1} 项旧格式非法`
        } else if (!e || typeof e !== 'object' || typeof (e as { name?: unknown }).name !== 'string')
          return `环境第 ${i + 1} 项缺少 name`
      }
    }
    return null
  },
  'project.v1': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '项目旧版数据不是对象'
    return null
  },
  'models.v1': (v) => {
    if (!Array.isArray(v)) return '模型列表不是数组'
    for (let i = 0; i < v.length; i++) {
      const m = v[i] as Record<string, unknown> | null
      if (!m || typeof m !== 'object' || typeof m.name !== 'string' || !Array.isArray(m.fields))
        return `模型第 ${i + 1} 项缺少 name/fields`
    }
    return null
  },
  'branches.v1': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '迭代分支数据不是对象'
    const o = v as Record<string, unknown>
    if (!Array.isArray(o.branches)) return '分支列表不是数组'
    for (let i = 0; i < o.branches.length; i++) {
      const b = o.branches[i] as Record<string, unknown> | null
      if (!b || typeof b !== 'object' || typeof b.id !== 'string' || typeof b.name !== 'string')
        return `分支第 ${i + 1} 项缺少 id/name`
      const apis = b.apis as Record<string, unknown> | undefined
      if (!apis || typeof apis !== 'object' || !Array.isArray(apis.items))
        return `分支第 ${i + 1} 项缺少接口快照`
    }
    return null
  },
  'scenarios.v1': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '场景数据不是对象'
    const o = v as Record<string, unknown>
    if (!Array.isArray(o.scenarios)) return '场景列表不是数组'
    for (let i = 0; i < o.scenarios.length; i++) {
      const s = o.scenarios[i] as Record<string, unknown> | null
      if (!s || typeof s !== 'object' || typeof s.name !== 'string' || !Array.isArray(s.steps))
        return `场景第 ${i + 1} 项缺少 name/steps`
    }
    return null
  },
  'desktop.net.v1': (v) => {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return '桌面网络设置不是对象'
    return null
  },
}

/**
 * 导入备份：先校验全部数据域，任一写入失败时回滚旧状态并返回 false。
 * 可选传入 report 获取具体失败原因 / 失败键。
 */
export function importAll(json: string, report?: ImportReport): boolean {
  const fail = (error: string, failedKey?: string): false => {
    if (report) {
      report.ok = false
      report.error = error
      report.failedKey = failedKey
    }
    return false
  }
  let obj: unknown
  try {
    obj = JSON.parse(json)
  } catch (e) {
    return fail('不是合法 JSON：' + (e instanceof Error ? e.message : String(e)))
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj))
    return fail('备份根节点应为对象')
  const root = obj as Record<string, unknown>
  if (root.$schema !== 'specferry.local.v1')
    return fail('文件不是 SpecFerry 备份（$schema 不匹配）')

  const entries: [string, unknown][] = []
  for (const [k, v] of Object.entries(root)) {
    if (k === '$schema' || k === 'exportedAt') continue
    const validator = KNOWN_DOMAINS[k]
    if (!validator) {
      // 未知键位：不写入，避免任意键污染本地存储
      continue
    }
    const problem = validator(v)
    if (problem) return fail(`数据域 ${k} 校验失败：${problem}`, k)
    // 旧备份可能含 PFX 密码 / 本机证书路径：导入时只保留安全字段
    entries.push([k, k === 'desktop.net.v1' ? safeDesktopNetSettings(v) : v])
  }
  if (!entries.length) return fail('备份中没有任何可恢复的数据域')

  // 记录旧值以便失败回滚
  const backup: { key: string; raw: string | null }[] = entries.map(([k]) => ({
    key: k,
    raw: readRaw(k),
  }))
  const written: string[] = []
  for (const [k, v] of entries) {
    const r = writeKeyDetailed(k, v)
    if (!r.ok) {
      // 回滚已写入的键位与尚未写入但可能已被改动的旧状态
      for (const b of backup) {
        if (b.raw === null) removeState(b.key)
        else writeRaw(b.key, b.raw)
      }
      return fail(`写入 ${k} 失败：${r.error ?? '本地存储不可用（配额不足或隐私模式）'}`, k)
    }
    written.push(k)
  }
  if (report) {
    report.ok = true
    report.keys = written
  }
  return true
}

/** 清空全部本地数据（恢复种子需刷新页面） */
export function clearAll(): void {
  const keys: string[] = []
  for (let i = 0; i < localStorage.length; i++) {
    const k = localStorage.key(i)
    if (k && k.startsWith(PREFIX)) keys.push(k)
  }
  for (const k of keys) localStorage.removeItem(k)
}

/** 本地数据占用字节数（设置页展示） */
export function usageBytes(): number {
  let total = 0
  for (let i = 0; i < localStorage.length; i++) {
    const k = localStorage.key(i)
    if (k && k.startsWith(PREFIX)) total += (localStorage.getItem(k)?.length ?? 0) + k.length
  }
  return total
}

/** 当前时间戳 HH:MM:SS.mmm（事件流到达时间） */
export function nowStamp(): string {
  const d = new Date()
  const p = (n: number, l = 2): string => String(n).padStart(l, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${p(d.getMilliseconds(), 3)}`
}

/** 从原始备份文本中提取密钥值列表用于脱敏提示（工具函数） */
export function secretValuesInBackup(json: string): string[] {
  try {
    return collectSecretValues(JSON.parse(json))
  } catch {
    return []
  }
}

/** 对文本做脱敏（供报告 / 日志复用） */
export function maskBackupText(text: string, secrets: Iterable<string>): string {
  return maskText(text, secrets)
}

export { SECRET_MASK }
