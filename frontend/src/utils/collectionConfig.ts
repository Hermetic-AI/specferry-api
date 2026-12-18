/**
 * 集合 / 目录配置归一与校验（纯函数）。
 * - 兼容旧版 ParamRow 元组变量与旧 pre/post 脚本，加载时迁移为结构化变量 / 操作块。
 * - 校验仅做轻量提示：重复变量名、空请求头名、断言表达式为空等。
 */
import type {
  ActionBlock,
  ActionType,
  AssertRule,
  CollectionConfig,
  FolderConfig,
  ParamRow,
  RequestDefaults,
  VariableRow,
} from '@/mocks/apis'
import { parseJsonPath } from '@/vars/jsonpath'

let seq = 0
function aid(prefix: string): string {
  seq += 1
  return `${prefix}-${Date.now().toString(36)}-${seq.toString(36)}`
}

/** 归一变量行：兼容旧元组 [name, value, at, note, off?] 与对象行 */
export function normalizeVariableRows(raw: unknown): VariableRow[] {
  if (!Array.isArray(raw)) return []
  const out: VariableRow[] = []
  for (const row of raw) {
    if (Array.isArray(row)) {
      const [key, value, , note, off] = row as ParamRow
      if (!key && !value && !note) continue
      out.push({
        id: aid('var'),
        key: String(key ?? ''),
        value: String(value ?? ''),
        type: 'string',
        secret: false,
        enabled: !off,
        note: String(note ?? ''),
      })
    } else if (row && typeof row === 'object') {
      const r = row as Partial<VariableRow>
      out.push({
        id: typeof r.id === 'string' && r.id ? r.id : aid('var'),
        key: String(r.key ?? ''),
        value: String(r.value ?? ''),
        type: r.type === 'number' || r.type === 'secret' ? r.type : 'string',
        secret: r.secret === true || r.type === 'secret',
        enabled: r.enabled !== false,
        note: String(r.note ?? ''),
      })
    }
  }
  return out
}

/** 归一公共参数表（Header / Query）：丢弃非元组脏数据 */
export function normalizeParamRows(raw: unknown): ParamRow[] {
  if (!Array.isArray(raw)) return []
  return raw
    .filter((r): r is ParamRow => Array.isArray(r) && r.length >= 1)
    .map((r) => [
      String(r[0] ?? ''),
      String(r[1] ?? ''),
      String(r[2] || 'Header'),
      String(r[3] ?? ''),
      r[4] ? true : undefined,
    ])
}

function normalizeRule(raw: unknown): AssertRule | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Partial<AssertRule>
  const types = [
    'status',
    'statusText',
    'time',
    'header',
    'jsonPath',
    'bodyContains',
    'bodyRegex',
  ] as const
  const ops = [
    'eq',
    'neq',
    'lt',
    'gt',
    'contains',
    'notContains',
    'matches',
    'exists',
    'notExists',
  ] as const
  if (!r.type || !types.includes(r.type)) return null
  if (!r.op || !ops.includes(r.op)) return null
  return {
    id: typeof r.id === 'string' && r.id ? r.id : aid('rule'),
    type: r.type,
    expr: String(r.expr ?? ''),
    op: r.op,
    expected: String(r.expected ?? ''),
    enabled: r.enabled !== false,
    note: String(r.note ?? ''),
  }
}

/** 创建默认前置/后置操作块 */
export function createAction(
  type: ActionType,
  phase: 'pre' | 'post',
  seed: Partial<ActionBlock> = {},
): ActionBlock {
  const base: ActionBlock = {
    id: aid('act'),
    type,
    enabled: true,
    name: '',
  }
  if (type === 'script') base.script = ''
  if (type === 'wait') base.ms = 500
  if (type === 'setVar') {
    base.key = ''
    base.value = ''
    base.target = 'run'
  }
  if (type === 'extract') {
    base.key = ''
    base.extractSource = 'json'
    base.extractMode = 'jsonPath'
    base.extractExpr = '$.data'
    base.target = 'run'
    base.unpack = false
  }
  if (type === 'assert') {
    base.rule = {
      id: aid('rule'),
      type: 'status',
      expr: '',
      op: 'eq',
      expected: '200',
      enabled: true,
      note: '',
    }
  }
  void phase
  return { ...base, ...seed, id: seed.id || base.id }
}

function normalizeActionList(raw: unknown, phase: 'pre' | 'post'): ActionBlock[] {
  if (!Array.isArray(raw)) return []
  const types: ActionType[] = ['script', 'wait', 'setVar', 'assert', 'extract']
  const out: ActionBlock[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue
    const b = item as Partial<ActionBlock>
    if (!b.type || !types.includes(b.type)) continue
    // 前置仅支持脚本 / 等待 / 设置变量；后置额外支持断言 / 提取变量
    if (phase === 'pre' && (b.type === 'assert' || b.type === 'extract')) continue
    const next = createAction(b.type, phase, {
      id: typeof b.id === 'string' && b.id ? b.id : undefined,
      enabled: b.enabled !== false,
      name: String(b.name ?? ''),
      script: typeof b.script === 'string' ? b.script : '',
      ms: typeof b.ms === 'number' && b.ms >= 0 ? b.ms : 500,
      key: String(b.key ?? ''),
      value: String(b.value ?? ''),
      target: b.target === 'env' ? 'env' : 'run',
      extractSource:
        b.extractSource === 'header' ||
        b.extractSource === 'status' ||
        b.extractSource === 'body'
          ? b.extractSource
          : 'json',
      extractMode:
        b.extractMode === 'regex' || b.extractMode === 'whole' ? b.extractMode : 'jsonPath',
      extractExpr: String(b.extractExpr ?? ''),
      unpack: b.unpack === true,
    })
    if (b.type === 'assert') next.rule = normalizeRule(b.rule) ?? next.rule
    out.push(next)
  }
  return out
}

export function normalizeRequestDefaults(raw: unknown): RequestDefaults {
  if (!raw || typeof raw !== 'object') return {}
  const r = raw as RequestDefaults
  const out: RequestDefaults = {}
  if (typeof r.timeoutMs === 'number' && r.timeoutMs > 0) out.timeoutMs = Math.round(r.timeoutMs)
  if (typeof r.followRedirects === 'boolean') out.followRedirects = r.followRedirects
  if (typeof r.maxRedirects === 'number' && r.maxRedirects >= 0)
    out.maxRedirects = Math.round(r.maxRedirects)
  if (typeof r.encodeUrl === 'boolean') out.encodeUrl = r.encodeUrl
  if (typeof r.defaultContentType === 'string' && r.defaultContentType.trim())
    out.defaultContentType = r.defaultContentType.trim()
  return out
}

const MATCH_KEYS = ['methodPath', 'operationId', 'query', 'body', 'header'] as const

function normalizeMatchKey(v: unknown): FolderConfig['matchKey'] {
  return typeof v === 'string' && (MATCH_KEYS as readonly string[]).includes(v)
    ? (v as FolderConfig['matchKey'])
    : undefined
}

/** 归一目录级公共配置 */
export function normalizeFolderConfig(raw: unknown): FolderConfig {
  if (!raw || typeof raw !== 'object') return {}
  const f = raw as Record<string, unknown>
  const out: FolderConfig = {
    headers: normalizeParamRows(f.headers),
    query: normalizeParamRows(f.query),
    variables: normalizeVariableRows(f.variables),
    requestDefaults: normalizeRequestDefaults(f.requestDefaults),
    preActions: normalizeActionList(f.preActions, 'pre'),
    postActions: normalizeActionList(f.postActions, 'post'),
  }
  if (typeof f.auth === 'string' && f.auth) out.auth = f.auth as FolderConfig['auth']
  if (typeof f.token === 'string') out.token = f.token
  if (f.authConfig && typeof f.authConfig === 'object')
    out.authConfig = { ...(f.authConfig as FolderConfig['authConfig']) }
  const mk = normalizeMatchKey(f.matchKey)
  if (mk) out.matchKey = mk
  if (f.visibility === 'shared' || f.visibility === 'private') out.visibility = f.visibility
  return out
}

/** 归一集合级配置（兼容旧数据并迁移旧 pre/post 脚本） */
export function normalizeCollectionConfig(raw?: Partial<CollectionConfig> | null): CollectionConfig {
  const c = (raw ?? {}) as Partial<CollectionConfig> & Record<string, unknown>
  const preActions = normalizeActionList(c.preActions, 'pre')
  const postActions = normalizeActionList(c.postActions, 'post')
  const legacyPre = typeof c.pre === 'string' ? c.pre : ''
  const legacyPost = typeof c.post === 'string' ? c.post : ''
  if (!preActions.length && legacyPre.trim())
    preActions.push(createAction('script', 'pre', { name: '集合前置脚本', script: legacyPre }))
  if (!postActions.length && legacyPost.trim())
    postActions.push(createAction('script', 'post', { name: '集合后置脚本', script: legacyPost }))
  const foldersRaw =
    c.folderConfigs && typeof c.folderConfigs === 'object' && !Array.isArray(c.folderConfigs)
      ? (c.folderConfigs as Record<string, unknown>)
      : {}
  const folderConfigs: Record<string, FolderConfig> = {}
  for (const [k, v] of Object.entries(foldersRaw)) folderConfigs[k] = normalizeFolderConfig(v)
  return {
    name: typeof c.name === 'string' ? c.name : '订单中心',
    description: typeof c.description === 'string' ? c.description : '',
    headers: normalizeParamRows(c.headers),
    query: normalizeParamRows(c.query),
    variables: normalizeVariableRows(c.variables),
    auth: (typeof c.auth === 'string' && c.auth ? c.auth : '无需认证') as CollectionConfig['auth'],
    token: typeof c.token === 'string' ? c.token : '',
    authConfig:
      c.authConfig && typeof c.authConfig === 'object' && !Array.isArray(c.authConfig)
        ? { ...(c.authConfig as CollectionConfig['authConfig']) }
        : {},
    requestDefaults: normalizeRequestDefaults(c.requestDefaults),
    pre: '',
    post: '',
    preActions,
    postActions,
    assertRules: Array.isArray(c.assertRules)
      ? c.assertRules.map(normalizeRule).filter((r): r is AssertRule => !!r)
      : [],
    matchKey: normalizeMatchKey(c.matchKey) ?? 'methodPath',
    visibility: c.visibility === 'private' ? 'private' : 'shared',
    folders: Array.isArray(c.folders) ? c.folders.map(String) : [],
    folderConfigs,
  }
}

/** 配置校验（轻量提示，不阻止保存） */
export function configIssues(cfg: {
  headers?: ParamRow[]
  query?: ParamRow[]
  variables?: VariableRow[]
  preActions?: ActionBlock[]
  postActions?: ActionBlock[]
  assertRules?: AssertRule[]
}): string[] {
  const issues: string[] = []
  const headerSeen = new Set<string>()
  for (const [i, r] of (cfg.headers ?? []).entries()) {
    if (r[4]) continue
    const name = String(r[0] ?? '').trim()
    if (!name && String(r[1] ?? '').trim()) issues.push(`请求头第 ${i + 1} 行缺少名称`)
    if (name) {
      const key = name.toLowerCase()
      if (headerSeen.has(key)) issues.push(`请求头「${name}」重复，后者会覆盖前者`)
      headerSeen.add(key)
    }
  }
  const varSeen = new Set<string>()
  for (const v of cfg.variables ?? []) {
    if (v.enabled === false) continue
    const key = String(v.key ?? '').trim()
    if (!key && String(v.value ?? '').trim()) issues.push('存在缺少名称的变量')
    if (!key) continue
    if (varSeen.has(key)) issues.push(`变量「${key}」重复定义`)
    varSeen.add(key)
  }
  for (const a of cfg.preActions ?? []) {
    if (a.enabled === false) continue
    if (a.type === 'setVar' && !String(a.key ?? '').trim())
      issues.push('前置操作「设置变量」缺少变量名')
  }
  for (const a of cfg.postActions ?? []) {
    if (a.enabled === false) continue
    if (a.type === 'extract') {
      const key = String(a.key ?? '').trim()
      if (!key) issues.push('后置操作「提取变量」缺少变量名')
      if (a.extractMode === 'jsonPath' && a.extractSource === 'json') {
        const path = String(a.extractExpr ?? '').trim()
        if (!path) issues.push(`提取变量${key ? `「${key}」` : ''}缺少 JSONPath`)
        else if (parseJsonPath(path) === null)
          issues.push(`提取变量${key ? `「${key}」` : ''} JSONPath 非法`) 
      }
    }
    if (a.type === 'assert' && a.rule) {
      if (!a.rule.expr && (a.rule.type === 'header' || a.rule.type === 'jsonPath' || a.rule.type === 'bodyRegex'))
        issues.push('断言规则缺少表达式 / 名称')
    }
  }
  for (const r of cfg.assertRules ?? []) {
    if (r.enabled === false) continue
    if (!r.expr && (r.type === 'header' || r.type === 'jsonPath' || r.type === 'bodyRegex'))
      issues.push(`断言规则（${r.type}）缺少表达式`)
    if (r.type === 'jsonPath' && r.expr && parseJsonPath(r.expr) === null)
      issues.push('断言 JSONPath 非法')
  }
  return [...new Set(issues)]
}
