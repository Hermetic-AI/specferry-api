/**
 * 测试运行器 / Mock 路由的纯函数工具（W06 / F20 / D07）：
 * - 运行条件与数据摘要：决定一次运行能否合并进已有报告（不可变历史报告）
 * - 数据行稳定 ID、敏感列识别与摘要（敏感值不落盘、不写入报告）
 * - 运行结果分类（passed / failed / error / skipped / cancelled / notRun / simulated）
 * - Mock 与 Webhook 统一路由表编译（稳定接口 ID、命中顺序、冲突检测、默认示例优先）
 *
 * 注意：单请求 / 批量的执行上下文构造器（createExecContext / RequestExecContext）位于
 * `@/stores/apis`，此处不重复实现；本模块只负责运行器层面的纯计算。
 */
import { pickExample } from '@/utils/examples'
import type { ApiItem } from '@/mocks/apis'
import type { ExecMode, ExecutorKind } from '@/exec/types'
import type { AssertionDetail } from '@/stores/apis'

/* ------------------------------------------------------------------ */
/* 基础：稳定序列化 / 摘要 / ID                                          */
/* ------------------------------------------------------------------ */

/** 键序无关的稳定 JSON 序列化（用于条件比较与摘要） */
export function stableStringify(value: unknown): string {
  if (value === null || typeof value !== 'object') return JSON.stringify(value) ?? 'null'
  if (Array.isArray(value)) return '[' + value.map((v) => stableStringify(v)).join(',') + ']'
  const obj = value as Record<string, unknown>
  const keys = Object.keys(obj)
    .filter((k) => obj[k] !== undefined)
    .sort()
  return '{' + keys.map((k) => JSON.stringify(k) + ':' + stableStringify(obj[k])).join(',') + '}'
}

/** 双 32 位哈希（不可逆摘要，仅用于版本 / 数据摘要，不存原文） */
export function stableHash(input: string): string {
  let h1 = 0x811c9dc5
  let h2 = 5381
  for (let i = 0; i < input.length; i += 1) {
    const c = input.charCodeAt(i)
    h1 ^= c
    h1 = Math.imul(h1, 0x01000193)
    h2 = (Math.imul(h2, 33) + c) | 0
  }
  return (h1 >>> 0).toString(16).padStart(8, '0') + (h2 >>> 0).toString(16).padStart(8, '0')
}

export function digestOf(value: unknown): string {
  return stableHash(stableStringify(value))
}

let runSeq = 0
export function createRunId(): string {
  runSeq += 1
  return `run-${Date.now().toString(36)}-${runSeq.toString(36)}-${Math.random().toString(36).slice(2, 6)}`
}

let reportSeq = 0
export function createReportId(): string {
  reportSeq += 1
  return `rpt-${Date.now().toString(36)}-${reportSeq.toString(36)}-${Math.random().toString(36).slice(2, 5)}`
}

let dataRowSeq = 0
/** 数据行稳定 ID（编辑单元格 / 切换迭代保持不变；重新导入 / 新增生成新 ID） */
export function newDataRowId(): string {
  dataRowSeq += 1
  return `dr-${Date.now().toString(36)}-${dataRowSeq.toString(36)}`
}

/* ------------------------------------------------------------------ */
/* 数据行：敏感列识别 / 摘要 / 掩码                                      */
/* ------------------------------------------------------------------ */

/** 列名命中即视为敏感列：值不写入报告 / 导出，仅参与不可逆摘要 */
const SENSITIVE_COLUMN_RE =
  /(pass(word|wd)?|pwd|secret|token|api[-_\s]?key|authorization|cookie|credential|private[-_\s]?key|session[-_]?id)/i

export function isSensitiveColumn(name: string): boolean {
  return SENSITIVE_COLUMN_RE.test(String(name ?? ''))
}

/** 收集数据行中敏感列的取值（用于 URL / 日志 / 报告脱敏，缺失时返回空数组） */
export function sensitiveValuesOfRow(
  headers: string[],
  values: Record<string, string>,
): string[] {
  const out: string[] = []
  for (const h of headers) {
    if (!isSensitiveColumn(h)) continue
    const v = values[h]
    if (typeof v === 'string' && v.length >= 2) out.push(v)
  }
  return out
}

/** 展示用掩码摘要（敏感列替换为掩码；非敏感列保留） */
export function maskDataRowValues(
  headers: string[],
  values: Record<string, string>,
): Record<string, string> {
  const out: Record<string, string> = {}
  for (const h of headers) {
    const v = values[h] ?? ''
    out[h] = isSensitiveColumn(h) ? (v ? '********' : '') : v
  }
  return out
}

/** 单行摘要（含稳定 ID 与列值；不可逆，用于报告行来源） */
export function rowDigestOf(id: string, values: Record<string, string>): string {
  const keys = Object.keys(values).sort()
  return stableHash(id + '|' + keys.map((k) => k + '=' + (values[k] ?? '')).join('&'))
}

/** 数据集摘要（列名 + 行顺序 + 每行稳定 ID 与取值；数据变化即产生新摘要 → 新建报告） */
export function dataDigestOf(
  headers: string[],
  rows: Array<{ id: string; values: Record<string, string> }>,
): string {
  const payload = {
    headers: [...headers],
    rows: rows.map((r) => ({
      id: r.id,
      values: headers.map((h) => r.values[h] ?? ''),
    })),
  }
  return digestOf(payload)
}

/* ------------------------------------------------------------------ */
/* 运行结果 / 条件 / 报告类型                                           */
/* ------------------------------------------------------------------ */

/** 单行运行结果状态（simulated = 模拟执行且断言通过，不计入真实 passed） */
export type RunOutcome =
  | 'passed'
  | 'failed'
  | 'error'
  | 'skipped'
  | 'cancelled'
  | 'notRun'
  | 'simulated'

export interface RunCounts {
  /** 报告记录的行数（含未执行 / 取消 / 跳过） */
  total: number
  /** 实际发起执行的行数（passed + failed + errors + simulated） */
  executed: number
  passed: number
  failed: number
  errors: number
  skipped: number
  cancelled: number
  notRun: number
  simulated: number
}

/** 运行条件（决定能否合并进已有报告：接口版本 / 数据摘要 / 环境 / 执行方式 / 迭代计划） */
export interface RunConditions {
  configVersion?: string
  /** 接口稳定 ID → 版本指纹 */
  apiVersions: Record<string, string>
  /** 接口版本汇总指纹（展示用） */
  interfaceVersion: string
  /** 迭代计划摘要（完整计划步骤顺序 + 迭代数） */
  planDigest: string
  /** 数据行摘要（含数据行数与顺序） */
  dataDigest: string
  dataRowCount: number
  envId: string
  envName: string
  mode: ExecMode
  modeLabel: string
  executor: ExecutorKind
  iterations: number
  scenarioId?: string
  scenarioName?: string
}

/** 条件比较键：仅比较决定实验含义的字段（不含名称 / 时间） */
export function conditionKeyOf(c: RunConditions): string {
  return stableStringify({
    apiVersions: c.apiVersions,
    planDigest: c.planDigest,
    dataDigest: c.dataDigest,
    dataRowCount: c.dataRowCount,
    env: c.envId || c.envName,
    configVersion: c.configVersion,
    scenarioId: c.scenarioId,
    mode: c.mode,
    executor: c.executor,
    iterations: c.iterations,
  })
}

export function sameRunConditions(a: RunConditions, b: RunConditions): boolean {
  return conditionKeyOf(a) === conditionKeyOf(b)
}

export function interfaceVersionOf(apiVersions: Record<string, string>): string {
  return digestOf(apiVersions)
}

export function planDigestOf(
  steps: Array<{ apiId: string; method: string; stepNo: number; bindings?:unknown[] }>,
  iterations: number,
): string {
  return digestOf({
    iterations,
    steps: steps.map((s) => [s.apiId, s.method.toUpperCase(), s.stepNo,...(s.bindings??[])]),
  })
}

/** 行来源字段（每条报告行固化） */
export interface RunRow {
  key: string
  /** 历史报告可能没有稳定标识，禁止用行号代替。 */
  stepId?: string
  /** 该行实际来源运行 runId */
  runId: string
  idx: number
  apiId: string
  apiVersion: string
  name: string
  method: string
  /** 实际发送的请求地址摘要（密钥 / 数据行敏感值已脱敏） */
  url?: string
  stepLabel: string
  stepIndex: number
  iteration: number
  /** 数据行下标（0 起；无数据文件时缺省） */
  dataRow?: number
  /** 数据行稳定 ID（缺省仅无数据文件时） */
  dataRowId?: string
  /** 该数据行摘要（不落原文） */
  dataDigest?: string
  /** 重试次数：首次执行为 1，同条件重跑同一行递增 */
  attempt: number
  outcome: RunOutcome
  /** 是否为模拟执行（执行方式为 sim；结果不记为真实通过） */
  simulated: boolean
  pass: boolean
  notSent: boolean
  preFailed: boolean
  skipped: boolean
  /** HTTP 状态码 / 协议数字状态（非运行结果状态；运行结果见 outcome） */
  status: number
  statusText: string
  elapsed: number
  assertions: AssertionDetail[]
  scriptError?: string
  logs: string[]
  /** 响应正文（已脱敏；仅运行期间留存用于详情查看，超长截断，不写入持久化与导出） */
  responseBody?: string
  /** 响应正文被截断标记 */
  responseBodyTruncated?: boolean
  error?: string
  /** 行开始时间 ISO */
  startedAt: string
  /** 行结束时间 ISO */
  executedAt: string
  envId: string
  envName: string
  mode: ExecMode
  modeLabel: string
  executor: ExecutorKind
  requestId?: string
}

/** 一份运行报告：固化条件、来源与计数；历史报告不因后续运行被改写 */
export interface RunReport {
  projectName?: string
  revision?: number
  stepIds?: string[]
  selectedRowIds?: string[]
  /** 局部调试的原始步骤范围。按数据行重跑时不得扩大执行范围。 */
  debugStepIds?: string[]
  configVersion?: string
  id: string
  /** 最近一次并入该报告的 runId */
  runId: string
  /** 创建该报告的 runId（不可变） */
  originRunId: string
  /** 所有并入该报告的 runId 列表（按时间顺序） */
  sourceRunIds: string[]
  /** 条件不同而新建报告时关联的上次运行 */
  parentRunId?: string
  linkedRunId?: string
  linkedReportId?: string
  startedAt: string
  finishedAt: string
  /** 条件字段（同 RunConditions） */
  mode: ExecMode
  modeLabel: string
  executor: ExecutorKind
  envId: string
  envName: string
  scenarioId?: string
  scenarioName?: string
  iterations: number
  dataDigest: string
  dataRowCount: number
  apiVersions: Record<string, string>
  interfaceVersion: string
  planDigest: string
  conditionKey: string
  /** 计数 */
  total: number
  executed: number
  passed: number
  failed: number
  errors: number
  skipped: number
  cancelled: number
  notRun: number
  simulated: number
  stopped: boolean
  haltedBy?: string
  /** 报告条件对应的完整计划请求数 */
  selected: number
  assertStop: boolean
  /** 运行前确认的实际目标摘要（P0·02：变量环境 + 脱敏后目标主机，与确认框同一口径） */
  targetSummary?: string
  rows: RunRow[]
}

export function summarizeRows(rows: Array<Pick<RunRow, 'outcome'>>): RunCounts {
  const c: RunCounts = {
    total: rows.length,
    executed: 0,
    passed: 0,
    failed: 0,
    errors: 0,
    skipped: 0,
    cancelled: 0,
    notRun: 0,
    simulated: 0,
  }
  for (const r of rows) {
    switch (r.outcome) {
      case 'passed':
        c.passed += 1
        c.executed += 1
        break
      case 'failed':
        c.failed += 1
        c.executed += 1
        break
      case 'error':
        c.errors += 1
        c.executed += 1
        break
      case 'simulated':
        c.simulated += 1
        c.executed += 1
        break
      case 'skipped':
        c.skipped += 1
        break
      case 'cancelled':
        c.cancelled += 1
        break
      case 'notRun':
        c.notRun += 1
        break
    }
  }
  return c
}

export interface OutcomeInput {
  mode: ExecMode
  ok: boolean
  status?: number
  method?: string
  notSent: boolean
  preFailed: boolean
  skipped: boolean
  scriptError?: string
  assertions: Array<{ pass: boolean }>
  error?: { phase?: string; message?: string }
  /** 用户主动取消（停止运行 / abort） */
  cancelled?: boolean
}

/**
 * 统一结果分类：
 * - 模拟执行通过 → simulated（不计为真实 passed；断言失败仍记 failed 并保留 simulated 标记）
 * - 未发送 / 脚本错误 / 网络错误 → error；删除接口等显式跳过 → skipped；用户取消 → cancelled
 */
export function classifyOutcome(input: OutcomeInput): RunOutcome {
  if (input.cancelled) return 'cancelled'
  if (input.skipped) return 'skipped'
  if (input.notSent) return 'error'
  if (input.scriptError) return 'failed'
  const assertions = input.assertions ?? []
  const assertionsOk = assertions.every((a) => a.pass)
  const status = input.status ?? 0
  const statusOk = !input.error && input.ok && (status < 400 || input.method === 'WS')
  if (!statusOk) return 'error'
  if (!assertionsOk) return 'failed'
  if (input.mode === 'sim') return 'simulated'
  return 'passed'
}

type RowIdentity = Pick<RunRow, 'apiId' | 'iteration' | 'dataRowId' | 'stepId' | 'stepIndex'>

/** 老报告保留展示和比较能力，重跑入口只接受有稳定步骤 ID 的记录。 */
export function runRowIdentity(row: RowIdentity): string {
  return JSON.stringify([row.iteration, row.dataRowId, row.stepId ?? row.stepIndex, row.apiId])
}

export function nextAttemptFor(
  rows: Array<RowIdentity & { attempt: number }>,
  target: RowIdentity,
): number {
  const id = runRowIdentity(target)
  let max = 0
  for (const r of rows) {
    if (runRowIdentity(r) === id && r.attempt > max) max = r.attempt
  }
  return max + 1
}

/**
 * 选择合并目标：仅当已有报告条件完全相同时合并；否则返回 -1 并给出需要关联的上次运行。
 * 搜索最近创建的同条件报告。
 */
export function findMergeTarget(
  reports: Array<Pick<RunReport, 'id' | 'runId' | 'conditionKey'>>,
  conditionKey: string,
): { index: number; linkedRunId?: string; linkedReportId?: string } {
  for (let i = reports.length - 1; i >= 0; i -= 1) {
    const r = reports[i]
    if (r && r.conditionKey === conditionKey) return { index: i }
  }
  const last = reports[reports.length - 1]
  return {
    index: -1,
    linkedRunId: last?.runId,
    linkedReportId: last?.id,
  }
}

/* ------------------------------------------------------------------ */
/* D07 Mock / Webhook 统一路由表                                         */
/* ------------------------------------------------------------------ */

export type MockRouteSource = 'defaultExample' | 'example' | 'fallback' | 'webhook'

export interface CompiledMockRoute {
  /** 稳定路由 ID（HTTP: http-<接口稳定ID>；Webhook: webhook-<接口稳定ID>） */
  id: string
  apiId: string
  name: string
  method: string
  path: string
  status: number
  headers: [string, string][]
  body: string
  delayMs?: number
  webhook: boolean
  kind: 'http' | 'webhook'
  /** 命中顺序（1 起；数组顺序即主进程首次匹配顺序） */
  order: number
  source: MockRouteSource
  exampleName?: string
}

export interface MockRouteConflict {
  kind: 'duplicate' | 'overlap'
  /** 被跳过 / 被遮蔽的路由 ID 与信息 */
  id: string
  apiId?: string
  order?: number
  method: string
  path: string
  name: string
  /** 先命中的路由 */
  shadowedBy?: { id: string; order: number; method: string; path: string; name: string }
  message: string
}

export interface MockRouteTable {
  port: number
  /** 实际注册并参与首次匹配的路由（数组顺序 = 命中顺序） */
  routes: CompiledMockRoute[]
  order: Array<{
    order: number
    id: string
    apiId: string
    name: string
    method: string
    path: string
    kind: 'http' | 'webhook'
  }>
  conflicts: MockRouteConflict[]
  /** 因完全重复被跳过的路由 */
  skipped: CompiledMockRoute[]
}

export const DEFAULT_MOCK_PORT = 4010
const MOCK_HTTP_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS']

/** 由接口 URL 推导 Mock 路径：{{baseUrl}} 剥离；其余 {{var}} 转 :var；去查询串 */
export function mockPathOf(url: string): string {
  let s = String(url || '')
    .replace(/\{\{\s*baseUrl\s*\}\}/gi, '')
    .replace(/\{\{(\w+)\}\}/g, ':$1')
    .trim()
  if (/^https?:\/\//i.test(s)) {
    try {
      s = new URL(s).pathname
    } catch {
      /* ignore */
    }
  }
  s = s.split('?')[0] ?? '/'
  if (!s.startsWith('/')) s = '/' + s
  s = s.replace(/\/{2,}/g, '/')
  return s || '/'
}

/** 接口稳定 ID（缺失时退回分组+名称，再退回下标） */
export function stableApiKey(x: Pick<ApiItem, 'id' | 'g' | 'name'>, index: number): string {
  if (x.id) return x.id
  const byName = `${x.g}-${x.name}`.trim()
  return byName || `idx-${index}`
}

export function webhookRouteId(x: Pick<ApiItem, 'id' | 'g' | 'name'>, index = 0): string {
  const base = x.id ?? `${x.g}${x.name}`
  return base ? `webhook-${base}` : `webhook-idx-${index}`
}

function segmentsOf(path: string): string[] {
  return String(path || '/')
    .split('?')[0]
    ?.split('/')
    .filter(Boolean) ?? []
}

function methodsOverlap(a: string, b: string): boolean {
  const x = String(a || 'GET').toUpperCase()
  const y = String(b || 'GET').toUpperCase()
  return x === y || x === '*' || y === '*' || x === 'ANY' || y === 'ANY'
}

function pathPatternsOverlap(a: string, b: string): boolean {
  const pa = segmentsOf(a)
  const pb = segmentsOf(b)
  if (pa.includes('*') || pb.includes('*')) return true
  if (pa.length !== pb.length) return false
  for (let i = 0; i < pa.length; i += 1) {
    const x = pa[i] ?? ''
    const y = pb[i] ?? ''
    if (x === y) continue
    if (x.startsWith(':') || y.startsWith(':')) continue
    return false
  }
  return true
}

function samePathShape(a: string, b: string): boolean {
  return segmentsOf(a).join('/') === segmentsOf(b).join('/')
}

/**
 * 编译 Mock 与 Webhook 的统一路由表（D07）：
 * - 路由 ID 基于稳定接口 ID，顺序固定为「HTTP 路由（集合顺序）→ Webhook 路由（集合顺序）」
 * - 默认示例优先读取接口 defaultExampleId（其次第一个可用示例，最后回退默认 JSON）
 * - 完全重复的路由被跳过并记入冲突；部分重叠（如 HTTP 与 Webhook 同路径 / 动态段遮蔽）
 *   保留在表中但标记重叠冲突与实际命中顺序
 */
export function compileMockRoutes(
  items: ApiItem[],
  port: number = DEFAULT_MOCK_PORT,
): MockRouteTable {
  const safePort =
    Number.isInteger(port) && port >= 0 && port <= 65535 ? port : DEFAULT_MOCK_PORT
  const conflicts: MockRouteConflict[] = []
  const skipped: CompiledMockRoute[] = []
  const accepted: CompiledMockRoute[] = []

  const pushRoute = (candidate: Omit<CompiledMockRoute, 'order'>): void => {
    const exact = accepted.find(
      (r) => methodsOverlap(r.method, candidate.method) && samePathShape(r.path, candidate.path) &&
        (r.method.toUpperCase() === candidate.method.toUpperCase() ||
          (r.method === '*' && candidate.method === '*')),
    )
    if (exact) {
      const conflict: MockRouteConflict = {
        kind: 'duplicate',
        id: candidate.id,
        apiId: candidate.apiId,
        method: candidate.method,
        path: candidate.path,
        name: candidate.name,
        shadowedBy: { id: exact.id, order: exact.order, method: exact.method, path: exact.path, name: exact.name },
        message: `${candidate.method} ${candidate.path} · 「${candidate.name}」与第 ${exact.order} 条「${exact.name}」重复，已跳过`,
      }
      conflicts.push(conflict)
      skipped.push({ ...candidate, order: 0 })
      return
    }
    const order = accepted.length + 1
    const route: CompiledMockRoute = { ...candidate, order }
    const overlap = accepted.find(
      (r) => methodsOverlap(r.method, route.method) && pathPatternsOverlap(r.path, route.path),
    )
    if (overlap) {
      conflicts.push({
        kind: 'overlap',
        id: route.id,
        apiId: route.apiId,
        order: route.order,
        method: route.method,
        path: route.path,
        name: route.name,
        shadowedBy: {
          id: overlap.id,
          order: overlap.order,
          method: overlap.method,
          path: overlap.path,
          name: overlap.name,
        },
        message: `第 ${route.order} 条 ${route.method} ${route.path} · 「${route.name}」与第 ${overlap.order} 条 ${overlap.method} ${overlap.path} · 「${overlap.name}」路径/方法重叠：重叠范围内先命中的第 ${overlap.order} 条生效`,
      })
    }
    accepted.push(route)
  }

  items.forEach((x, i) => {
    if (!MOCK_HTTP_METHODS.includes(x.m)) return
    const ex = pickExample(x)
    const isDefault =
      !!ex && !!x.defaultExampleId && x.defaultExampleId === ex.id
    const source: MockRouteSource = ex ? (isDefault ? 'defaultExample' : 'example') : 'fallback'
    const path = mockPathOf(x.url)
    pushRoute({
      id: `http-${stableApiKey(x, i)}`,
      apiId: x.id ?? '',
      name: x.name,
      method: x.m,
      path,
      status: ex?.status ?? 200,
      headers: ex?.headers?.length
        ? ex.headers
        : [['Content-Type', 'application/json; charset=utf-8']],
      body: ex?.body ?? JSON.stringify({ code: 0, message: 'mock', data: { api: x.name } }, null, 2),
      webhook: false,
      kind: 'http',
      source,
      ...(ex?.name ? { exampleName: ex.name } : {}),
    })
  })

  items.forEach((x, i) => {
    if (x.m !== 'WEBHOOK' || x.scratch) return
    pushRoute({
      id: webhookRouteId(x, i),
      apiId: x.id ?? '',
      name: x.name,
      method: '*',
      path: mockPathOf(x.url),
      status: 200,
      headers: [['content-type', 'application/json']],
      body: JSON.stringify({ code: 0, message: 'webhook received', webhook: x.name }),
      webhook: true,
      kind: 'webhook',
      source: 'webhook',
    })
  })

  return {
    port: safePort,
    routes: accepted,
    order: accepted.map((r) => ({
      order: r.order,
      id: r.id,
      apiId: r.apiId,
      name: r.name,
      method: r.method,
      path: r.path,
      kind: r.kind,
    })),
    conflicts,
    skipped,
  }
}

/** 数据行视图模型（稳定 dataRowId + 列值；仅内存，不落盘） */
export interface DataRow {
  id: string
  values: Record<string, string>
}

/** 格式化来源 runId（UI 展示用短标识） */
export function shortRunId(runId: string | undefined): string {
  if (!runId) return '—'
  const s = String(runId)
  return s.length <= 18 ? s : s.slice(0, 18) + '…'
}
