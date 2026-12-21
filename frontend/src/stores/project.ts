/**
 * 协作域状态（原型 proto0.pretty.js 605-662 行状态变量 + desktopClick/click 中
 * docs/test/sync/team/history/envs/models/formats 相关 action 的移植）。
 *
 * 对外契约（其他 Agent 依赖）：
 * - Agent C 的 @/stores/apis 依赖本 store 的 envs / envIndex / setEnvIndex 三成员。
 * - 本 store 通过 @/stores/apis 复用 item()/sample()/allEvents()/buildUrl 等接口域能力；
 *   apis 在自身 setup 顶层调用 useProject()，因此本 store 对 apis 的引用全部放在
 *   函数体内懒调用，避免 setup store 循环初始化。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { useApis } from '@/stores/apis'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { baseUrlRow } from '@/vars/baseUrl'
import {
  loadLocal,
  persistWatch,
  pickField,
  readRaw,
  readState,
  removeState,
  writeState,
} from '@/storage/persist'
import { isPlaceholderSecretValue, SECRET_MASK } from '@/vars/mask'
import { displayUrl, sensitiveVariableKeys, sanitizeApiForShare } from '@/vars/sanitize'
import {
  SECRET_REF_PREFIX,
  apiSecretFieldsToRefs,
  collectionSecretsToRefs,
  getCachedSecret,
  initSecrets,
  isSecretRef,
  makeSecretRef,
  refreshSecretsAvailability,
  resolveRef,
  scanMissingRefs,
  secretKeyFor,
  secretsAvailable,
  storeSecret,
  storeSecretSync,
} from '@/secrets'
import { setPfxPassword } from '@/desktop/settings'
import { pickExample, examplePayload } from '@/utils/examples'
import { apiMarkdown } from '@/formats/markdown'
import {
  AUDIT_SEED,
  GLOBAL_VARS_SEED,
  HTTP_DESC,
  MEMBERS_SEED,
  SPECIAL_DESC,
  createEnvSeed,
  envFromTuple,
  type ConflictPick,
  type EnvTuple,
  type EnvVar,
  type Environment,
  type MemberTuple,
} from '@/mocks/project'

/** 单条本地文档说明版本 */
export interface NoteVersion {
  text: string
  at: string
}

/** 常用文档模板 */
export interface NoteTemplate {
  id: string
  name: string
  text: string
}

export const NOTE_TEMPLATES: NoteTemplate[] = [
  {
    id: 'overview',
    name: '接口概要',
    text: '## 接口概要\n\n说明接口用途、适用场景与调用前置条件。\n',
  },
  {
    id: 'params',
    name: '参数说明',
    text: '## 参数说明\n\n| 参数 | 位置 | 必填 | 说明 |\n| --- | --- | --- | --- |\n| orderId | Path | 是 | 订单编号 |\n',
  },
  {
    id: 'errors',
    name: '错误码',
    text: '## 错误码\n\n| 状态码 | 说明 |\n| --- | --- |\n| 200 | 成功 |\n| 400 | 参数错误 |\n| 401 | 未认证 |\n| 404 | 资源不存在 |\n',
  },
  {
    id: 'example',
    name: '调用示例',
    text: '## 调用示例\n\n```bash\ncurl -X GET "{{baseUrl}}/v1/orders/{{orderId}}"\n```\n',
  },
]

/** 简单行级差异（LCS）：用于文档说明版本对比 */
export function diffNoteLines(
  before: string,
  after: string,
): { kind: 'same' | 'add' | 'del'; text: string }[] {
  const a = before.split(/\r?\n/)
  const b = after.split(/\r?\n/)
  const n = a.length
  const m = b.length
  // 行数过大时退化为逐行对比，避免 O(n*m) 占用内存
  if (n * m > 400_000) {
    const out: { kind: 'same' | 'add' | 'del'; text: string }[] = []
    const max = Math.max(n, m)
    for (let i = 0; i < max; i++) {
      if (i < n && i < m && a[i] === b[i]) out.push({ kind: 'same', text: a[i] ?? '' })
      else {
        if (i < n) out.push({ kind: 'del', text: a[i] ?? '' })
        if (i < m) out.push({ kind: 'add', text: b[i] ?? '' })
      }
    }
    return out
  }
  const dp: number[][] = Array.from({ length: n + 1 }, () => Array.from({ length: m + 1 }, () => 0))
  for (let i = n - 1; i >= 0; i--)
    for (let j = m - 1; j >= 0; j--)
      dp[i]![j] = a[i] === b[j] ? dp[i + 1]![j + 1]! + 1 : Math.max(dp[i + 1]![j]!, dp[i]![j + 1]!)
  const out: { kind: 'same' | 'add' | 'del'; text: string }[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ kind: 'same', text: a[i] ?? '' })
      i++
      j++
    } else if (dp[i + 1]![j]! >= dp[i]![j + 1]!) {
      out.push({ kind: 'del', text: a[i] ?? '' })
      i++
    } else {
      out.push({ kind: 'add', text: b[j] ?? '' })
      j++
    }
  }
  while (i < n) out.push({ kind: 'del', text: a[i++] ?? '' })
  while (j < m) out.push({ kind: 'add', text: b[j++] ?? '' })
  return out
}

/* ---------------- 环境文件导入导出类型 ---------------- */
export type EnvFileFormat = 'specferry-env' | 'postman-env' | 'env-json'

export interface ParsedEnvFile {
  format: EnvFileFormat
  envs: Environment[]
  error?: string
}

export type EnvImportStatus = 'add' | 'update' | 'conflict' | 'skip'
export type EnvRowChoice = 'apply' | 'keepLocal' | 'skip'

export interface EnvImportRow {
  id: string
  envIndex: number
  envName: string
  /** 目标本地环境下标（-1 = 将新建环境） */
  targetEnvIndex: number
  key: string
  value: string
  secret: boolean
  enabled: boolean
  note: string
  status: EnvImportStatus
  reason: string
  choice: EnvRowChoice
}

export interface EnvImportPlan {
  format: EnvFileFormat
  envs: Environment[]
  rows: EnvImportRow[]
  counts: { add: number; update: number; conflict: number; skip: number; total: number }
  error?: string
}

/** project 域持久化结构（键 specferry.project.v2：环境 + 全局变量 + 文档说明） */
interface ProjectPersisted {
  envs?: (Environment | EnvTuple)[]
  envIndex?: number
  notes?: Record<string, string>
  noteVersions?: Record<string, NoteVersion[]>
  globalVars?: EnvVar[]
}

const MAX_NOTE_VERSIONS = 20

export interface LegacySecretsMigrationReport {
  migrated: number
  skipped: number
  missing: string[]
  notes: string[]
}

export const useProject = defineStore('project', () => {
  /* —— 跨域 store（懒调用，规避并行 store 之间的循环初始化） —— */
  const ui = () => useUi()
  const session = () => useSession()
  const apis = () => useApis()

  /* —— 环境（契约成员：envs / envIndex / setEnvIndex，Agent C 依赖；本地持久化） —— */
  // 持久化键 specferry.project.v2；兼容迁移 v1 / 旧键 specferry.project.workbench
  const LEGACY_KEY = 'project.workbench'
  let saved = loadLocal<ProjectPersisted>('project.v2', () => ({}))
  if (saved.envs === undefined && saved.notes === undefined) {
    // 主键没有可恢复内容：依次尝试 v1 与更旧键，读到的旧三元组环境自动迁移成 v2 任意变量
    const v1 = loadLocal<ProjectPersisted>('project.v1', () => ({}))
    const legacy = loadLocal<ProjectPersisted>(LEGACY_KEY, () => ({}))
    const src = v1.envs !== undefined || v1.notes !== undefined ? v1 : legacy
    if (src.envs !== undefined || src.notes !== undefined) {
      saved = src
      removeState('project.v1')
      removeState(LEGACY_KEY)
    }
  }
  /** 恢复数据归一：支持 v2 环境对象、v1 三元组，以及脏数据回退种子 */
  function normalizeEnv(raw: unknown, i: number): Environment | null {
    if (Array.isArray(raw) && raw.length === 3 && raw.every((x) => typeof x === 'string'))
      return envFromTuple(raw as EnvTuple, i)
    if (!raw || typeof raw !== 'object') return null
    const o = raw as Partial<Environment>
    if (typeof o.name !== 'string') return null
    const vars: EnvVar[] = Array.isArray(o.vars)
      ? o.vars
          .filter((v): v is EnvVar => !!v && typeof v === 'object' && typeof v.key === 'string')
          .map((v) => ({
            key: v.key,
            value: typeof v.value === 'string' ? v.value : String(v.value ?? ''),
            secret: !!v.secret,
            enabled: v.enabled !== false,
            note: typeof v.note === 'string' ? v.note : '',
          }))
      : []
    return {
      id: typeof o.id === 'string' && o.id ? o.id : 'env-' + i + '-' + Math.random().toString(36).slice(2, 7),
      name: o.name,
      vars,
    }
  }
  const restoredEnvs = Array.isArray(saved.envs)
    ? saved.envs.map((e, i) => normalizeEnv(e, i)).filter((e): e is Environment => !!e)
    : []
  const envs = ref<Environment[]>(restoredEnvs.length ? restoredEnvs : createEnvSeed())
  const envIndex = ref(
    Number.isInteger(saved.envIndex) && envs.value[saved.envIndex!] ? saved.envIndex! : 0,
  )
  /** 全局变量（低于集合 / 环境 / 运行变量优先级） */
  const globalVars = ref<EnvVar[]>(
    Array.isArray(saved.globalVars)
      ? saved.globalVars.filter((v): v is EnvVar => !!v && typeof v.key === 'string')
      : GLOBAL_VARS_SEED.map((v) => ({ ...v })),
  )

  /* ---------------- 密钥引用（F02 / D04） ---------------- */
  /** 系统安全密钥存储可用性（null = 尚未探测） */
  const secretStorageAvailable = ref<boolean | null>(null)
  /** 加载时缺失的密钥引用 key（供界面提示补填） */
  const missingSecretRefs = ref<string[]>([])
  let hydratePromise: Promise<void> | null = null
  let hydrateAgain = false

  /** 环境变量 / 全局变量的稳定 SecretRef key */
  function envSecretKey(env: Environment, idx: number, varKey: string): string {
    return secretKeyFor(['env', env.id || `idx-${idx}`, varKey])
  }
  function globalSecretKey(varKey: string): string {
    return secretKeyFor(['global', varKey])
  }

  /** 序列化时尝试把明文 secret 值换成 SecretRef（仅桌面且 safeStorage 可用；否则保留原文） */
  function protectSecretValue(key: string, value: string): string {
    if (!value || isSecretRef(value)) return value
    if (isPlaceholderSecretValue(value)) return value
    try {
      return storeSecretSync(key, value) ? makeSecretRef(key) : value
    } catch {
      return value
    }
  }

  /** 环境列表落盘形态（深拷贝 + secret 引用化） */
  function protectEnvList(list: Environment[]): Environment[] {
    return (Array.isArray(list) ? list : []).map((e, idx) => ({
      ...e,
      vars: Array.isArray(e.vars)
        ? e.vars.map((v) => ({
            ...v,
            value: v.secret ? protectSecretValue(envSecretKey(e, idx, v.key), v.value) : v.value,
          }))
        : [],
    }))
  }

  /** 全局变量落盘形态（深拷贝 + secret 引用化） */
  function protectGlobalList(list: EnvVar[]): EnvVar[] {
    return (Array.isArray(list) ? list : []).map((v) => ({
      ...v,
      value: v.secret ? protectSecretValue(globalSecretKey(v.key), v.value) : v.value,
    }))
  }

  /** 落盘形态：secret 变量值为 SecretRef，绝不把可安全存储的明文写入 localStorage */
  function storedEnvsPayload(): {
    envs: Environment[]
    envIndex: number
    globalVars: EnvVar[]
  } {
    return {
      envs: protectEnvList(envs.value),
      envIndex: envIndex.value,
      globalVars: protectGlobalList(globalVars.value),
    }
  }

  async function doHydrateSecrets(): Promise<void> {
    let available = false
    try {
      available = await secretsAvailable()
    } catch {
      available = false
    }
    secretStorageAvailable.value = available
    const refKeys: string[] = []
    const collect = (v: EnvVar): void => {
      if (isSecretRef(v.value)) refKeys.push(v.value.slice(SECRET_REF_PREFIX.length))
    }
    for (const e of envs.value) for (const v of e.vars) collect(v)
    for (const v of globalVars.value) collect(v)
    if (refKeys.length) {
      try {
        await initSecrets(refKeys)
      } catch {
        /* 容错：缺失的引用按空值处理 */
      }
    }
    const missing = new Set<string>()
    const resolveVar = (v: EnvVar): void => {
      if (!isSecretRef(v.value)) return
      const key = v.value.slice(SECRET_REF_PREFIX.length)
      const cached = getCachedSecret(key)
      if (cached === undefined) {
        missing.add(key)
        v.value = ''
        return
      }
      v.value = cached
    }
    for (const e of envs.value) for (const v of e.vars) resolveVar(v)
    for (const v of globalVars.value) resolveVar(v)
    missingSecretRefs.value = [...missing]
  }

  /** 异步初始化 / 解析环境与全局变量中的 SecretRef 到运行时内存（可重复调用） */
  function hydrateSecrets(): Promise<void> {
    if (hydratePromise) {
      hydrateAgain = true
      return hydratePromise
    }
    hydratePromise = doHydrateSecrets()
      .catch(() => {
        /* ignore */
      })
      .finally(() => {
        hydratePromise = null
        if (hydrateAgain) {
          hydrateAgain = false
          void hydrateSecrets()
        }
      })
    return hydratePromise
  }

  /** 是否存在会以明文落盘的 secret 变量（桌面 safeStorage 可用且已引用化时为 false） */
  const hasPlaintextSecrets = computed(() => {
    const isPlainSecret = (v: EnvVar): boolean =>
      !!v.secret &&
      typeof v.value === 'string' &&
      v.value.length > 0 &&
      !isSecretRef(v.value) &&
      !isPlaceholderSecretValue(v.value)
    const any = envs.value.some((e) => e.vars.some(isPlainSecret)) || globalVars.value.some(isPlainSecret)
    if (!any) return false
    return secretStorageAvailable.value !== true
  })
  /** 切换当前环境（纯净切换，不弹 toast；页面自行提示） */
  function setEnvIndex(i: number): void {
    envIndex.value = i
  }

  /** 读取当前环境变量值（找不到返回空串；仍为 SecretRef 时经缓存解析） */
  function envVar(key: string, envIdx = envIndex.value): string {
    const e = envs.value[envIdx]
    const hit = e?.vars.find((v) => v.key === key && v.enabled !== false)
    const raw = hit?.value ?? ''
    return isSecretRef(raw) ? resolveRef(raw) : raw
  }

  /** 解析环境变量值（执行层 / 界面读取变量的统一入口，不会返回 SecretRef 占位符） */
  function resolveEnvValue(key: string, envIdx = envIndex.value): string {
    return envVar(key, envIdx)
  }

  /** 当前环境对象 */
  const activeEnv = (): Environment | undefined => envs.value[envIndex.value]

  /** 写环境变量（不存在则新增；用于脚本 setEnv / 保存 baseUrl） */
  function setEnvVar(key: string, value: string, envIdx = envIndex.value): void {
    const e = envs.value[envIdx]
    if (!e || !key) return
    const hit = e.vars.find((v) => v.key === key)
    if (hit) hit.value = value
    else e.vars.push({ key, value, note: '', enabled: true })
  }

  /** 整体替换当前环境变量行（集合 / 工作区恢复用） */
  function setEnvVars(envIdx: number, vars: EnvVar[]): void {
    const e = envs.value[envIdx]
    if (e) e.vars = vars
  }

  /**
   * 替换全部环境（工作区 / 集合切换恢复用）。
   * 空数组也完整替换为空配置（F05），不再保留上一工作区环境；含 SecretRef 时异步解析。
   */
  function restoreEnvs(list: Environment[], idx = 0): void {
    if (!Array.isArray(list)) return
    envs.value = list.map((e, i) => normalizeEnv(e, i)).filter((e): e is Environment => !!e)
    envIndex.value = Number.isInteger(idx) && envs.value[idx] ? idx : 0
    missingSecretRefs.value = []
    void hydrateSecrets()
  }

  /**
   * 导出环境快照（工作区文件 / 持久化用）：
   * 桌面且 safeStorage 可用时 secret 值输出 SecretRef，不包含明文原值；
   * Web / 不可用时保持原值（界面通过 hasPlaintextSecrets 提示）。
   */
  function snapshotEnvs(): { envs: Environment[]; envIndex: number; globalVars: EnvVar[] } {
    return storedEnvsPayload()
  }

  /** 兼容旧 UI 的三元组视图（名称 / baseUrl / orderId） */
  const envTabs = computed<EnvTuple[]>(() =>
    envs.value.map((e) => [
      e.name,
      e.vars.find((v) => v.key === 'baseUrl')?.value ?? '',
      e.vars.find((v) => v.key === 'orderId')?.value ?? '',
    ]),
  )

  /** .env 文本解析（KEY=VALUE，支持引号 / 注释 / export 前缀） */
  function parseDotEnv(text: string): EnvVar[] {
    const out: EnvVar[] = []
    for (const rawLine of text.split(/\r?\n/)) {
      const line = rawLine.trim()
      if (!line || line.startsWith('#')) continue
      const m = line.match(/^(?:export\s+)?([A-Za-z_][A-Za-z0-9_.-]*)\s*=\s*(.*)$/)
      if (!m) continue
      let value = (m[2] ?? '').trim()
      if (
        (value.startsWith('"') && value.endsWith('"')) ||
        (value.startsWith("'") && value.endsWith("'"))
      ) {
        value = value.slice(1, -1)
      }
      out.push({ key: m[1]!, value, note: '导入自 .env', enabled: true })
    }
    return out
  }

  /** 追加 / 覆盖当前环境变量（.env 导入）：仅填充空值，跳过脱敏占位值 */
  function importDotEnv(text: string): number {
    if (!guard('saveEnv')) return 0
    const rows = parseDotEnv(text)
    const e = activeEnv()
    if (!e || !rows.length) return 0
    let n = 0
    for (const row of rows) {
      if (isPlaceholderSecretValue(row.value)) continue
      const hit = e.vars.find((v) => v.key === row.key)
      if (hit) {
        if (!hit.value) {
          hit.value = row.value
          n++
        }
      } else {
        e.vars.push(row)
        n++
      }
    }
    return n
  }

  /* ---------------- 环境文件导入 / 导出（独立于接口集合） ---------------- */
  function newEnvId(): string {
    return 'env-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6)
  }

  /** 默认隐藏敏感变量和地址内的凭据。 */
  function exportEnvsJson(includeSecrets = false): string {
    const data = {
      format: 'specferry-env',
      version: 1,
      exportedAt: new Date().toISOString(),
      envs: envs.value.map((e) => {
        const sensitive = sensitiveVariableKeys(e.vars)
        const vars = e.vars.map((v) => ({
          key: v.key,
          value: includeSecrets ? v.value
            : sensitive.has(v.key) && v.value ? SECRET_MASK : displayUrl(v.value),
          secret: !!v.secret,
          enabled: v.enabled !== false,
          note: v.note ?? '',
        }))
        return { name: e.name, vars }
      }),
    }
    return JSON.stringify(data, null, 2)
  }

  function parseEnvVarsArray(arr: unknown[]): EnvVar[] {
    const vars: EnvVar[] = []
    for (const v of arr) {
      if (!v || typeof v !== 'object') continue
      const o = v as Record<string, unknown>
      const key = typeof o.key === 'string' ? o.key : ''
      if (!key.trim()) continue
      vars.push({
        key,
        value: o.value == null ? '' : String(o.value),
        secret: o.secret === true || o.type === 'secret',
        enabled: o.enabled !== false,
        note: typeof o.note === 'string' ? o.note : '',
      })
    }
    return vars
  }

  /** 解析环境文件：SpecFerry 环境 JSON / Postman 环境 JSON / 简单键值 JSON */
  function parseEnvFile(text: string): ParsedEnvFile {
    const raw = String(text ?? '').trim()
    if (!raw) return { format: 'specferry-env', envs: [], error: '文件为空' }
    let obj: unknown
    try {
      obj = JSON.parse(raw)
    } catch {
      return {
        format: 'specferry-env',
        envs: [],
        error: '不是合法 JSON（支持 SpecFerry 环境 JSON 与 Postman 环境文件）',
      }
    }
    if (!obj || typeof obj !== 'object' || Array.isArray(obj))
      return { format: 'specferry-env', envs: [], error: '环境文件根节点应为对象' }
    const root = obj as Record<string, unknown>
    // Postman 环境：{ name, values: [{ key, value, enabled, type: 'secret' }] }
    if (Array.isArray(root.values)) {
      const name =
        typeof root.name === 'string' && root.name.trim() ? root.name.trim() : 'Postman 环境'
      const vars = parseEnvVarsArray(root.values)
      if (!vars.length) return { format: 'postman-env', envs: [], error: 'Postman 环境中没有变量' }
      return { format: 'postman-env', envs: [{ id: newEnvId(), name, vars }] }
    }
    // SpecFerry 环境 JSON：{ format: 'specferry-env', envs: [{ name, vars: [...] }] }
    if (Array.isArray(root.envs) || root.format === 'specferry-env' || root.$schema === 'specferry.env.v1') {
      const list = Array.isArray(root.envs) ? root.envs : []
      const outEnvs: Environment[] = []
      for (const e of list) {
        if (!e || typeof e !== 'object') continue
        const o = e as Record<string, unknown>
        const name = typeof o.name === 'string' && o.name.trim() ? o.name.trim() : ''
        if (!name) continue
        const vars = Array.isArray(o.vars) ? parseEnvVarsArray(o.vars) : []
        outEnvs.push({ id: newEnvId(), name, vars })
      }
      if (!outEnvs.length) return { format: 'specferry-env', envs: [], error: '文件中没有可导入的环境' }
      return { format: 'specferry-env', envs: outEnvs }
    }
    // 单环境对象：{ name?, vars: [...] | { key: value } }
    if (root.vars !== undefined || typeof root.name === 'string') {
      const name =
        typeof root.name === 'string' && root.name.trim() ? root.name.trim() : '导入环境'
      let vars: EnvVar[] = []
      if (Array.isArray(root.vars)) vars = parseEnvVarsArray(root.vars)
      else if (root.vars && typeof root.vars === 'object') {
        for (const [k, v] of Object.entries(root.vars as Record<string, unknown>))
          if (v === null || ['string', 'number', 'boolean'].includes(typeof v))
            vars.push({ key: k, value: v == null ? '' : String(v), enabled: true })
      }
      if (!vars.length) return { format: 'env-json', envs: [], error: '文件中没有变量' }
      return { format: 'env-json', envs: [{ id: newEnvId(), name, vars }] }
    }
    // 纯键值映射：{ baseUrl: '...', orderId: '...' }
    const vars: EnvVar[] = []
    for (const [k, v] of Object.entries(root))
      if (typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean')
        vars.push({ key: k, value: String(v), enabled: true })
    if (!vars.length) return { format: 'env-json', envs: [], error: '无法识别的环境文件格式' }
    return { format: 'env-json', envs: [{ id: newEnvId(), name: '导入环境', vars }] }
  }

  /** 环境导入预览：逐项列出新增 / 更新 / 冲突 / 跳过，不修改现有数据 */
  function previewEnvImport(input: ParsedEnvFile | string): EnvImportPlan {
    const parsed = typeof input === 'string' ? parseEnvFile(input) : input
    const rows: EnvImportRow[] = []
    const empty = { add: 0, update: 0, conflict: 0, skip: 0, total: 0 }
    if (parsed.error)
      return { format: parsed.format, envs: parsed.envs, rows, counts: empty, error: parsed.error }
    let seq = 0
    for (const env of parsed.envs) {
      const targetIdx = envs.value.findIndex((e) => e.name === env.name)
      for (const v of env.vars) {
        seq += 1
        const base = {
          id: 'er-' + seq,
          envIndex: targetIdx,
          envName: env.name,
          targetEnvIndex: targetIdx,
          key: v.key,
          value: v.value,
          secret: !!v.secret,
          enabled: v.enabled !== false,
          note: v.note ?? '',
        }
        if (isPlaceholderSecretValue(v.value)) {
          rows.push({
            ...base,
            status: 'skip',
            reason: '占位值（脱敏）不写入，避免覆盖本地真值',
            choice: 'skip',
          })
          continue
        }
        const localEnv = targetIdx >= 0 ? envs.value[targetIdx] : undefined
        const hit = localEnv?.vars.find((lv) => lv.key === v.key)
        if (!hit) {
          rows.push({
            ...base,
            status: 'add',
            reason: targetIdx >= 0 ? '新增变量' : '将在新环境中新增',
            choice: 'apply',
          })
          continue
        }
        const secretMerged = !!v.secret || !!hit.secret
        if (hit.value && hit.value !== v.value) {
          rows.push({
            ...base,
            secret: secretMerged,
            status: 'conflict',
            reason: '本地已有非空值且内容不同',
            choice: 'keepLocal',
          })
        } else if (
          hit.value === v.value &&
          !!hit.secret === secretMerged &&
          (hit.enabled !== false) === (v.enabled !== false)
        ) {
          rows.push({ ...base, secret: secretMerged, status: 'skip', reason: '本地已是最新值', choice: 'skip' })
        } else {
          rows.push({
            ...base,
            secret: secretMerged,
            status: 'update',
            reason: hit.value ? '更新已有变量' : '填充本地空值',
            choice: 'apply',
          })
        }
      }
    }
    const counts = {
      add: rows.filter((r) => r.status === 'add').length,
      update: rows.filter((r) => r.status === 'update').length,
      conflict: rows.filter((r) => r.status === 'conflict').length,
      skip: rows.filter((r) => r.status === 'skip').length,
      total: rows.length,
    }
    return { format: parsed.format, envs: parsed.envs, rows, counts }
  }

  /** 应用环境导入计划（读取每行 choice；保留禁用与密钥标志） */
  function applyEnvImport(plan: EnvImportPlan): {
    added: number
    updated: number
    skipped: number
    envsCreated: number
  } {
    if (!guard('saveEnv')) return { added: 0, updated: 0, skipped: 0, envsCreated: 0 }
    let added = 0
    let updated = 0
    let skipped = 0
    let envsCreated = 0
    const createdFor = new Map<string, number>()
    for (const row of plan.rows) {
      const active =
        row.choice !== 'keepLocal' && row.choice !== 'skip' && row.status !== 'skip'
      if (!active) {
        skipped++
        continue
      }
      let targetIdx = row.targetEnvIndex
      if (targetIdx < 0 || !envs.value[targetIdx]) {
        const cached = createdFor.get(row.envName)
        if (cached !== undefined) targetIdx = cached
        else {
          const existIdx = envs.value.findIndex((e) => e.name === row.envName)
          if (existIdx >= 0) targetIdx = existIdx
          else {
            envs.value.push({ id: newEnvId(), name: row.envName, vars: [] })
            targetIdx = envs.value.length - 1
            envsCreated++
          }
          createdFor.set(row.envName, targetIdx)
        }
      }
      const env = envs.value[targetIdx]!
      const hit = env.vars.find((v) => v.key === row.key)
      if (hit) {
        hit.value = row.value
        hit.secret = !!row.secret || !!hit.secret
        hit.enabled = row.enabled
        if (row.note) hit.note = row.note
        updated++
      } else {
        env.vars.push({
          key: row.key,
          value: row.value,
          secret: row.secret,
          enabled: row.enabled,
          note: row.note,
        })
        added++
      }
    }
    ui().toast(
      `环境导入完成：新增 ${added}，更新 ${updated}，跳过 ${skipped}` +
        (envsCreated ? `，新建环境 ${envsCreated}` : ''),
    )
    return { added, updated, skipped, envsCreated }
  }

  /** 设置全局变量（完整替换，含空数组；SecretRef 异步解析） */
  function setGlobalVars(rows: EnvVar[]): void {
    globalVars.value = Array.isArray(rows)
      ? rows.filter((v): v is EnvVar => !!v && typeof v.key === 'string').map((v) => ({ ...v }))
      : []
    missingSecretRefs.value = []
    void hydrateSecrets()
  }

  /* —— 页签（对应原型全局 view；各页面 onMounted 重置为 0，动作可跳转页签） —— */
  const view = ref(0)

  /* —— 团队 / 审计（原型 members / audit） —— */
  const members = ref<MemberTuple[]>(MEMBERS_SEED.map((m) => [...m] as MemberTuple))
  const audit = ref<string[]>([...AUDIT_SEED])

  /* —— 版本与同步（原型 revision / changes / conflict / scan / applied） —— */
  const revision = ref(42)
  const changes = ref(3)
  const conflict = ref<ConflictPick>('')
  /** 同步后 get-order 采用的路径（apis store 对本域只读，留作集成时回写） */
  const mergedPath = ref('')
  const scan = ref(false)
  const applied = ref(false)

  /* —— 文档发布（原型 published） —— */
  const published = ref('')

  /* —— 测试 / Mock（原型 mockOn / runCount / running / flow） —— */
  const mockOn = ref(false)
  const runCount = ref(0)
  const running = ref(false)
  const flow = ref(0)

  /* —— 文档页自定义说明（按接口稳定 ID 保存；本地持久化，旧下标键自动迁移） —— */
  const wbSaved = loadLocal<{ items?: { id?: string }[] }>('workbench.v1', () => ({}))
  const savedIds = Array.isArray(wbSaved.items)
    ? wbSaved.items.map((x) => (x && typeof x.id === 'string' ? x.id : ''))
    : []
  function migrateNoteKeys<T>(raw: Record<string, T> | undefined): Record<string, T> {
    const out: Record<string, T> = {}
    if (!raw || typeof raw !== 'object') return out
    for (const [k, v] of Object.entries(raw)) {
      if (/^\d+$/.test(k)) {
        const id = savedIds[Number(k)]
        if (id && !Object.hasOwn(raw, id)) out[id] = v
      } else {
        out[k] = v
      }
    }
    return out
  }
  const notes = ref<Record<string, string>>(
    migrateNoteKeys((saved.notes ?? {}) as Record<string, string>),
  )
  const migratedVersions = migrateNoteKeys(
    (saved.noteVersions ?? {}) as Record<string, NoteVersion[]>,
  )
  const noteVersions = ref<Record<string, NoteVersion[]>>(
    Object.fromEntries(
      Object.entries(migratedVersions).map(([k, list]) => [
        k,
        Array.isArray(list)
          ? list
              .filter((v): v is NoteVersion => !!v && typeof v.text === 'string')
              .map((v) => ({ text: v.text, at: typeof v.at === 'string' ? v.at : '' }))
              .slice(0, MAX_NOTE_VERSIONS)
          : [],
      ]),
    ),
  )

  /** 说明当前文本（按接口 ID；兼容未迁移的旧下标键） */
  function noteOf(apiId: string | undefined, idx?: number): string {
    if (apiId && notes.value[apiId] !== undefined) return notes.value[apiId]!
    if (idx !== undefined && notes.value[String(idx)] !== undefined) return notes.value[String(idx)]!
    return ''
  }

  /** 记录说明版本（最新在前；相同文本去重并置顶；最多保留 MAX_NOTE_VERSIONS 份） */
  function pushNoteVersion(apiId: string, text: string): void {
    const list = noteVersions.value[apiId] ? [...noteVersions.value[apiId]!] : []
    const existing = list.findIndex((v) => v.text === text)
    if (existing >= 0) list.splice(existing, 1)
    list.unshift({ text, at: new Date().toLocaleString() })
    if (list.length > MAX_NOTE_VERSIONS) list.length = MAX_NOTE_VERSIONS
    noteVersions.value[apiId] = list
  }

  /** 保存文档说明（按接口稳定 ID 保存并记录版本） */
  function saveNote(apiId: string, text: string): void {
    if (!guard('editdoc')) return
    if (!apiId) return
    notes.value[apiId] = text
    pushNoteVersion(apiId, text)
  }

  /** 读取接口说明版本列表（最新在前） */
  function noteHistory(apiId: string): NoteVersion[] {
    return noteVersions.value[apiId] ?? []
  }

  /** 恢复指定说明版本（恢复前把当前文本也记入版本，仍可找回） */
  function restoreNoteVersion(apiId: string, index: number): void {
    if (!guard('editdoc')) return
    const list = noteVersions.value[apiId] ?? []
    const version = list[index]
    if (!version) return
    const current = notes.value[apiId] ?? ''
    if (current !== version.text) pushNoteVersion(apiId, current)
    notes.value[apiId] = version.text
    pushNoteVersion(apiId, version.text)
    ui().toast('已恢复历史版本')
  }

  /** 删除某个说明版本记录 */
  function removeNoteVersion(apiId: string, index: number): void {
    if (!guard('editdoc')) return
    const list = noteVersions.value[apiId]
    if (!list) return
    list.splice(index, 1)
  }

  /** 常用文档模板（插入前由界面预览，不直接覆盖编辑内容） */
  const noteTemplates = NOTE_TEMPLATES

  /* —— 用户数据落盘（接口集合/历史在 apis store；此处管环境与文档说明） —— */
  // F-04：跨标签三路合并——环境/全局变量按字段选择，文档说明按接口 key 合并；冲突采用另一标签版本并提示
  // 文档仍在本机维护，文件夹环境不得参与本地环境的持久化或跨标签合并。
  let localEnv: ReturnType<typeof storedEnvsPayload> | null = null
  function isolateEnvironment(active: boolean) {
    if (active) {
      localEnv ??= JSON.parse(JSON.stringify(storedEnvsPayload()))
    } else if (localEnv) {
      const previous = localEnv
      localEnv = null
      restoreEnvs(previous.envs, previous.envIndex)
      setGlobalVars(previous.globalVars)
    }
  }
  persistWatch(
    'project.v2',
    [envs, envIndex, notes, noteVersions, globalVars],
    () => {
      const envPayload = localEnv ?? storedEnvsPayload()
      return {
        envs: envPayload.envs,
        envIndex: envPayload.envIndex,
        notes: notes.value,
        noteVersions: noteVersions.value,
        globalVars: envPayload.globalVars,
      }
    },
    {
      reconcile: ({ externalRaw, baseRaw, localValue }) => {
        try {
          type ProjectPersisted = {
            envs?: Environment[]
            envIndex?: number
            notes?: Record<string, string>
            noteVersions?: Record<string, NoteVersion[]>
            globalVars?: EnvVar[]
          }
          const external = JSON.parse(externalRaw) as ProjectPersisted
          const local = localValue as ProjectPersisted
          const base = baseRaw ? (JSON.parse(baseRaw) as ProjectPersisted) : {}
          const mergeRecord = <T>(
            b: Record<string, T> | undefined,
            l: Record<string, T> | undefined,
            e: Record<string, T> | undefined,
          ): { merged: Record<string, T>; conflict: boolean } => {
            const keys = new Set([
              ...Object.keys(b ?? {}),
              ...Object.keys(l ?? {}),
              ...Object.keys(e ?? {}),
            ])
            const merged: Record<string, T> = {}
            let conflict = false
            for (const k of keys) {
              const r = pickField(b?.[k], l?.[k], e?.[k])
              if (r.conflict) conflict = true
              if (r.value !== undefined) merged[k] = r.value
            }
            return { merged, conflict }
          }
          const envPick = pickField(base.envs, local.envs, external.envs)
          const idxPick = pickField(base.envIndex, local.envIndex, external.envIndex)
          const varsPick = pickField(base.globalVars, local.globalVars, external.globalVars)
          const notesMerge = mergeRecord(base.notes, local.notes, external.notes)
          const versionsMerge = mergeRecord(base.noteVersions, local.noteVersions, external.noteVersions)
          const nextEnvs = envPick.value ?? []
          const nextIndex =
            typeof idxPick.value === 'number' && idxPick.value < nextEnvs.length ? idxPick.value : 0
          if (localEnv) {
            localEnv = { envs: nextEnvs, envIndex: nextIndex, globalVars: varsPick.value ?? [] }
          } else {
            envs.value = nextEnvs
            envIndex.value = nextIndex
            globalVars.value = varsPick.value ?? []
            void hydrateSecrets()
          }
          notes.value = notesMerge.merged
          noteVersions.value = versionsMerge.merged
          if (envPick.conflict || idxPick.conflict || varsPick.conflict || notesMerge.conflict || versionsMerge.conflict) {
            ui().toast('环境/文档说明在另一标签页同时被修改，冲突部分已采用另一标签页版本')
          }
          return {
            value: {
              envs: protectEnvList(nextEnvs),
              envIndex: nextIndex,
              notes: notesMerge.merged,
              noteVersions: versionsMerge.merged,
              globalVars: protectGlobalList(varsPick.value ?? []),
            },
          }
        } catch {
          return { value: localValue }
        }
      },
    },
  )

  /** 加载时异步解析持久化 / 工作区中的 SecretRef 到运行时内存 */
  void hydrateSecrets()

  /* ---------------- 旧明文密钥迁移（F02 / D04） ---------------- */
  function isPlainSecretValue(v: unknown): v is string {
    return (
      typeof v === 'string' &&
      v.length > 0 &&
      !isSecretRef(v) &&
      !isPlaceholderSecretValue(v) &&
      !/\{\{[\s\S]*?\}\}/.test(v)
    )
  }

  function countLegacyPlainInApis(items: unknown): number {
    if (!Array.isArray(items)) return 0
    let n = 0
    const sensitiveName = /(authorization|cookie|x-api-key|x-auth-token|token|secret|password)/i
    for (const raw of items) {
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) continue
      const o = raw as Record<string, unknown>
      if (isPlainSecretValue(o.token)) n++
      const ac = o.authConfig
      if (ac && typeof ac === 'object' && !Array.isArray(ac)) {
        const a = ac as Record<string, unknown>
        for (const f of [
          'password',
          'token',
          'apiKey',
          'apiKeyValue',
          'value',
          'jwtToken',
          'jwtSecret',
          'oauth2Token',
        ]) {
          if (isPlainSecretValue(a[f])) n++
        }
      }
      for (const field of ['headers', 'params']) {
        const rows = o[field]
        if (!Array.isArray(rows)) continue
        for (const row of rows) {
          if (!Array.isArray(row)) continue
          const name = String(row[0] ?? '')
          const at = String(row[2] ?? 'Header').toLowerCase()
          if (field !== 'headers' && at !== 'header' && at !== 'cookie') continue
          if (sensitiveName.test(name) && isPlainSecretValue(row[1])) n++
        }
      }
    }
    return n
  }

  function countLegacyPlainInEnvs(envsRaw: unknown, globalsRaw: unknown): number {
    let n = 0
    if (Array.isArray(envsRaw)) {
      for (const e of envsRaw) {
        if (!e || typeof e !== 'object' || Array.isArray(e)) continue
        const vars = (e as { vars?: unknown }).vars
        if (!Array.isArray(vars)) continue
        for (const v of vars) {
          if (!v || typeof v !== 'object') continue
          const o = v as Record<string, unknown>
          if (o.secret === true && isPlainSecretValue(o.value)) n++
        }
      }
    }
    if (Array.isArray(globalsRaw)) {
      for (const v of globalsRaw) {
        if (!v || typeof v !== 'object') continue
        const o = v as Record<string, unknown>
        if (o.secret === true && isPlainSecretValue(o.value)) n++
      }
    }
    return n
  }

  /**
   * 一次性迁移现有明文字段（project.v2 / desktop.net.v1 / workbench.v1）到 safeStorage：
   * - 仅在桌面且 safeStorage 可用时改写 localStorage；不可用时只统计并返回提示（不批量改写）
   * - 每个域先完整处理再写回；写回失败保留原值（无部分改写）
   * - 返回 migrated / skipped / missing / notes 供界面提示与补填
   */
  async function migrateLegacySecrets(): Promise<LegacySecretsMigrationReport> {
    const report: LegacySecretsMigrationReport = {
      migrated: 0,
      skipped: 0,
      missing: [],
      notes: [],
    }
    const missingSet = new Set<string>(missingSecretRefs.value)
    let available = false
    try {
      available = await refreshSecretsAvailability()
    } catch {
      available = false
    }
    secretStorageAvailable.value = available

    if (!available) {
      let plain = 0
      const pv2 = readState<ProjectPersisted>('project.v2')
      if (pv2) plain += countLegacyPlainInEnvs(pv2.envs, pv2.globalVars)
      const wb = readState<{ items?: unknown[]; collection?: unknown }>('workbench.v1')
      if (wb && Array.isArray(wb.items)) plain += countLegacyPlainInApis(wb.items)
      const net = readState<Record<string, unknown>>('desktop.net.v1')
      if (net && typeof net.pfxPassword === 'string' && net.pfxPassword) plain += 1
      report.skipped = plain
      report.missing = []
      report.notes.push(
        '系统安全密钥存储不可用：未改写任何本地数据（禁止静默批量改写明文）。启用系统密钥存储后可重试迁移。',
      )
      return report
    }

    /* 1) project.v2：环境与全局变量的 secret 明文 */
    const projectRaw = readRaw('project.v2')
    if (projectRaw) {
      try {
        const obj = JSON.parse(projectRaw) as ProjectPersisted
        if (obj && typeof obj === 'object' && !Array.isArray(obj)) {
          let changed = false
          if (Array.isArray(obj.envs)) {
            for (let i = 0; i < obj.envs.length; i++) {
              const envRaw = obj.envs[i] as unknown
              if (!envRaw || typeof envRaw !== 'object' || Array.isArray(envRaw)) continue
              const env = envRaw as { id?: unknown; vars?: unknown }
              if (!Array.isArray(env.vars)) continue
              const envId = typeof env.id === 'string' && env.id ? env.id : `idx-${i}`
              for (const v of env.vars as unknown[]) {
                if (!v || typeof v !== 'object') continue
                const row = v as EnvVar
                if (!row.secret || !isPlainSecretValue(row.value)) continue
                const key = secretKeyFor(['env', envId, row.key])
                let ok = false
                try {
                  ok = await storeSecret(key, row.value)
                } catch {
                  ok = false
                }
                if (ok) {
                  row.value = makeSecretRef(key)
                  report.migrated++
                  changed = true
                } else {
                  report.skipped++
                }
              }
            }
          }
          if (Array.isArray(obj.globalVars)) {
            for (const v of obj.globalVars) {
              if (!v || typeof v !== 'object') continue
              const row = v as EnvVar
              if (!row.secret || !isPlainSecretValue(row.value)) continue
              const key = secretKeyFor(['global', row.key])
              let ok = false
              try {
                ok = await storeSecret(key, row.value)
              } catch {
                ok = false
              }
              if (ok) {
                row.value = makeSecretRef(key)
                report.migrated++
                changed = true
              } else {
                report.skipped++
              }
            }
          }
          if (changed) {
            if (!writeState('project.v2', obj)) {
              report.notes.push('project.v2 写回失败：已保留原值，未产生部分改写')
            } else {
              report.notes.push('project.v2 的环境 / 全局变量密钥已迁入系统安全密钥存储')
            }
          }
          for (const k of scanMissingRefs(obj)) missingSet.add(k)
        }
      } catch {
        report.notes.push('project.v2 解析失败，已跳过该域')
      }
    }

    /* 2) desktop.net.v1：PFX 密码交由桌面设置模块迁移（同时重写 localStorage 去除明文） */
    const netRaw = readRaw('desktop.net.v1')
    if (netRaw) {
      try {
        const net = JSON.parse(netRaw) as Record<string, unknown>
        if (net && typeof net.pfxPassword === 'string' && net.pfxPassword) {
          const res = await setPfxPassword(net.pfxPassword, { persist: true })
          if (res.persisted) {
            report.migrated++
            report.notes.push('desktop.net.v1 的 pfxPassword 已迁入系统安全密钥存储并移除明文')
          } else {
            report.skipped++
            report.notes.push('desktop.net.v1 的 pfxPassword 无法持久化，已仅保留本次会话内存')
          }
        }
      } catch {
        report.notes.push('desktop.net.v1 解析失败，已跳过该域')
      }
    }

    /* 3) workbench.v1：接口认证 / 敏感请求头 / 敏感参数 / 集合认证 */
    const wbRaw = readRaw('workbench.v1')
    if (wbRaw) {
      try {
        const wb = JSON.parse(wbRaw) as Record<string, unknown>
        if (wb && typeof wb === 'object' && !Array.isArray(wb) && Array.isArray(wb.items)) {
          let changed = false
          const store = (key: string, value: string): boolean => {
            const ok = storeSecretSync(key, value)
            if (ok) {
              report.migrated++
              changed = true
            } else {
              report.skipped++
            }
            return ok
          }
          try {
            const res = apiSecretFieldsToRefs(wb.items, { store })
            if (res.protectedCount > 0) {
              wb.items = res.apis
              changed = true
            }
          } catch {
            report.skipped++
          }
          if (wb.collection && typeof wb.collection === 'object' && !Array.isArray(wb.collection)) {
            try {
              const before = JSON.stringify(wb.collection)
              const protectedCol = collectionSecretsToRefs(wb.collection, { store, scope: 'workbench' })
              if (JSON.stringify(protectedCol) !== before) {
                wb.collection = protectedCol
                changed = true
              }
            } catch {
              report.skipped++
            }
          }
          if (changed) {
            if (!writeState('workbench.v1', wb)) {
              report.notes.push('workbench.v1 写回失败：已保留原值，未产生部分改写')
            } else {
              report.notes.push('workbench.v1 的接口认证 / 敏感请求头已迁入系统安全密钥存储')
            }
          }
          for (const k of scanMissingRefs(wb)) missingSet.add(k)
        }
      } catch {
        report.notes.push('workbench.v1 解析失败，已跳过该域')
      }
    }

    report.missing = [...missingSet]
    return report
  }

  /* —— 导入导出（原型 importFormat） —— */
  const importFormat = ref(0)

  /* ---------------------------------------------------------------- */
  /* 权限 / 文案                                                       */
  /* ---------------------------------------------------------------- */

  /** 操作前置校验：无权限时按原型 denied() 提示（按钮显隐仍用 session.permitted） */
  function guard(action: string): boolean {
    const s = session()
    if (s.permitted(action)) return true
    ui().toast('当前角色无此权限 · ' + s.actingRole)
    return false
  }

  /** 接口说明（稳定 ID 的 notes 优先，其次协议默认，再次 httpDesc） */
  function summary(): string {
    const a = apis()
    const i = a.current
    const x = a.item()
    const m = x.m
    return noteOf(x.id, i) || SPECIAL_DESC[m] || HTTP_DESC[i] || '查看此接口的参数定义和调用示例。'
  }

  /** Markdown 源文件（原型 md()）：仅使用已保存的响应示例（默认示例优先），无示例明确留空 */
  function markdown(): string {
    const a = apis()
    const x = sanitizeApiForShare(a.item()).api as ReturnType<typeof a.item>
    const ex = pickExample(x)
    return apiMarkdown(x, {
      summary: summary(),
      example: ex ? examplePayload(ex) : undefined,
      exampleMeta: ex
        ? { name: ex.name, status: ex.status, statusText: ex.statusText }
        : undefined,
    })
  }

  /* ---------------------------------------------------------------- */
  /* 文件 / 剪贴板（原型 download / copy 辅助）                         */
  /* ---------------------------------------------------------------- */

  /** 文件下载（原型 download 辅助） */
  function downloadFile(name: string, body: string): void {
    const a = document.createElement('a')
    a.href = URL.createObjectURL(new Blob([body], { type: 'text/plain;charset=utf-8' }))
    a.download = name
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1200)
  }

  /** 剪贴板复制，成功 toast；失败返回 false 由调用方兜底弹窗（原型 copy 辅助） */
  async function copyText(s: string): Promise<boolean> {
    try {
      await navigator.clipboard.writeText(s)
      ui().toast('已复制到剪贴板')
      return true
    } catch {
      return false
    }
  }

  /* ---------------------------------------------------------------- */
  /* 自动化测试（原型 action runtest / mock，550ms × 3 步进）           */
  /* ---------------------------------------------------------------- */

  /** 运行场景：running + flow 0→3 步进，完成后 runCount++ */
  function runTest(): void {
    if (!guard('runtest')) return
    if (running.value) return
    view.value = 0
    running.value = true
    flow.value = 0
    const timer = setInterval(() => {
      flow.value++
      if (flow.value >= 3) {
        running.value = false
        runCount.value++
        clearInterval(timer)
      }
    }, 550)
  }

  /** Mock 服务开关（原型 action "mock"） */
  function toggleMock(): void {
    if (!guard('mock')) return
    mockOn.value = !mockOn.value
  }

  /* ---------------------------------------------------------------- */
  /* 版本与同步（原型 action sync / resolve / pick / scan / applyscan）  */
  /* ---------------------------------------------------------------- */

  /** 模拟代码扫描（原型 action "scan"） */
  function startScan(): void {
    if (!guard('scan')) return
    scan.value = true
  }

  /** 接受扫描提案，Order 模型追加 deliveryDate（原型 action "applyscan"） */
  function applyScan(): void {
    if (!guard('applyscan')) return
    applied.value = true
    apis().applied = true
    revision.value++
    ui().toast('已更新 Order 模型')
  }

  /* ---------------------------------------------------------------- */
  /* 文档发布 / 团队                                                    */
  /* ---------------------------------------------------------------- */

  /** 发布文档 v1.4（原型 action "published"；分享范围校验由 session.permitted 读 #scope） */
  function publish(scope: string): void {
    if (!guard('published')) return
    published.value = scope
    view.value = 2
    audit.value.unshift('林舟 · 发布了文档 v1.4')
  }

  /** 邀请演示成员（原型 action "setrole:new"）；邮箱非法返回 false */
  function invite(email: string, role: string): boolean {
    if (!guard('setrole')) return false
    if (!email.includes('@')) {
      ui().toast('请填写邮箱')
      return false
    }
    members.value.push([email.split('@')[0] || email, email, role])
    audit.value.unshift('林舟 · 更新项目成员权限')
    view.value = 0
    return true
  }

  /** 调整成员角色（原型 action "setrole:i"） */
  function setRole(index: number, role: string): void {
    if (!guard('setrole')) return
    const m = members.value[index]
    if (m) m[2] = role
    audit.value.unshift('林舟 · 更新项目成员权限')
    view.value = 0
  }

  /* ---------------------------------------------------------------- */
  /* 环境变量（增删改均过 env 权限位；变更经 persistWatch 防抖落盘）      */
  /* ---------------------------------------------------------------- */

  /** 新增环境：重名自动追加序号（新环境 / 新环境 2 / …）；成功后切为新当前页签 */
  function addEnv(name = '新环境'): boolean {
    if (!guard('saveEnv')) return false
    let unique = name
    let n = 2
    while (envs.value.some((e) => e.name === unique)) unique = name + ' ' + n++
    envs.value.push({
      id: 'env-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6),
      name: unique,
      vars: [
        { key: 'baseUrl', value: 'http://localhost:8080', note: '目标服务地址', enabled: true },
        { key: 'orderId', value: '', note: '示例订单号', enabled: true },
      ],
    })
    envIndex.value = envs.value.length - 1
    ui().toast('已新增环境 · ' + unique)
    return true
  }

  /** 删除环境：至少保留 1 个；删当前 → envIndex 回 0，删靠前 → 索引左移保持指向 */
  function removeEnv(i: number): boolean {
    if (!guard('saveEnv')) return false
    const e = envs.value[i]
    if (!e) return false
    if (envs.value.length <= 1) {
      ui().toast('至少保留一个环境')
      return false
    }
    envs.value.splice(i, 1)
    if (i === envIndex.value) envIndex.value = 0
    else if (i < envIndex.value) envIndex.value--
    ui().toast('已删除环境 · ' + e.name)
    return true
  }

  /** 重命名环境（页签内联 / 面板名称字段共用）；空名拒绝 */
  function renameEnv(i: number, name: string): boolean {
    if (!guard('saveEnv')) return false
    const e = envs.value[i]
    const trimmed = name.trim()
    if (!e) return false
    if (!trimmed) {
      ui().toast('环境名称不能为空')
      return false
    }
    e.name = trimmed
    return true
  }

  /** 局部更新环境变量（url / orderId 可选同改）；saveEnv 基于它实现 */
  function updateEnv(i: number, patch: { url?: string; orderId?: string }): boolean {
    if (!guard('saveEnv')) return false
    const e = envs.value[i]
    if (!e) return false
    if (patch.url !== undefined) {
      const row = baseUrlRow(e.vars)
      if (row) row.value = patch.url
      else setEnvVar('baseUrl', patch.url, i)
    }
    if (patch.orderId !== undefined) setEnvVar('orderId', patch.orderId, i)
    return true
  }

  /** 应用变量到当前环境（原型 action "saveEnv"）；跳转由页面处理 */
  function saveEnv(baseUrl: string, orderId: string): boolean {
    const ok = updateEnv(envIndex.value, { url: baseUrl, orderId })
    if (ok) ui().toast('变量已应用')
    return ok
  }

  return {
    // 状态
    envs,
    envIndex,
    globalVars,
    view,
    members,
    audit,
    revision,
    changes,
    conflict,
    mergedPath,
    scan,
    applied,
    published,
    mockOn,
    runCount,
    running,
    flow,
    notes,
    importFormat,
    // 契约动作（Agent C 依赖 setEnvIndex / envs / envIndex）
    setEnvIndex,
    // 环境管理（增删改；均过 saveEnv 权限位）
    addEnv,
    removeEnv,
    renameEnv,
    updateEnv,
    // v2 任意变量能力
    envVar,
    resolveEnvValue,
    activeEnv,
    setEnvVar,
    setEnvVars,
    restoreEnvs,
    isolateEnvironment,
    snapshotEnvs,
    // 密钥引用（F02 / D04）
    hydrateSecrets,
    hasPlaintextSecrets,
    missingSecretRefs,
    secretStorageAvailable,
    migrateLegacySecrets,
    envTabs,
    parseDotEnv,
    importDotEnv,
    setGlobalVars,
    // 环境文件独立导入导出
    exportEnvsJson,
    parseEnvFile,
    previewEnvImport,
    applyEnvImport,
    // 文档说明（稳定 ID + 本地版本 + 模板）
    noteOf,
    saveNote,
    noteHistory,
    restoreNoteVersion,
    removeNoteVersion,
    noteTemplates,
    // 派生 / 工具
    summary,
    markdown,
    downloadFile,
    copyText,
    // 动作
    guard,
    runTest,
    toggleMock,
    startScan,
    applyScan,
    publish,
    invite,
    setRole,
    saveEnv,
  }
})
