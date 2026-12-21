<script setup lang="ts">
import {debugScope,type DebugRange,issue,resolveInputs,normalizeBindings,type Input} from '@/utils/flow'
import {defineAsyncComponent} from 'vue'
const ScenarioCanvas=defineAsyncComponent(()=>import('./ScenarioCanvas.vue'))
import {traceFields,type FlowTrace} from './flowTrace'
import type { StepFeedback } from './scenarioLayout'
import WorkbenchDialog from '@/components/layout/WorkbenchDialog.vue'

import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  apiVersionOf,
  createExecContext,
  useApis,
  useOnlineApis,
} from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { requestPrivacy } from '@/vars/requestPrivacy'
import { planUnits, identityOf, targetOrigin, wireMethod, writes, type PlanStep, type RunUnit, type Retry } from './runPlan'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { scenarioScope, useActiveScenarios } from '@/stores/scenarios'
import { execModeSupport, resolveExecutor } from '@/exec'
import type { ExecKind, ExecMode, ExecutorKind } from '@/exec/types'
import { protoOf, type HttpMethod } from '@/mocks/apis'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import { methodLabel } from '@/mocks/project'
import RunConfirmDialog from '@/components/domain/RunConfirmDialog.vue'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import { splitJsonParts, type JsonTextPart } from '@/utils/json'
import { isPlaceholderSecretValue } from '@/vars/mask'
import { desktopApi } from '@/desktop'
import { desktopSettings } from '@/desktop/settings'
import type { DesktopMockHit, DesktopMockStatus } from '@/desktop/types'
import {
  classifyOutcome,
  compileMockRoutes,
  conditionKeyOf,
  createReportId,
  createRunId,
  dataDigestOf,
  interfaceVersionOf,
  isSensitiveColumn,
  newDataRowId,
  nextAttemptFor,
  planDigestOf,
  runRowIdentity,
  sensitiveValuesOfRow,
  shortRunId,
  summarizeRows,
  type CompiledMockRoute,
  type DataRow,
  type MockRouteConflict,
  type RunConditions,
  type RunOutcome,
  type RunReport,
  type RunRow,
} from '@/utils/runContext'

/**
 * 自动化测试页：
 * - 集合运行：按列表顺序真实执行选中的请求（共享运行变量，跨步骤 setRun / 提取传递）
 * - 场景运行：按自定义场景步骤顺序执行（同一接口可重复执行，支持间隔与遇错停止）
 * - 每轮运行启动时固定环境 ID 与执行方式；运行中切换顶部环境只影响下一轮
 * - CSV / JSON 行数据 + 迭代次数：每行独立运行变量，支持只重跑选中数据行
 * - Mock 服务：桌面端启动本地 HTTP Mock Server（从接口示例生成路由，也支持延迟），查看命中日志
 * - 运行记录：最近一次运行结果（可导出 JSON / JUnit 报告）
 */
const TABS = ['集合运行', 'Mock 服务', '运行记录']

const router = useRouter()
const canvasPage = router.currentRoute.value.name === 'canvas'
const runnerOpen = ref(false)
function openRunner(tab:0|2){
  project.view = tab
  runnerOpen.value = true
}
const scope = scenarioScope()
const source = useDataSource()
const apis = scope ? useOnlineApis() : useApis()
const project = useProject()
const session = useSession()
const ui = useUi()
const scenarios = useActiveScenarios()

const desktop = desktopApi()
const MODE_LABEL: Record<ExecMode, string> = {
  browser: '浏览器直连',
  proxy: '开发代理',
  sim: '模拟执行',
  agent: '本地 Agent',
}
const EXEC_MODES: ExecMode[] = ['browser', 'proxy', 'sim', 'agent']
const OUTCOME_LABEL: Record<RunOutcome, string> = {
  passed: '通过',
  failed: '失败',
  error: '错误',
  skipped: '跳过',
  cancelled: '已取消',
  notRun: '未执行',
  simulated: '模拟通过',
}
const execLabel = computed(() => MODE_LABEL[apis.execMode] ?? apis.execMode)

/** 接口方法 → 执行引擎协议种类（D03 统一支持表校验用） */
function kindOfMethod(m: string): ExecKind {
  const p = protoOf(m as HttpMethod)
  return p === 'HTTP' ? 'http' : (p.toLowerCase() as ExecKind)
}

function onExecModeChange(ev: Event): void {
  const v = (ev.target as HTMLSelectElement).value as ExecMode
  if (EXEC_MODES.includes(v)) apis.setExecMode(v)
}

/* ---------------- 运行模式 / 计划 ---------------- */
const hasOverview = ref(false)
onMounted(() => { hasOverview.value = !!document.getElementById('runOverview') })
const runKind = ref<'collection' | 'scenario'>('collection')

/** 场景侧栏显式选择场景后，测试页切到场景运行（即使重复点击同一场景） */
watch(
  () => scenarios.pickedTick,
  () => {
    runKind.value = 'scenario'
    project.view = 0
  },
)

interface ScStepView {
  key: string
  stepNo: number
  idx: number
  apiId: string
  name: string
  method: string
  label: string
}

/** 当前场景的启用步骤（按场景步骤顺序，不改变接口树排序） */
const activeSteps = computed<ScStepView[]>(() => {
  const sc = scenarios.active
  if (!sc) return []
  return sc.steps
    .map((s, i) => {
      const idx = apis.items.findIndex((a) => a.id === s.apiId)
      const x = idx >= 0 ? apis.items[idx] : undefined
      return {
        key: s.id,
        stepNo: i + 1,
        idx,
        apiId: s.apiId,
        name: x?.name ?? '（已删除接口）',
        method: x?.m ?? '',
        label: s.script || '',
      }
    }).filter((_,i)=>sc.steps[i]?.enabled!==false)
})

/** 勾选项共享到 apis store（场景侧栏可载入场景步骤，A07） */
const selected = computed({
  get: () => apis.runnerSelected,
  set: (v) => (apis.runnerSelected = v),
})
const running = ref(false)
const runningTotal = ref(0)
const runningContext = ref<{modeLabel:string; envName:string}>()
const stopRequested = ref(false)

/* ---------------- 数据文件（CSV / JSON，可粘贴 / 编辑） ---------------- */
const iterations = ref(1)
const assertStop = ref(false)
/** 有限并发度：默认 1（顺序执行），1-8 */
const concurrency = ref(1)
/** 写操作显式开关：默认不勾选（需显式选择才允许运行写操作） */
const allowWriteOps = ref(false)
const dataFileName = ref('')
const dataHeaders = ref<string[]>([])
/** 数据行（仅内存，不落盘；敏感列仅参与不可逆摘要，不写入报告 / 导出） */
const dataRows = ref<DataRow[]>([])
const dataError = ref('')
const selectedDataRows = ref<Set<number>>(new Set())
const pasteText = ref('')

/** 当前数据表摘要（条件固化用；变化即视为不同数据条件） */
const currentDataDigest = computed(() => dataDigestOf(dataHeaders.value, dataRows.value))

function dataValue(v: unknown): string {
  if (v === null || v === undefined) return ''
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}

function parseCsvText(text: string): { headers: string[]; rows: Record<string, string>[]; error?: string } {
  const src = text.replace(/^\uFEFF/, '')
  const lines: string[][] = []
  let row: string[] = []
  let cell = ''
  let inQ = false
  for (let i = 0; i < src.length; i++) {
    const ch = src[i]!
    if (inQ) {
      if (ch === '"') {
        if (src[i + 1] === '"') {
          cell += '"'
          i++
        } else inQ = false
      } else cell += ch
    } else if (ch === '"') inQ = true
    else if (ch === ',') {
      row.push(cell)
      cell = ''
    } else if (ch === '\n' || ch === '\r') {
      if (ch === '\r' && src[i + 1] === '\n') i++
      row.push(cell)
      cell = ''
      if (row.some((c) => c.trim() !== '')) lines.push(row)
      row = []
    } else cell += ch
  }
  if (inQ) return { headers: [], rows: [], error: 'CSV 引号未闭合' }
  if (cell.length || row.length) {
    row.push(cell)
    if (row.some((c) => c.trim() !== '')) lines.push(row)
  }
  if (!lines.length) return { headers: [], rows: [], error: 'CSV 文件为空' }
  const headerLine = lines[0]!
  const headers = headerLine.map((h, i) => h.trim() || `列${i + 1}`)
  const rows = lines.slice(1).map((cells) => {
    const obj: Record<string, string> = {}
    headers.forEach((h, i) => {
      obj[h] = cells[i] ?? ''
    })
    return obj
  })
  return { headers, rows }
}

function parseJsonData(text: string): { headers: string[]; rows: Record<string, string>[]; error?: string } {
  let parsed: unknown
  try {
    parsed = JSON.parse(text.replace(/^\uFEFF/, '')) as unknown
  } catch {
    return { headers: [], rows: [], error: 'JSON 解析失败，请检查格式' }
  }
  if (!Array.isArray(parsed)) return { headers: [], rows: [], error: 'JSON 数据文件需为对象数组（如 [{"id":1}]）' }
  const headers: string[] = []
  const seen = new Set<string>()
  const rows: Record<string, string>[] = []
  for (let i = 0; i < parsed.length; i++) {
    const item = parsed[i]
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      return { headers: [], rows: [], error: `第 ${i + 1} 条数据不是对象` }
    }
    const obj: Record<string, string> = {}
    for (const [k, v] of Object.entries(item as Record<string, unknown>)) {
      obj[k] = dataValue(v)
      if (!seen.has(k)) {
        seen.add(k)
        headers.push(k)
      }
    }
    rows.push(obj)
  }
  return { headers, rows }
}

let dataRead = 0
async function onDataFile(ev: Event): Promise<void> {
  const input = ev.target as HTMLInputElement
  const f = input.files?.[0]
  if (!f) return
  const read = ++dataRead
  input.value = ''
  dataFileName.value = f.name
  dataError.value = '正在读取数据文件'
  let text = ''
  try {
    text = await f.text()
    if (read !== dataRead) return
  } catch (err) {
    if (read !== dataRead) return
    dataError.value = '读取文件失败：' + (err instanceof Error ? err.message : String(err))
    input.value = ''
    return
  }
  const isJson = /\.json$/i.test(f.name)
  const res = isJson ? parseJsonData(text) : parseCsvText(text)
  applyParsedData(res, `数据文件「${f.name}」`)
}

function applyParsedData(
  res: { headers: string[]; rows: Record<string, string>[]; error?: string },
  label: string,
): void {
  if (res.error) {
    dataError.value = res.error
    dataHeaders.value = []
    dataRows.value = []
    selectedDataRows.value = new Set()
    return
  }
  dataError.value = res.rows.length ? '' : `${label}没有数据行（仅有表头）`
  dataHeaders.value = res.headers
  // 每行生成稳定 dataRowId；文件 / 粘贴重新导入生成新 ID
  dataRows.value = res.rows.map((values) => ({ id: newDataRowId(), values }))
  selectedDataRows.value = new Set(res.rows.map((_, i) => i))
}

/** 粘贴导入 CSV / JSON 数据（自动识别） */
function importPastedData(): void {
  dataRead++
  const text = pasteText.value.trim()
  if (!text) {
    dataError.value = '请先粘贴 CSV 或 JSON 数据'
    return
  }
  const isJson = /^[[{]/.test(text)
  const res = isJson ? parseJsonData(text) : parseCsvText(text)
  dataFileName.value = '粘贴数据'
  applyParsedData(res, '粘贴数据')
  if (!res.error) {
    pasteText.value = ''
    ui.toast(`已导入 ${res.rows.length} 行数据（仅保存在当前会话内存）`)
  }
}

/** 新增空数据行（保留当前列结构） */
function addDataRow(): void {
  if (dataError.value) return
  dataFileName.value ||= '手工输入'
  if (!dataHeaders.value.length) dataHeaders.value = ['value']
  const values: Record<string, string> = {}
  for (const h of dataHeaders.value) values[h] = ''
  dataRows.value.push({ id: newDataRowId(), values })
  selectedDataRows.value = new Set([...selectedDataRows.value, dataRows.value.length - 1])
}

/** 删除数据行（保留其余行稳定 ID） */
function removeDataRow(i: number): void {
  if (i < 0 || i >= dataRows.value.length) return
  dataRows.value.splice(i, 1)
  const next = new Set<number>()
  for (const sel of selectedDataRows.value) {
    if (sel < i) next.add(sel)
    else if (sel > i) next.add(sel - 1)
  }
  selectedDataRows.value = next
}

function clearData(): void {
  dataRead++
  dataFileName.value = ''
  dataHeaders.value = []
  dataRows.value = []
  dataError.value = ''
  selectedDataRows.value = new Set()
  pasteText.value = ''
}

function toggleDataRow(i: number): void {
  const next = new Set(selectedDataRows.value)
  if (next.has(i)) next.delete(i)
  else next.add(i)
  selectedDataRows.value = next
}

/* ---------------- 运行报告 / 条件（W06：不可变 runId、条件合并、来源固化） ---------------- */
const reports = ref<RunReport[]>([])
const activeReportId = ref('')
const lastReport = computed<RunReport | null>(() => {
  if (!reports.value.length) return null
  return (
    reports.value.find((r) => r.id === activeReportId.value) ??
    reports.value[reports.value.length - 1] ??
    null
  )
})
const rows = computed<RunRow[]>(() => lastReport.value?.rows ?? [])

type ReportFilter = 'all' | 'failed' | 'passed' | 'simulated' | 'skipped' | 'cancelled' | 'notRun'
const REPORT_FILTERS: Array<{ value: ReportFilter; label: string }> = [
  { value: 'all', label: '全部' },
  { value: 'failed', label: '失败 / 错误' },
  { value: 'passed', label: '真实通过' },
  { value: 'simulated', label: '模拟通过' },
  { value: 'skipped', label: '跳过' },
  { value: 'cancelled', label: '已取消' },
  { value: 'notRun', label: '未执行' },
]
const reportFilter = ref<ReportFilter>('all')
const filteredRows = computed<RunRow[]>(() => {
  const list = rows.value
  const f = reportFilter.value
  if (f === 'all') return list
  if (f === 'failed') return list.filter((r) => r.outcome === 'failed' || r.outcome === 'error')
  return list.filter((r) => r.outcome === f)
})

function setActiveReport(id: string): void {
  if (reports.value.some((r) => r.id === id)) activeReportId.value = id
}
function reportOutcomeLabel(r: RunRow): string {
  return OUTCOME_LABEL[r.outcome] ?? r.outcome
}
/** 运行中实时进度行（仅 UI 进度展示；最终结果以报告为准） */
const liveRows = ref<RunRow[]>([])
const feedback = ref<Record<string,StepFeedback>>({})
const traces = ref<FlowTrace[]>([])
const runSummary = ref('')
const breaks = ref<string[]>([])
const paused = ref('')
let releasePause: ((step:boolean)=>void) | undefined
function resume(step:boolean) { releasePause?.(step) }
function waitForResume(id:string,signal:AbortSignal) {
  return new Promise<boolean>((resolve)=>{
    const abort = () => finish(false)
    function finish(single:boolean) {
      signal.removeEventListener('abort',abort)
      paused.value=''
      releasePause=undefined
      resolve(single)
    }
    paused.value=id
    releasePause=finish
    if(signal.aborted) abort()
    else signal.addEventListener('abort',abort,{once:true})
  })
}
watch(() => scenarios.active?.id, () => {
  feedback.value = {}
  traces.value = []
  breaks.value = []
  liveRows.value = []
  runSummary.value = ''
})
let controller: AbortController | null = null

/** 可运行接口（HTTP 方法含 HEAD/OPTIONS；WS/MCP/A2A 由单独协议流程覆盖） */
const runnable = computed(() =>
  apis.items
    .map((x, i) => ({ x, i }))
    .filter(({ x }) => ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS', 'SSE'].includes(x.m)),
)

/** 脚本日志行分片：行内 JSON 走 JsonViewer 结构化展示，其余按原文（按行缓存保持折叠状态稳定） */
const logPartsCache = new Map<string, JsonTextPart[]>()
function logLineParts(line: string): JsonTextPart[] {
  let hit = logPartsCache.get(line)
  if (!hit) {
    hit = splitJsonParts(line) ?? [{ text: line }]
    logPartsCache.set(line, hit)
  }
  return hit
}

/* ---------------- 会话内状态保持（跳转 / 刷新后原路返回） ---------------- */
const VIEW_STATE_KEY = 'specferry:test-view:state' + (scope ? ':' + scope : '')

/** 持久化的运行行摘要（RunRow 去掉脚本日志；URL 已在记录时脱敏，不含正文与密钥） */
type SavedRunRow = Omit<RunRow, 'logs'>
type SavedRunReport = Omit<RunReport, 'rows'> & { rows: SavedRunRow[] }

interface SavedViewState {
  tab: number
  runKind: 'collection' | 'scenario'
  /** 场景运行时选中的场景 ID（集合身份全局唯一，无需另存） */
  scenarioId: string
  /** 勾选范围的稳定 itemId 列表 */
  selectedItemIds: string[]
  reports?: SavedRunReport[]
  activeReportId?: string
  reportFilter?: string
}

/** 密钥值列表（环境 + 集合变量中标记 secret 的值，URL 摘要脱敏用） */
// 版本只在本页面有效，重载后无法确认等价，保守地创建关联报告。密钥不参与可导出的摘要。
let configVersion = createRunId()
watch([() => project.envs, () => project.globalVars, () => apis.collection,
  () => apis.runVars, () => desktopSettings], () => { configVersion = createRunId() },
  {deep:true, flush:'sync'})

const secretValues = computed<string[]>(() => {
  const out: string[] = []
  const push = (v: { value: string; secret?: boolean; type?: string }): void => {
    if ((v.secret === true || v.type === 'secret') && v.value && !isPlaceholderSecretValue(v.value)) {
      out.push(v.value)
    }
  }
  project.globalVars.forEach(push)
  for (const e of project.envs) e.vars.forEach(push)
  for (const v of apis.collection.variables) push(v)
  return out
})

/** 只存摘要 / 状态 / 断言 / 耗时，脚本日志等正文不落存储；数据行原文不进入报告 */
function toSavedRow(r: RunRow): SavedRunRow {
  const copy: RunRow = { ...r }
  delete (copy as Partial<RunRow>).logs
  return copy as SavedRunRow
}

function saveViewState(): void {
  if (stateDisabled.value) return
  try {
    const state: SavedViewState = {
      tab: project.view,
      runKind: runKind.value,
      scenarioId: scenarios.active?.id ?? '',
      selectedItemIds: [...selected.value]
        .map((i) => apis.items[i]?.id ?? '')
        .filter(Boolean),
      reports: reports.value.map((rp) => ({
        ...rp,
        rows: rp.rows.map(toSavedRow),
      })),
      activeReportId: activeReportId.value,
      reportFilter: reportFilter.value,
    }
    sessionStorage.setItem(VIEW_STATE_KEY, JSON.stringify(state))
  } catch {
    /* 存储失败（如隐私模式）不影响主流程 */
  }
}

/** 挂载时恢复跳转 / 刷新前保存的状态；无保存时返回 false 走默认初始化 */
function restoreViewState(): boolean {
  let raw: string | null = null
  try {
    raw = sessionStorage.getItem(VIEW_STATE_KEY)
  } catch {
    raw = null
  }
  if (!raw) return false
  let state: SavedViewState
  try {
    state = JSON.parse(raw) as SavedViewState
  } catch {
    return false
  }
  if (state.runKind === 'scenario' && state.scenarioId) scenarios.setActive(state.scenarioId)
  runKind.value = state.runKind === 'scenario' ? 'scenario' : 'collection'
  // itemId → 当前列下标；接口已删除的勾选自然丢弃
  const ids = new Set(Array.isArray(state.selectedItemIds) ? state.selectedItemIds : [])
  selected.value = new Set(
    apis.items.map((x, i) => (x.id && ids.has(x.id) ? i : -1)).filter((i) => i >= 0),
  )
  if (Array.isArray(state.reports)) {
    reports.value = state.reports
      .filter((rp) => rp && typeof rp === 'object' && Array.isArray(rp.rows))
      .map((rp) => ({
        ...rp,
        rows: rp.rows.map((r) => ({ ...r, logs: [] })),
      }))
    activeReportId.value = state.activeReportId ?? reports.value[reports.value.length - 1]?.id ?? ''
    if (
      typeof state.reportFilter === 'string' &&
      REPORT_FILTERS.some((f) => f.value === state.reportFilter)
    ) {
      reportFilter.value = state.reportFilter as ReportFilter
    }
    logPartsCache.clear()
  }
  if (Number.isInteger(state.tab) && state.tab >= 0 && state.tab < TABS.length) {
    project.view = state.tab
  }
  return true
}

/** 刷新前也保存一次（sessionStorage 同标签页刷新可恢复；关闭标签页仍会丢失，需导出留存） */
function onBeforeUnload(): void {
  saveViewState()
}

/** P1·04：跨刷新恢复提示（报告要求"跨刷新保存报告摘要应由用户选择"） */
const restoredNotice = ref(false)
/** 用户清除后本次停留期间不再写回；用户主动发起新运行时恢复写入 */
const stateDisabled = ref(false)

/** 用户选择不再保留：清除 sessionStorage 中的视图状态（当前内存中的报告保留可看） */
function clearSavedState(): void {
  try {
    sessionStorage.removeItem(VIEW_STATE_KEY)
  } catch {
    /* 忽略 */
  }
  restoredNotice.value = false
  stateDisabled.value = true
  ui.toast('已清除保存的运行记录（当前页面中的报告仍在，刷新后不再恢复）')
}

onMounted(() => {
  // 跳转 / 刷新前保存过状态则原路恢复（tab / 勾选 / 最近报告）；否则默认勾选只读请求（F05）
  if (!restoreViewState()) {
    project.view = 0
    selected.value = new Set(
      runnable.value
        .filter(({ x }) => !['POST', 'PUT', 'PATCH', 'DELETE'].includes(x.m))
        .map((r) => r.i),
    )
  } else {
    // 恢复了已保存的报告：显式告知来源，由用户决定是否清除（P1·04）
    restoredNotice.value = true
  }
  if (canvasPage) {
    runKind.value = 'scenario'
    project.view = 0
  }
  window.addEventListener('beforeunload', onBeforeUnload)
  const d = desktop
  if (d) {
    void d.mock.status().then((s) => {
      mockStatus.value = s
      // 仅当运行中且已注册路由数与当前路由表一致时才确认路由表（用于决定是否展示监听地址）
      startedRouteIds.value =
        s.running && s.routes === mockTable.value.routes.length
          ? new Set(mockTable.value.routes.map((r) => r.id))
          : new Set()
    })
    offHit = d.mock.onRequest((hit) => {
      hits.value.unshift(hit)
      if (hits.value.length > 100) hits.value.pop()
    })
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', onBeforeUnload)
  saveViewState()
  controller?.abort()
  offHit?.()
})

// 场景运行：同步场景保存的有限并发度与写操作显式开关
watch(
  () => [runKind.value, scenarios.active?.id ?? ''] as const,
  ([kind, sid], old) => {
    if (kind !== 'scenario' || !sid) return
    if (old && old[0] === kind && old[1] === sid) return
    const sc = scenarios.active
    if (!sc) return
    concurrency.value = Math.min(8, Math.max(1, Math.round(Number(sc.concurrency) || 1)))
    allowWriteOps.value = sc.allowWrite === true
  },
  { immediate: true },
)

function toggleSel(i: number): void {
  const next = new Set(selected.value)
  if (next.has(i)) next.delete(i)
  else next.add(i)
  selected.value = next
}
function selectAll(): void {
  selected.value = new Set(runnable.value.map((r) => r.i))
}
function selectNone(): void {
  selected.value = new Set()
}

/** 运行前确认（F05）：列出执行位置 / 环境 / 写操作，确认后才真正发请求 */
const pendingList = computed(() => runnable.value.filter((r) => selected.value.has(r.i)))

const planSteps = computed<PlanStep[]>(() => {
  if (runKind.value === 'scenario') {
    return activeSteps.value.map((s, k) => ({
      key: s.key,
      bindings:normalizeBindings(scenarios.active?.steps.find(st=>st.id===s.key)?.bindings),
      stepNo: s.stepNo,
      stepIndex: k,
      idx: s.idx,
      apiId: s.apiId,
      name: s.name,
      method: s.method,
      wireMethod: wireMethod(s.method, apis.cfgAt(s.idx).transport),
      label: s.label,
    }))
  }
  return pendingList.value.map(({ x, i }, k) => ({
    key: 'col-' + x.id,
    stepNo: k + 1,
    stepIndex: k,
    idx: i,
    apiId: x.id ?? '',
    name: x.name,
    method: x.m,
    wireMethod: wireMethod(x.m, apis.cfgAt(i).transport),
    label: '',
  }))
})

const stepCount = computed(() => planSteps.value.length)
const dataCount = computed(() => dataError.value ? 0 : dataFileName.value || dataRows.value.length ? selectedDataRows.value.size : 1)
const iterCount = computed(() => Math.max(1, Math.floor(Number(iterations.value)) || 1))
const totalRequests = computed(() => stepCount.value * dataCount.value * iterCount.value)

const currentEnvName = computed(() => project.envs[project.envIndex ?? 0]?.name ?? '未选择')
const displayContext = computed(() => (running.value ? runningContext.value :
  project.view === 2 ? lastReport.value : undefined) ??
  { modeLabel: execLabel.value, envName: currentEnvName.value })
/** 未配置时传空串：由确认框统一显示占位并按「变量未解析」提示 */
const currentBaseUrl = computed(() => project.envVar('baseUrl') || '')

/** D03：测试入口统一校验「执行模式 × 协议」支持表（与下拉 / 单请求 / 批量共用） */
function protocolIssues(plan:PlanStep[], mode = apis.execMode) {
  const out: Array<{ stepNo: number; name: string; method: string; reason: string }> = []
  for (const s of plan) {
    if (s.idx < 0) continue
    const support = execModeSupport(kindOfMethod(s.method), mode)
    if (!support.supported) {
      out.push({
        stepNo: s.stepNo,
        name: s.name,
        method: s.method,
        reason: support.reason ?? '当前执行模式不支持该协议',
      })
    }
  }
  return out
}
const planProtocolIssues = computed(()=>protocolIssues(planSteps.value))

const execModeOptions = computed(() =>
  EXEC_MODES.map((m) => {
    const issue = planSteps.value.find(
      (s) => s.idx >= 0 && !execModeSupport(kindOfMethod(s.method), m).supported,
    )
    const reason = issue
      ? (execModeSupport(kindOfMethod(issue.method), m).reason ?? '不支持')
      : ''
    return {
      mode: m,
      label: MODE_LABEL[m] ?? m,
      supported: !issue,
      reason: issue ? `步骤「${issue.name}」（${issue.method}）：${reason}` : '',
    }
  }),
)

const planWriteSteps = computed(() =>
  planSteps.value.filter(writes),
)

/** 运行前统一校验：协议支持表 + 写操作显式选择；返回阻止原因（null = 可运行） */
function validateFlow(plan:PlanStep[]) {
  const ids=new Set(plan.map(s=>s.key))
  const steps=scenarios.active?.steps??[]
  return issue(steps.map(s=>ids.has(s.id)?s:{...s,enabled:false}),s=>apis.items.find(a=>a.id===s.apiId)?.url)
}
function runBlockReason(plan:PlanStep[]): string | null {
  const unsupported=protocolIssues(plan)
  const writeSteps = plan.filter(writes)
  if(canvasPage && plan.some(s=>breaks.value.includes(s.key)) && Number(concurrency.value)>1)
    return '使用断点时请将并发度设为 1'
  if(runKind.value==='scenario'){
    const problem=validateFlow(plan)
    if(problem)return problem
  }
  if (unsupported.length) {
    const first = unsupported[0]!
    const more = unsupported.length > 1 ? ` 等 ${unsupported.length} 个步骤` : ''
    return `步骤「${first.name}」（${first.method}）${more}：${first.reason}`
  }
  if (writeSteps.length && !allowWriteOps.value) {
    return '计划包含 ' + writeSteps.length + ' 个写操作（' + writeSteps.map(s => s.wireMethod + ' ' + s.name).join('、') +
      '）：请先勾选「允许执行写操作」后再运行'
  }
  return null
}

function confirmNotes(plan:PlanStep[],partial:boolean) {
  const notes: string[] = []
  if (apis.execMode !== 'sim') notes.push('批量 HTTP 和 SSE 每步只发送一次，不自动跟随跳转或重试认证。')
  if(partial)notes.push('局部调试将按原顺序运行下列步骤，包括必需的上游映射和条件来源。')
  if(plan.some(s=>breaks.value.includes(s.key)))notes.push('已设置断点，到达对应步骤前将暂停。')
  if(plan.some(s=>s.bindings?.length))notes.push('本场景使用上游响应传参或条件判断，实际发送数量及参数按运行结果确定。')
  const missing = plan.filter((s) => s.idx < 0).length
  if (missing) notes.push(`${missing} 个步骤关联的接口已删除，将跳过并标记`)
  if (dataRows.value.length)
    notes.push(`数据文件「${dataFileName.value || '本地数据'}」共 ${dataRows.value.length} 行，迭代 ${iterCount.value} 次`)
  else if (iterCount.value > 1) notes.push(`无数据文件，重复迭代 ${iterCount.value} 次（每次独立运行变量）`)
  if (apis.execMode === 'sim')
    notes.push('当前为模拟执行：零真实网络流量，结果标注为模拟通过，不记为真实通过')
  return notes
}

function debugRun(id:string,mode:DebugRange){
  requestRun(debugScope(scenarios.active?.steps??[],id,mode))
}
function preparePlan(ids?: Set<string>, retry?: Retry) {
  const parent = retry?.parent
  const isScenario = runKind.value === 'scenario'
  const sc = isScenario ? scenarios.active : null
  const range = parent?.debugStepIds ? new Set(parent.debugStepIds) : ids
  const fullPlan = planSteps.value.filter(s => !range || range.has(s.key))
  const iters = iterCount.value
  const planDigest = planDigestOf(fullPlan, iters)
  if (parent) {
    if (parent.scenarioId !== sc?.id || !parent.stepIds ||
        parent.iterations !== iters || parent.stepIds.length !== fullPlan.length ||
        fullPlan.some(s => !parent.stepIds?.includes(s.key) || s.idx < 0 ||
          !Object.hasOwn(parent.apiVersions, s.apiId)) ||
        (parent.debugStepIds && parent.planDigest !== planDigest)) {
      ui.toast('原步骤或迭代已变化，请重新选择运行范围')
      return
    }
    if (retry?.failed && fullPlan.some(s => s.bindings?.length)) {
      ui.toast('有上下游依赖，请运行完整场景以重新获取参数')
      return
    }
  }
  if (fullPlan.some(s => !s.apiId || !s.key) || new Set(fullPlan.map(s => s.key)).size !== fullPlan.length) {
    ui.toast('缺少唯一的步骤或接口标识，请重新选择')
    return
  }
  if (!fullPlan.length) {
    ui.toast(isScenario ? '当前场景没有启用的步骤' : '请先勾选要运行的接口')
    return
  }
  if (dataError.value || !dataCount.value) {
    ui.toast(dataError.value || '请至少选择一行数据或清除数据文件')
    return
  }
  const envIdx = project.envIndex ?? 0
  const envId = project.envs[envIdx]?.id ?? ''
  const dataList = dataRows.value.map(r => ({ id:r.id, values:{ ...r.values } }))
  const selection = planUnits(fullPlan, dataList, selectedDataRows.value, iters, (step, vars) => ({
    url: apis.buildUrlAt(step.idx, vars, envIdx),
    fixed: /^[a-z]+:\/\//i.test(apis.items[step.idx]?.url ?? ''),
  }), retry)
  if (!selection) {
    ui.toast('原数据行或步骤已不存在，请重新选择')
    return
  }
  const activeSet = new Set(selection.units.flatMap(u => u.steps))
  const planned = fullPlan.filter(s => activeSet.has(s))
  const block = runBlockReason(planned)
  if (block) {
    if (canvasPage && !validateFlow(planned)) openRunner(0)
    ui.toast(block)
    return
  }
  const apiVersions = Object.fromEntries(fullPlan.map(s => [s.apiId, apiVersionOf(apis.items[s.idx])]))
  const projectName = scope ? source.contextLabel.value :
    [source.workspaceName.value || '本地集合', apis.collection.name].filter(Boolean).join(' / ')
  const revision = scope ? source.onlineRev.value : undefined
  const contextKey = currentSource()
  const envName = currentEnvName.value
  const mode = apis.execMode
  const notes = confirmNotes(planned, !!range)
  const rowIds = new Set(selection.rowIds)
  if (planned.some(s => s.bindings?.length || apis.items[s.idx]?.pre))
    notes.push('上游变量和脚本参数待解析。若实际主机或方法变化，将阻止发送并要求重新核对。')
  if (selection.rowIds.length) {
    const rows = dataList.flatMap((row, i) => rowIds.has(row.id) ? [i+1] : [])
    notes.push('本次数据行：' + rows.join('、'))
  }
  const summary = [projectName, '变量环境 ' + envName, ...selection.groups.map(g =>
    '实际目标 ' + g.origin + ' · ' + g.methods.join(' / ') + ' × ' + g.total)].join('；')
  return {
    ...selection, planned, fullPlan, parent, range, envIdx, envId, envName, iters,
    dataDigest: dataDigestOf(dataHeaders.value, dataList.filter(r => rowIds.has(r.id))),
    apiVersions, contextKey, revision, projectName, mode, summary, notes, planDigest,
    baseUrl: targetOrigin(currentBaseUrl.value) || '未配置基址',
    scenarioName: sc?.name, scenarioId: sc?.id, intervalMs: Math.max(0, sc?.intervalMs ?? 0),
    stopOnError: !!sc && sc.stopOnError !== false,
    assertStopNow: assertStop.value, allowWrite: allowWriteOps.value,
    workers: Math.min(8, Math.max(1, Math.floor(Number(concurrency.value)) || 1)),
    breakAt: new Set(breaks.value), dataList, headersSnapshot: [...dataHeaders.value],
    frozenVersion: configVersion, dataVersion: currentDataDigest.value, selection: selectedRowKey(),
  }
}

type RunPlan = NonNullable<ReturnType<typeof preparePlan>>

function selectedRowKey() {
  return JSON.stringify(dataRows.value.filter((_, i) => selectedDataRows.value.has(i)).map(r => r.id))
}

function currentSource() {
  return scope
    ? JSON.stringify([scenarioScope(), source.onlineContextKey.value, source.onlineRev.value, source.onlineRootHash.value])
    : JSON.stringify([scenarioScope(), source.mode.value, source.workspaceRoot.value, source.workspaceActiveCollectionId.value])
}

function requestRun(ids?: Set<string>, retry?: Retry): void {
  if (running.value || !project.guard('runtest')) return
  if (scope !== scenarioScope() || (scope && !source.onlineSnapshot.value)) {
    ui.toast('项目已切换或尚未加载，请重新打开运行设置')
    return
  }
  const plan = preparePlan(ids, retry)
  if (!plan) return
  if (canvasPage) runnerOpen.value = false
  ui.openModal({
    title: plan.scenarioId ? '确认运行场景' : '确认运行集合',
    component: RunConfirmDialog,
    props: {
      groups: plan.groups,
      projectName: plan.projectName,
      notes: plan.notes,
      envName: plan.envName,
      baseUrl: plan.baseUrl,
      mode: plan.mode,
      modeLabel: MODE_LABEL[plan.mode],
      totalRequests: plan.total,
      scenarioName: plan.scenarioName,
      dataRows: plan.rowIds.length,
      iterations: plan.iters,
      concurrency: plan.workers,
      assertPolicy: plan.assertStopNow ? '断言失败后立即停止' : '断言失败后继续执行',
      onConfirm: (mode: ExecMode) => {
        if (running.value || !project.guard('runtest')) return
        if (plan.contextKey !== currentSource() || plan.frozenVersion !== configVersion ||
            plan.allowWrite !== allowWriteOps.value || plan.iters !== iterCount.value ||
            plan.dataVersion !== currentDataDigest.value || plan.selection !== selectedRowKey() ||
            plan.planDigest !== planDigestOf(planSteps.value.filter(s => !plan.range || plan.range.has(s.key)), plan.iters) ||
            plan.envIdx !== (project.envIndex ?? 0) || plan.scenarioId !== (runKind.value === 'scenario' ? scenarios.active?.id : undefined) ||
            plan.fullPlan.some(s => apiVersionOf(apis.items[s.idx]) !== plan.apiVersions[s.apiId]) ||
            (mode !== plan.mode && mode !== 'sim') || protocolIssues(plan.planned, mode).length) {
          ui.toast('运行计划已变更或不支持该模式，请重新确认')
          return
        }
        void runPlan({ ...plan, mode })
      },
    },
  })
}

function waitAbortable(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (signal.aborted || ms <= 0) {
      resolve()
      return
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    const onAbort = (): void => {
      clearTimeout(timer)
      resolve()
    }
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

/** 报告级执行器（按计划内协议归纳；单协议时取该协议实际执行器） */
function reportExecutorOf(mode: ExecMode, steps: PlanStep[]): ExecutorKind {
  const set = new Set<ExecutorKind>()
  for (const s of steps) {
    if (s.idx < 0) continue
    set.add(resolveExecutor(mode, kindOfMethod(s.method)))
  }
  if (set.size === 1) return [...set][0] ?? 'browser'
  if (mode === 'sim') return 'sim'
  if (mode === 'proxy') return 'proxy'
  if (mode === 'agent') return 'agent'
  return 'browser'
}

function sortReportRows(list: RunRow[]): RunRow[] {
  return [...list].sort(
    (a, b) =>
      a.iteration - b.iteration ||
      (a.dataRow ?? -1) - (b.dataRow ?? -1) ||
      a.stepIndex - b.stepIndex ||
      a.attempt - b.attempt,
  )
}

/** 只消费已确认范围。每次重跑生成关联报告，原报告不可变。 */
async function runPlan(plan: RunPlan): Promise<void> {
  const { fullPlan, parent, range, mode: snapMode, envIdx, envName, envId, iters, workers,
    dataList, headersSnapshot, scenarioId, scenarioName, intervalMs, stopOnError,
    assertStopNow, breakAt, apiVersions, planDigest, frozenVersion, units: activeUnits } = plan
  stateDisabled.value = false
  running.value = true
  runningTotal.value = plan.total
  stopRequested.value = false
  liveRows.value = []
  feedback.value = {}
  traces.value = []
  runSummary.value = ''
  let singleStep = false
  const details = new WeakMap<RunUnit,ReturnType<typeof traceFields>>()
  const modeLabel = MODE_LABEL[snapMode]
  runningContext.value = { modeLabel, envName }
  if (scenarioId) {
    scenarios.updateScenario(scenarioId, { concurrency: workers, allowWrite: plan.allowWrite })
  }
  const startedAt = new Date().toISOString()
  controller = new AbortController()
  const signal = controller.signal
  const dataDigestNow = plan.dataDigest
  const conditions: RunConditions = {
    configVersion: frozenVersion,
    apiVersions,
    interfaceVersion: interfaceVersionOf(apiVersions),
    planDigest,
    dataDigest: dataDigestNow,
    dataRowCount: plan.rowIds.length,
    envId, envName, mode: snapMode, modeLabel,
    executor: reportExecutorOf(snapMode, plan.planned),
    iterations: iters, scenarioId, scenarioName,
  }
  const conditionKey = conditionKeyOf(conditions)
  const runId = createRunId()
  const prevByIdentity = new Map(parent?.rows.map(r => [runRowIdentity(r), r]))
  const plannedIdentities: Array<{ identity: string; unit: RunUnit; step: PlanStep }> = []
  for (const unit of activeUnits) {
    for (const step of unit.steps) {
      plannedIdentities.push({
        identity: identityOf(unit.iteration, unit.dataRowId, step),
        unit,
        step,
      })
    }
  }
  const scopePlanned = plannedIdentities.length

  const makeBaseRow = (
    unit: RunUnit,
    step: PlanStep,
    attempt: number,
    over: Partial<RunRow>,
  ): RunRow => {
    const kind = kindOfMethod(step.method)
    const now = new Date().toISOString()
    return {
      key: `${runId}-${unit.iteration}-${unit.dataRowId ?? 'nodata'}-${step.stepIndex}-${attempt}`,
      runId,
      idx: step.idx,
      apiId: step.apiId,
      apiVersion: apiVersions[step.apiId] ?? 'missing',
      name: step.name,
      method: step.wireMethod,
      stepLabel: step.label,
      stepId: step.key,
      url: unit.origins.get(step.key),
      stepIndex: step.stepIndex,
      iteration: unit.iteration,
      dataRow: dataList.length ? unit.drIndex : undefined,
      dataRowId: unit.dataRowId,
      dataDigest: unit.dataDigest,
      attempt,
      outcome: 'error',
      simulated: snapMode === 'sim',
      pass: false,
      notSent: false,
      preFailed: false,
      skipped: false,
      status: 0,
      statusText: '',
      elapsed: 0,
      assertions: [],
      logs: [],
      startedAt: now,
      executedAt: now,
      envId,
      envName,
      mode: snapMode,
      modeLabel,
      executor: resolveExecutor(snapMode, kind),
      ...over,
    }
  }

  const results = new WeakMap<RunUnit,Map<string,unknown>>()
  const sources = new Set(fullPlan.flatMap(s=>s.bindings?.map(b=>b.source)??[]))
  const runStep = async (unit: RunUnit, step: PlanStep): Promise<RunRow> => {
    const identityKey = identityOf(unit.iteration, unit.dataRowId, step)
    const prev = prevByIdentity.get(identityKey)
    const attempt = prev
      ? nextAttemptFor([prev], {
          apiId: step.apiId,
          iteration: unit.iteration,
          dataRowId: unit.dataRowId,
          stepIndex: step.stepIndex,
          stepId: step.key,
        })
      : 1
    const rowStartedAt = new Date().toISOString()
    if (step.idx < 0) {
      return makeBaseRow(unit, step, attempt, {
        outcome: 'skipped',
        skipped: true,
        notSent: true,
        statusText: '已跳过（接口已删除）',
        error: '关联接口已删除，已跳过',
        startedAt: rowStartedAt,
        executedAt: new Date().toISOString(),
      })
    }
    const x = apis.items[step.idx]
    const changed = () => currentSource() !== plan.contextKey || (project.envs[envIdx]?.id ?? '') !== envId ||
      apis.items[step.idx]?.id !== step.apiId || apiVersionOf(apis.items[step.idx]) !== apiVersions[step.apiId]
    if (!x || changed()) return makeBaseRow(unit, step, attempt, {
      notSent:true, preFailed:true, error:'项目、环境或接口已变化，请重新确认',
    })
    const outputs=results.get(unit)??new Map<string,unknown>()
    results.set(unit,outputs)
    let flowInputs:Input[]
    const rawInputs: string[] = []
    try{
      const inputs=resolveInputs(step.bindings??[],outputs,rawInputs)
      if(!inputs)return makeBaseRow(unit,step,attempt,{outcome:'skipped',skipped:true,notSent:true,statusText:'条件不满足'})
      flowInputs=inputs
    }catch(e){
      return makeBaseRow(unit,step,attempt,{notSent:true,preFailed:true,statusText:'取值失败',error:(e as Error).message})
    }
    const kind = kindOfMethod(step.method)
    const dataRow = dataList.length ? dataList[unit.drIndex] : undefined
    const scopedSecrets = apis.secretValuesAt(step.idx,unit.sharedRun,envIdx)
    const rowSecrets = dataRow
      ? [...secretValues.value, ...scopedSecrets, ...sensitiveValuesOfRow(headersSnapshot, dataRow.values)]
      : [...secretValues.value,...scopedSecrets]
    // sim 模式：snapMode === 'sim' 由 runOnce → execute 在协议分支前短路到模拟器，零网络 / IPC
    rowSecrets.push(...rawInputs,...flowInputs.map(input=>String(input.value)))
    const outcomeRes = await apis.runOnce(step.idx, {
      checkPlan: req => {
        if (changed() || signal.aborted) return '计划已变化或取消，请重新确认'
        if (snapMode === 'sim') return
        const origin = unit.origins.get(step.key)
        if (req.method !== step.wireMethod || !origin || origin !== targetOrigin(req.url, step.method))
          return '方法或目标主机变化，已阻止发送，请核对目标并重新确认'
      },
      flowInputs,
      mode: snapMode,
      kind,
      envIdx,
      sharedRun: unit.sharedRun,
      signal,
      onFrame: () => undefined,
    })
    const mask = requestPrivacy(outcomeRes.request, rowSecrets, undefined, outcomeRes.result).text
    const sent = outcomeRes.request?.url
    const r = outcomeRes.result
    if(canvasPage)details.set(unit,traceFields(outcomeRes.request?.body,r.body,flowInputs,unit.sharedRun))
    const assertions = outcomeRes.assertions ?? []
    const notSent = !!outcomeRes.notSent
    const preFailed = !!outcomeRes.preFailed
    const cancelled =
      stopRequested.value && !r.ok && (r.error?.phase === 'abort' || signal.aborted)
    const outcomeKind = classifyOutcome({
      mode: snapMode,
      ok: !!r.ok,
      status: r.status,
      method: step.method,
      notSent,
      preFailed,
      skipped: false,
      scriptError: outcomeRes.scriptError,
      assertions,
      error: r.error,
      cancelled,
    })
    const pass = outcomeKind === 'passed'
    if(sources.has(step.key)&&(pass||outcomeKind==='simulated')&&r.body&&!r.bodyTruncated){
      try{outputs.set(step.key,JSON.parse(r.body))}catch{/* Missing output blocks dependent requests. */}
    }
    const statusText = cancelled
      ? '已取消'
      : notSent
        ? preFailed
          ? '前置失败，未发送'
          : '校验失败，未发送'
        : (r.statusText ?? '')
    // 冻结执行上下文（W07 共用构造器；批量行固化迭代 / 数据行 ID / 摘要）
    const execCtx = createExecContext({
      apiId: step.apiId,
      apiName: step.name,
      apiMethod: step.wireMethod,
      apiIndex: step.idx,
      envId,
      envName,
      envIdx,
      mode: snapMode,
      executor: resolveExecutor(snapMode, kind),
      kind,
      maskedUrl: flowInputs.some(b=>b.target==='query'||b.target==='path')?'[已隐藏流程参数]':mask(outcomeRes.maskedUrl ?? apis.maskRequestUrl(sent || x?.url || '',step.idx,unit.sharedRun,envIdx)),
      apiVersion: apiVersions[step.apiId],
      iteration: unit.iteration,
      dataRowId: unit.dataRowId,
      dataDigest: unit.dataDigest ?? dataDigestNow,
      startedAt: rowStartedAt,
    })
    return makeBaseRow(unit, step, attempt, {
      url: execCtx.maskedUrl,
      outcome: outcomeKind,
      pass,
      notSent,
      preFailed,
      skipped: false,
      status: r.status ?? 0,
      statusText:mask(statusText),
      elapsed: Math.round(r.timing?.total ?? 0),
      assertions:assertions.map(a=>({...a,name:mask(a.name),detail:a.detail && mask(a.detail)})),
      scriptError: outcomeRes.scriptError && mask(outcomeRes.scriptError),
      logs: (outcomeRes.logs ?? []).map(mask),
      error: cancelled
        ? '用户取消运行'
        : r.error
          ? mask(`${r.error.phase}: ${r.error.message}`)
          : undefined,
      startedAt: rowStartedAt,
      executedAt: new Date().toISOString(),
      requestId: execCtx.requestId,
      executor: execCtx.executor,
      simulated: snapMode === 'sim',
    })
  }

  const executed = new Map<string, RunRow>()
  let haltReason = ''
  let nextUnit = 0
  const queue = activeUnits.slice()

  const waitInterval = async (hasMore: boolean): Promise<void> => {
    if (intervalMs > 0 && hasMore && !stopRequested.value && !haltReason) {
      await waitAbortable(intervalMs, signal)
    }
  }

  const worker = async (): Promise<void> => {
    while (true) {
      if (stopRequested.value || haltReason) return
      const unit = queue[nextUnit]
      nextUnit += 1
      if (!unit) return
      for (let si = 0; si < unit.steps.length; si += 1) {
        if (stopRequested.value || haltReason) return
        const step = unit.steps[si]!
        const identityKey = identityOf(unit.iteration, unit.dataRowId, step)
        if(canvasPage && (singleStep||breakAt.has(step.key))){
          feedback.value[step.key]={outcome:'running',label:'已暂停'}
          singleStep=await waitForResume(step.key,signal)
          if(signal.aborted||stopRequested.value)return
        }
        if (canvasPage) feedback.value[step.key] = { outcome:'running', label:'运行中' }
        details.delete(unit)
        const row = await runStep(unit, step)
        if(canvasPage){
          traces.value.push({
            id:step.key,row,label:OUTCOME_LABEL[row.outcome],
            ...(details.get(unit)??{request:[],response:[],variables:[]}),
          })
          if(traces.value.length>500)traces.value.shift()
        }
        if (canvasPage) feedback.value[step.key] = {
          outcome: row.outcome,
          assertions:row.assertions.length,
          label: row.outcome === 'passed' && row.status
            ? '✓ ' + row.status + ' · ' + row.elapsed + 'ms'
            : (row.status ? row.status + ' · ' : '') + OUTCOME_LABEL[row.outcome] + ' ' + row.elapsed + 'ms',
        }
        executed.set(identityKey, row)
        liveRows.value.push(row)
        const assertFailed = row.assertions.some((a) => !a.pass)
        const notPass = row.outcome !== 'passed' && row.outcome !== 'simulated'
        if (stopOnError && notPass && row.statusText!=='条件不满足' && !haltReason) {
          haltReason = row.skipped
            ? '步骤接口缺失'
            : row.notSent
              ? '前置失败未发送'
              : row.outcome === 'cancelled'
                ? '手动停止'
                : '遇错停止'
        }
        if (!haltReason && assertStopNow && assertFailed) haltReason = '断言失败停止'
        if (stopRequested.value || haltReason) return
        if (si < unit.steps.length - 1) await waitInterval(true)
      }
      results.delete(unit)
      if (workers === 1) await waitInterval(nextUnit < queue.length)
    }
  }
  await Promise.all(
    Array.from({ length: Math.min(workers, queue.length) }, () => worker()),
  )

  running.value = false
  controller = null
  project.runCount++

  const userStopped = stopRequested.value
  const newRowsByIdentity = new Map<string, RunRow>(executed)
  for (const p of plannedIdentities) {
    if (newRowsByIdentity.has(p.identity)) continue
    const prev = prevByIdentity.get(p.identity)
    const attempt = prev?.attempt ?? 1
    const outcome: RunOutcome = userStopped ? 'cancelled' : 'notRun'
    newRowsByIdentity.set(
      p.identity,
      makeBaseRow(p.unit, p.step, attempt, {
        outcome,
        pass: false,
        notSent: true,
        statusText: userStopped ? '已取消（未执行）' : '未执行（提前结束）',
        error: userStopped ? '用户取消运行，该请求未执行' : `运行提前结束（${haltReason || '停止'}），该请求未执行`,
      }),
    )
  }
  const runRows = plannedIdentities.map((p) => newRowsByIdentity.get(p.identity)!)
  const runCounts = summarizeRows(runRows)
  if(canvasPage){
    runSummary.value = [runCounts.passed+' 通过',runCounts.failed+' 失败',runCounts.errors+' 错误',runCounts.skipped+' 跳过',
      runCounts.simulated && runCounts.simulated+' 模拟',runCounts.cancelled && runCounts.cancelled+' 取消',
      runCounts.notRun && runCounts.notRun+' 未执行'].filter(Boolean).join(' / ')
    for(const p of plannedIdentities){
      const row=newRowsByIdentity.get(p.identity)!
      if(!executed.has(p.identity) && (!feedback.value[p.step.key]||feedback.value[p.step.key]?.label==='已暂停'))
        feedback.value[p.step.key]={outcome:row.outcome,label:OUTCOME_LABEL[row.outcome]}
    }
  }

  const finalRows = sortReportRows(runRows)
  const counts = summarizeRows(finalRows)
  const finishedAt = new Date().toISOString()
  const haltedLabel = userStopped ? undefined : haltReason && haltReason !== '手动停止' ? haltReason : undefined
  const newReport: RunReport = {
    projectName: plan.projectName,
    revision: plan.revision,
    selectedRowIds: plan.rowIds,
    stepIds: fullPlan.map(step => step.key),
    id: createReportId(),
    configVersion: conditions.configVersion,
    debugStepIds: range ? fullPlan.map(step => step.key) : undefined,
    runId,
    originRunId: runId,
    sourceRunIds: [runId],
    parentRunId: parent?.runId,
    linkedRunId: parent?.runId,
    linkedReportId: parent?.id,
    startedAt,
    finishedAt,
    mode: snapMode,
    modeLabel,
    executor: conditions.executor,
    envId,
    envName,
    scenarioId,
    scenarioName,
    iterations: iters,
    dataDigest: dataDigestNow,
    dataRowCount: plan.rowIds.length,
    apiVersions,
    interfaceVersion: conditions.interfaceVersion,
    planDigest,
    conditionKey,
    ...counts,
    stopped: userStopped,
    haltedBy: haltedLabel,
    selected: scopePlanned,
    assertStop: assertStopNow,
    targetSummary: modeLabel + ' · ' + plan.summary,
    rows: finalRows,
  }
  reports.value = [...reports.value, newReport]
  activeReportId.value = newReport.id
  project.view = 2
  if (canvasPage) runnerOpen.value = false

  const failTotal = runCounts.failed + runCounts.errors
  const plain = (v: { executed: number }): string => `执行 ${v.executed} / 共 ${scopePlanned}`
  if (userStopped) {
    ui.toast(
      `已停止（cancelled ${runCounts.cancelled} · 未执行 ${runCounts.notRun}）：${plain(runCounts)} / 失败 ${failTotal}`,
    )
  } else if (haltReason) {
    ui.toast(
      `提前结束（${haltReason}）：${plain(runCounts)} / 未执行 ${runCounts.notRun} / 失败 ${failTotal}`,
    )
  } else if (failTotal) {
    ui.toast(`运行完成：${runCounts.passed} 通过 / ${runCounts.failed} 失败 / ${runCounts.errors} 错误`)
  } else if (runCounts.simulated) {
    ui.toast(`模拟执行完成：${runCounts.simulated} 项断言通过（模拟结果，不计为真实通过）`)
  } else {
    ui.toast(`运行完成：${runCounts.passed} 个请求全部通过`)
  }
}

function stopRun(): void {
  stopRequested.value = true
  controller?.abort()
}

function rerunDataRows(set: Set<number>): void {
  if (running.value) return
  if (!dataRows.value.length) {
    ui.toast('没有数据文件，无法按行重跑')
    return
  }
  const valid = [...set].filter((i) => i >= 0 && i < dataRows.value.length)
  if (!valid.length) {
    ui.toast('请先选择要重跑的数据行')
    return
  }
  if (!project.guard('runtest')) return
  const rowIds = new Set(valid.map(i => dataRows.value[i]!.id))
  requestRun(undefined, { parent: lastReport.value ?? undefined, rowIds })
}

function rerunSelected(): void {
  rerunDataRows(selectedDataRows.value)
}

function rerunRow(r: RunRow): void {
  if (!r.dataRowId || !dataRows.value.some(d => d.id === r.dataRowId)) {
    ui.toast('原数据行已不存在，请重新选择')
    return
  }
  requestRun(undefined, { parent: lastReport.value!, rowIds: new Set([r.dataRowId]) })
}

function activeFailedRows(): RunRow[] {
  return rows.value.filter(r => r.outcome === 'failed' || r.outcome === 'error')
}

function rerunFailed(): void {
  const failed = activeFailedRows()
  if (failed.length) requestRun(undefined, { parent: lastReport.value!, failed })
}

function rerunFailedDataRows(): void {
  const failed = activeFailedRows()
  if (failed.some(r => !r.dataRowId)) {
    ui.toast('无法定位原数据行，请重新选择')
    return
  }
  requestRun(undefined, { parent: lastReport.value!, rowIds: new Set(failed.map(r => r.dataRowId!)) })
}

/**
 * 导出 JSON 报告（W06）：固化运行条件、来源 runId、父/关联运行与每行来源字段；
 * 模拟结果保留 simulated 状态与执行方式，不记为真实通过；数据行原文 / 敏感值不写入。
 */
function exportJsonReport(): void {
  const rep = lastReport.value
  if (!rep) return
  const payload = {
    kind: 'specferry.run-report',
    schemaVersion: 2,
    collection: rep.projectName,
    revision: rep.revision,
    stepIds: rep.stepIds,
    selectedRowIds: rep.selectedRowIds,
    targetSummary: rep.targetSummary,
    reportId: rep.id,
    runId: rep.runId,
    originRunId: rep.originRunId,
    sourceRunIds: rep.sourceRunIds,
    parentRunId: rep.parentRunId,
    linkedRunId: rep.linkedRunId,
    linkedReportId: rep.linkedReportId,
    conditions: {
      configVersion:rep.configVersion,
      apiVersions: rep.apiVersions,
      interfaceVersion: rep.interfaceVersion,
      planDigest: rep.planDigest,
      dataDigest: rep.dataDigest,
      dataRowCount: rep.dataRowCount,
      envId: rep.envId,
      envName: rep.envName,
      mode: rep.mode,
      modeLabel: rep.modeLabel,
      executor: rep.executor,
      iterations: rep.iterations,
      scenarioId: rep.scenarioId,
      scenarioName: rep.scenarioName,
    },
    conditionKey: rep.conditionKey,
    startedAt: rep.startedAt,
    finishedAt: rep.finishedAt,
    mode: rep.mode,
    modeLabel: rep.modeLabel,
    executor: rep.executor,
    envId: rep.envId,
    envName: rep.envName,
    scenarioName: rep.scenarioName,
    iterations: rep.iterations,
    dataRowCount: rep.dataRowCount,
    dataDigest: rep.dataDigest,
    apiVersions: rep.apiVersions,
    interfaceVersion: rep.interfaceVersion,
    planDigest: rep.planDigest,
    total: rep.total,
    executed: rep.executed,
    passed: rep.passed,
    failed: rep.failed,
    errors: rep.errors,
    skipped: rep.skipped,
    cancelled: rep.cancelled,
    notRun: rep.notRun,
    simulated: rep.simulated,
    stopped: rep.stopped,
    haltedBy: rep.haltedBy,
    selected: rep.selected,
    assertStop: rep.assertStop,
    results: rep.rows,
  }
  project.downloadFile(
    `specferry-run-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.json`,
    JSON.stringify(payload, null, 2),
  )
  ui.toast('已导出 JSON 报告')
}

function xmlEscape(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function rowDataTag(r: RunRow): string {
  const parts: string[] = []
  if (r.dataRow !== undefined) parts.push(`数据行 ${r.dataRow + 1}`)
  if (r.dataRowId) parts.push(`行ID ${r.dataRowId}`)
  if ((lastReport.value?.iterations ?? 1) > 1) parts.push(`第 ${r.iteration + 1} 轮`)
  if (lastReport.value?.scenarioName) parts.push(`步骤 ${r.stepIndex + 1}`)
  if (r.stepLabel) parts.push(r.stepLabel)
  if (r.attempt > 1) parts.push(`尝试 ${r.attempt}`)
  return parts.join(' · ')
}

/** 导出 JUnit XML 报告（W06）：条件 / 来源写入 suite 属性与用例名；模拟结果不记为真实通过 */
function exportJUnit(): void {
  const rep = lastReport.value
  if (!rep) return
  const totalMs = rep.rows.reduce((a, r) => a + r.elapsed, 0)
  const clsBase = xmlEscape(
    [
      rep.projectName || 'SpecFerry',
      rep.modeLabel,
      rep.envName || '未选择',
      rep.executor,
    ].join(' · '),
  )
  const cases = rep.rows
    .map((r) => {
      const tag = rowDataTag(r)
      const name = xmlEscape(
        `${r.method} ${r.name}${tag ? ' [' + tag + ']' : ''} · 来源 ${r.runId} · 数据行 ${r.dataRowId ?? '—'} · 尝试 ${r.attempt} · 环境 ${r.envName || '—'} · ${r.modeLabel}/${r.executor}`,
      )
      const time = (r.elapsed / 1000).toFixed(3)
      if (r.outcome === 'passed') {
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}" />`
      }
      if (r.outcome === 'simulated') {
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <skipped message="模拟执行（非真实通过）· 执行方式 ${xmlEscape(r.modeLabel)} / ${xmlEscape(r.executor)}" />\n    </testcase>`
      }
      if (r.outcome === 'skipped' || r.outcome === 'cancelled' || r.outcome === 'notRun') {
        const reason =
          r.outcome === 'skipped'
            ? '跳过'
            : r.outcome === 'cancelled'
              ? '已取消（未执行）'
              : '未执行（提前结束）'
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <skipped message="${xmlEscape(reason + (r.error ? ' · ' + r.error : ''))}" />\n    </testcase>`
      }
      const prefix = r.outcome === 'error' ? '[错误] ' : r.simulated ? '[模拟执行] ' : ''
      const msg = xmlEscape(
        prefix + (r.error || r.scriptError || `status ${r.status} · 断言失败`),
      )
      const details = xmlEscape(
        r.assertions
          .map((a) => `${a.pass ? 'PASS' : 'FAIL'} ${a.name}${a.detail ? ' — ' + a.detail : ''}`)
          .join('\n'),
      )
      const tagName = r.outcome === 'error' ? 'error' : 'failure'
      return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <${tagName} message="${msg}">${details}</${tagName}>\n    </testcase>`
    })
    .join('\n')
  const suiteName = xmlEscape(
    `${rep.modeLabel}${rep.envName ? ' · ' + rep.envName : ''} · ${rep.executor} · ${rep.id}`,
  )
  const skippedTotal = rep.skipped + rep.cancelled + rep.notRun + rep.simulated
  const suiteProps: Array<[string, string]> = [
    ['runId', rep.runId],
    ['originRunId', rep.originRunId],
    ['sourceRunIds', rep.sourceRunIds.join(',')],
    ['parentRunId', rep.parentRunId ?? ''],
    ['linkedRunId', rep.linkedRunId ?? ''],
    ['linkedReportId', rep.linkedReportId ?? ''],
    ['conditionKey', rep.conditionKey],
    ['configVersion', rep.configVersion || 'unknown'],
    ['mode', rep.mode],
    ['modeLabel', rep.modeLabel],
    ['executor', rep.executor],
    ['envId', rep.envId],
    ['envName', rep.envName],
    ['scenarioId', rep.scenarioId ?? ''],
    ['scenarioName', rep.scenarioName ?? ''],
    ['iterations', String(rep.iterations)],
    ['dataRowCount', String(rep.dataRowCount)],
    ['dataDigest', rep.dataDigest],
    ['interfaceVersion', rep.interfaceVersion],
    ['planDigest', rep.planDigest],
    ['apiVersions', JSON.stringify(rep.apiVersions)],
    ['selected', String(rep.selected)],
    ['executed', String(rep.executed)],
    ['passed', String(rep.passed)],
    ['failed', String(rep.failed)],
    ['errors', String(rep.errors)],
    ['skipped', String(rep.skipped)],
    ['cancelled', String(rep.cancelled)],
    ['notRun', String(rep.notRun)],
    ['simulated', String(rep.simulated)],
    ['haltedBy', rep.haltedBy ?? ''],
  ]
  const propsXml = suiteProps
    .map((entry) => {
      const key = entry[0]
      const value = entry[1]
      return `      <property name="${xmlEscape(key)}" value="${xmlEscape(value)}" />`
    })
    .join('\n')
  const xml = `<?xml version="1.0" encoding="UTF-8"?>\n<testsuites tests="${rep.total}" failures="${rep.failed}" errors="${rep.errors}" skipped="${skippedTotal}" time="${(totalMs / 1000).toFixed(3)}">\n  <testsuite name="${suiteName}" tests="${rep.total}" failures="${rep.failed}" errors="${rep.errors}" skipped="${skippedTotal}" time="${(totalMs / 1000).toFixed(3)}">\n    <properties>\n${propsXml}\n    </properties>\n${cases}\n  </testsuite>\n</testsuites>\n`
  project.downloadFile(
    `specferry-junit-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.xml`,
    xml,
  )
  ui.toast('已导出 JUnit 报告')
}

/* ---------------- Mock 服务（D07：HTTP Mock + Webhook 统一路由表） ---------------- */
const mockStatus = ref<DesktopMockStatus & { conflicts?: string[] }>({
  running: false,
  port: desktopSettings.mockPort || 4010,
  url: '',
  routes: 0,
})
const hits = ref<DesktopMockHit[]>([])
const mockBusy = ref(false)
/** 主进程返回的额外冲突（与本地编译冲突合并展示） */
const mockServerConflicts = ref<string[]>([])
/** 已确认注册到监听服务的路由 ID（仅这些路由展示实际监听地址） */
const startedRouteIds = ref<Set<string>>(new Set())
let offHit: (() => void) | undefined

/** 统一路由表：稳定接口 ID、HTTP → Webhook 命中顺序、默认示例优先、冲突检测 */
const mockTable = computed(() => compileMockRoutes(apis.items, desktopSettings.mockPort || 4010))
const mockRoutes = computed<CompiledMockRoute[]>(() => mockTable.value.routes)
const mockOrder = computed(() => mockTable.value.order)
const mockConflicts = computed<MockRouteConflict[]>(() => mockTable.value.conflicts)

function mockRouteById(id: string | undefined): CompiledMockRoute | undefined {
  if (!id) return undefined
  return mockRoutes.value.find((r) => r.id === id)
}

/** 监听地址仅在服务运行且已确认路由表包含该路由后显示 */
function mockListenUrl(r: CompiledMockRoute | undefined): string {
  if (!r || !mockStatus.value.running) return ''
  if (!startedRouteIds.value.has(r.id)) return ''
  return `${mockStatus.value.url}${r.path}`
}

function hitListenUrl(hit: DesktopMockHit): string {
  return mockListenUrl(mockRouteById(hit.routeId))
}

function hitRouteLabel(hit: DesktopMockHit): string {
  const r = mockRouteById(hit.routeId)
  if (!r) return hit.routeId ? `未知路由 ${hit.routeId}` : '未匹配路由'
  return `#${r.order} ${r.method} ${r.name}`
}

function routeSourceLabel(r: CompiledMockRoute): string {
  if (r.source === 'webhook') return 'Webhook 入站'
  if (r.source === 'defaultExample')
    return `首选默认示例${r.exampleName ? ' · ' + r.exampleName : ''}`
  if (r.source === 'example') return `首个可用示例${r.exampleName ? ' · ' + r.exampleName : ''}`
  return '默认 JSON（无可用示例）'
}

async function startMock(): Promise<void> {
  if (!project.guard('mock')) return
  if (!desktop) {
    ui.toast('本地 Mock Server 需要桌面客户端（网页端可用「模拟执行」）')
    return
  }
  if (mockBusy.value) return
  mockBusy.value = true
  try {
    const table = mockTable.value
    // 同名 / 同稳定 ID 路由表同时包含 HTTP Mock 与 Webhook，使用配置端口（不再固定 4010）
    const res = (await desktop.mock.start({
      port: table.port,
      routes: table.routes,
    })) as DesktopMockStatus & { conflicts?: string[] }
    mockStatus.value = res
    mockServerConflicts.value = Array.isArray(res.conflicts) ? res.conflicts : []
    startedRouteIds.value = new Set(table.routes.map((r) => r.id))
    const conflictTotal = table.conflicts.length + mockServerConflicts.value.length
    ui.toast(
      `Mock 服务已启动 · ${res.url}（${table.routes.length} 条路由，命中顺序已生效）${
        conflictTotal ? ` · ${conflictTotal} 条冲突` : ''
      }`,
    )
  } catch (err) {
    // 主进程新配置启动失败会保留旧服务；本地状态不变
    ui.toast('启动 Mock 失败：' + (err instanceof Error ? err.message : String(err)))
  } finally {
    mockBusy.value = false
  }
}

async function stopMock(): Promise<void> {
  if (!desktop) return
  try {
    mockStatus.value = await desktop.mock.stop()
    mockServerConflicts.value = []
    startedRouteIds.value = new Set()
    ui.toast('Mock 服务已停止')
  } catch (err) {
    ui.toast('停止 Mock 失败：' + (err instanceof Error ? err.message : String(err)))
  }
}

/* ---------------- 通用 ---------------- */
function onOpen(i: number): void {
  if (i < 0) return
  saveViewState()
  apis.openItem(i)
  router.push('/api')
}

/** 从运行记录打开接口定义并携带回跳标记（itemId 来自运行结果；缺失时回退集合树下标） */
function openFromReport(r: RunRow): void {
  if (r.apiId) {
    const idx = apis.items.findIndex((x) => x.id === r.apiId)
    if (idx >= 0) {
      saveViewState()
      apis.openItem(idx)
      router.push({ path: '/api', query: { item: r.apiId, returnRun: '1' } })
      return
    }
    ui.toast('该接口已不在当前集合中，无法打开')
    return
  }
  onOpen(r.idx)
}

function rowClass(r: RunRow): string {
  if (r.outcome === 'passed') return 'passRow'
  if (r.outcome === 'failed' || r.outcome === 'error') return 'failRow'
  if (r.outcome === 'simulated') return 'simRow'
  return 'mutedRow'
}
</script>

<template>
  <ScenarioCanvas v-if="canvasPage" :items="apis.items" :online-groups="apis.searchGroups" :feedback="feedback"
    :running="running" :simulated="apis.execMode==='sim'" :can-run="session.permitted('runtest')"
    :completed="liveRows.length" :traces="traces" :summary="runSummary" :paused="paused" v-model:breaks="breaks"
    @debug="debugRun" @resume="resume" @run="requestRun()" @stop="stopRun" @settings="openRunner(0)" @history="openRunner(2)" />
  <WorkbenchDialog v-if="!canvasPage || runnerOpen" :inline="!canvasPage" wide
    :title="project.view===2?'运行记录':'运行设置'" @close="runnerOpen=false">
  <article class="page" :class="{canvasRunner:canvasPage,runnerOpen:project.view===0}">
    <Teleport v-if="hasOverview && runKind==='collection' && project.view===0" to="#runOverview">
      <h2>本次运行 · {{ stepCount }}</h2>
      <p v-if="!stepCount" class="sub">请在接口列表中勾选要运行的请求。</p>
      <ol class="runSequence">
        <li v-for="step in planSteps" :key="step.key">
          <span class="method" :class="step.method">{{ step.method }}</span> {{ step.name }}
        </li>
      </ol>
    </Teleport>
    <div class="spread pageHead" v-if="!canvasPage || project.view===0">
      <div class="pageHeadTitle">
        <h1>{{canvasPage?scenarios.active?.name:'自动化测试'}}</h1>
        <p class="sub measured">
          <template v-if="!canvasPage">集合运行器 · 本地 Mock Server · </template>当前执行位置：{{ displayContext.modeLabel }} · 环境：{{ displayContext.envName }}
        </p>
      </div>
      <div class="row" :class="{runActions:project.view===0 && session.permitted('runtest')}">
        <span v-if="project.view===0" class="runSummary">
          {{ runKind==='scenario' ? '场景 '+stepCount+' 步' : '已选 '+stepCount+'/'+runnable.length }} · {{ displayContext.envName }} · {{ displayContext.modeLabel }}
        </span>
        <button
          v-if="project.view === 0 && session.permitted('runtest') && !running" 
          class="btn primary"
          :disabled="running || !dataCount"
          title="确认运行信息后按顺序执行"
          @click="requestRun()"
        >
          <AppIcon name="play" :size="16" />{{ running ? '运行中…' : runKind === 'scenario' ? '运行场景' : '运行集合' }}
        </button>
        <button v-if="running" class="btn" @click="stopRun">停止</button>
        <button
          v-if="project.view === 1 && session.permitted('mock')"
          class="btn"
          :class="{ primary: !mockStatus.running && !!desktop }"
          :disabled="mockBusy || !desktop"
          :title="desktop ? undefined : '本地 Mock Server 需要桌面客户端'"
          @click="mockStatus.running ? stopMock() : startMock()"
        >
          <AppIcon name="radio" :size="16" />{{ mockStatus.running ? '停止 Mock' : '启动 Mock' }}
        </button>
      </div>
    </div>

    <div v-if="!canvasPage" class="tabs">
      <button
        v-for="(n, i) in TABS"
        :key="n"
        :class="{ active: project.view === i }"
        @click="project.view = i"
      >
        {{ n }}
        <template v-if="i === 0">（{{ runKind === 'scenario' ? stepCount : selected.size }}/{{ runKind === 'scenario' ? activeSteps.length : runnable.length }}）</template>
      </button>
    </div>

    <!-- 集合运行 / 场景运行 -->
    <template v-if="project.view === 0">
      <div class="panel">
        <div class="spread">
          <div v-if="!canvasPage" class="row">
            <button
              type="button"
              class="btn small"
              :class="{ primary: runKind === 'collection' }"
              :disabled="running"
              @click="runKind = 'collection'"
            >
              按勾选接口
            </button>
            <button
              type="button"
              class="btn small"
              :class="{ primary: runKind === 'scenario' }"
              :disabled="running"
              @click="runKind = 'scenario'"
            >
              按自定义场景
            </button>
          </div>
          <span class="mute">
            启动时固定：环境 {{ displayContext.envName }} · 方式 {{ displayContext.modeLabel }}
          </span>
        </div>
        <div class="row" style="margin-top: 8px; gap: 12px; flex-wrap: wrap; align-items: center">
          <label class="row" style="gap: 4px">
            <span class="sub" style="margin: 0">执行方式</span>
            <select
              class="field compactField"
              :value="apis.execMode"
              :disabled="running"
              title="模式 × 协议统一支持表：不可用的执行模式对当前计划协议禁用并说明原因"
              @change="onExecModeChange"
            >
              <option
                v-for="opt in execModeOptions"
                :key="opt.mode"
                :value="opt.mode"
                :disabled="!opt.supported && opt.mode !== apis.execMode"
                :title="opt.reason"
              >
                {{ opt.label }}{{ opt.supported ? '' : '（协议不支持）' }}
              </option>
            </select>
          </label>
          <label class="row" style="gap: 4px">
            <input v-model.number="iterations" class="field compactField" type="number" min="1" step="1" :disabled="running" style="width: 64px" />
            <span class="sub" style="margin: 0">迭代次数</span>
          </label>
          <label class="row" style="gap: 4px">
            <input v-model.number="concurrency" class="field compactField" type="number" min="1" max="8" step="1" :disabled="running" style="width: 64px" />
            <span class="sub" style="margin: 0">并发度（默认 1 顺序）</span>
          </label>
          <label class="row" style="gap: 4px">
            <input v-model="assertStop" type="checkbox" :disabled="running" />
            <span class="sub" style="margin: 0">断言失败后立即停止（默认继续执行其余步骤）</span>
          </label>
          <label class="row" style="gap: 4px">
            <input v-model="allowWriteOps" type="checkbox" :disabled="running" />
            <span class="sub" style="margin: 0">允许执行写操作（POST / PUT / PATCH / DELETE，默认不勾选）</span>
          </label>
        </div>
        <div v-if="planProtocolIssues.length" class="notice failcard" style="margin-top: 8px">
          <b>当前执行模式「{{ execLabel }}」不支持计划中的 {{ planProtocolIssues.length }} 个步骤：</b>
          <div v-for="(it, i) in planProtocolIssues" :key="i" class="mute">
            第 {{ it.stepNo }} 步 {{ it.method }} {{ it.name }}：{{ it.reason }}
          </div>
        </div>
        <div v-else-if="planWriteSteps.length && !allowWriteOps" class="notice" style="margin-top: 8px">
          计划包含 {{ planWriteSteps.length }} 个写操作：默认不执行，请先勾选「允许执行写操作」。
        </div>
        <div v-if="apis.execMode === 'sim'" class="notice" style="margin-top: 8px">
          模拟执行：只走执行层模拟器，零真实网络 / IPC 调用；结果在报告与导出中标记为模拟通过，不记为真实通过。
        </div>
      </div>

      <!-- 集合选择 -->
      <div v-if="runKind === 'collection'" class="panel">
        <div class="spread">
          <strong>选择要运行的接口</strong>
          <span class="row">
            <button class="link" :disabled="running" @click="selectAll">全选</button>
            <button class="link" :disabled="running" @click="selectNone">清空</button>
          </span>
        </div>
        <p class="sub">
          按列表顺序执行，共享运行变量（脚本 <code>setRun</code> / 提取变量可跨步骤传递）。
        </p>
        <div v-if="!runnable.length" class="notice">当前集合没有可运行的 HTTP / SSE 接口</div>
        <div v-for="{ x, i } in runnable" :key="i" class="runItem">
          <input
            type="checkbox"
            :checked="selected.has(i)"
            :disabled="running"
            @change="toggleSel(i)"
          />
          <span class="method" :class="x.m">{{ methodLabel(x.m) }}</span>
          <button type="button" class="link" @click="onOpen(i)">{{ x.name }}</button>
          <span class="grow"></span>
          <span v-if="x.examples?.length" class="tag">示例 {{ x.examples.length }}</span>
          <span v-if="x.assertRules?.length" class="tag">规则 {{ x.assertRules.length }}</span>
          <span v-if="(x.pre || x.post || x.assert)?.trim()" class="tag">脚本</span>
        </div>
      </div>

      <!-- 场景步骤 -->
      <div v-else class="panel">
        <div class="spread">
          <button v-if="!canvasPage" class="btn" :disabled="running" @click="router.push('/canvas')">接口画布</button>
          <label v-else-if="scenarios.active" class="row">间隔 (ms)
            <input type="number" min="0" class="field compactField" :value="scenarios.active.intervalMs"
              @change="scenarios.updateScenario(scenarios.active.id,{intervalMs:Number(($event.target as HTMLInputElement).value)})" />
          </label>
          <label v-if="canvasPage && scenarios.active" class="row">
            <input type="checkbox" v-model="scenarios.active.stopOnError" :disabled="running"/> 失败时停止整个流程
          </label>
          <strong>场景：{{ scenarios.active?.name ?? '（无场景）' }}</strong>
          <span class="mute">
            间隔 {{ scenarios.active?.intervalMs ?? 0 }} ms ·
            {{ scenarios.active?.stopOnError !== false ? '遇错停止' : '遇错继续' }}
          </span>
        </div>
        <p v-if="!canvasPage" class="sub">
          按场景步骤顺序执行，同一接口可重复运行；步骤顺序与备注在左侧「测试场景」侧栏编辑，不改变接口树排序。
        </p>
        <div v-if="!activeSteps.length" class="notice">当前场景没有启用的步骤，请在左侧侧栏添加步骤。</div>
        <div v-for="s in activeSteps" :key="s.key" class="runItem">
          <span class="badge">{{ s.stepNo }}</span>
          <span v-if="s.method" class="method" :class="s.method">{{ methodLabel(s.method as never) }}</span>
          <button v-if="s.idx >= 0" type="button" class="link" @click="onOpen(s.idx)">{{ s.name }}</button>
          <span v-else class="mute">{{ s.name }}（关联接口已删除）</span>
          <span class="grow"></span>
          <span v-if="s.label" class="tag">{{ s.label }}</span>
        </div>
      </div>

      <!-- 数据驱动 -->
      <div class="panel">
        <div class="spread">
          <strong>数据驱动（可选 · CSV / JSON 对象数组 · 每行稳定 dataRowId）</strong>
          <span class="row">
            <button type="button" class="link" :disabled="running" @click="addDataRow">新增数据行</button>
            <button v-if="dataFileName" type="button" class="link" :disabled="running" @click="clearData">
              清除数据文件
            </button>
          </span>
        </div>
        <div class="row" style="margin-top: 8px; gap: 8px; flex-wrap: wrap">
          <input type="file" accept=".csv,.json,text/csv,application/json" :disabled="running" @change="onDataFile" />
          <span v-if="dataFileName" class="mute">{{ dataFileName }}</span>
          <span class="mute">数据仅保存在当前会话内存，不落盘；敏感列只参与不可逆摘要，不写入报告</span>
        </div>
        <div class="row" style="margin-top: 8px; gap: 8px; align-items: flex-start; flex-wrap: wrap">
          <textarea
            v-model="pasteText"
            class="pasteBox mono"
            rows="2"
            :disabled="running"
            placeholder="粘贴 CSV（首行表头）或 JSON 对象数组，例如：[{&quot;id&quot;:1,&quot;token&quot;:&quot;...&quot;}]"
          ></textarea>
          <button type="button" class="btn small" :disabled="running || !pasteText.trim()" @click="importPastedData">
            解析粘贴数据
          </button>
        </div>
        <div v-if="dataError" class="notice failcard" style="margin-top: 8px">{{ dataError }}</div>
        <template v-if="dataRows.length">
          <p class="sub" style="margin-top: 8px">
            共 {{ dataRows.length }} 行数据，已选 {{ selectedDataRows.size }} 行（每行独立运行变量 / 独立迭代状态，行内步骤共享；数据行变量覆盖环境与集合变量）。
          </p>
          <div class="tablebox dataTable">
            <table>
              <thead>
                <tr>
                  <th style="width: 32px">
                    <input
                      type="checkbox"
                      :checked="selectedDataRows.size === dataRows.length && dataRows.length > 0"
                      :disabled="running"
                      @change="
                        selectedDataRows =
                          selectedDataRows.size === dataRows.length
                            ? new Set()
                            : new Set(dataRows.map((_, i) => i))
                      "
                    />
                  </th>
                  <th style="width: 56px">#</th>
                  <th v-for="h in dataHeaders" :key="h">
                    {{ h }}
                    <span v-if="isSensitiveColumn(h)" class="tag" title="敏感列：值仅参与不可逆摘要，不写入报告 / 导出">敏感</span>
                  </th>
                  <th style="width: 110px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(dr, di) in dataRows" :key="dr.id" :title="'dataRowId: ' + dr.id">
                  <td>
                    <input
                      type="checkbox"
                      :checked="selectedDataRows.has(di)"
                      :disabled="running"
                      @change="toggleDataRow(di)"
                    />
                  </td>
                  <td>{{ di + 1 }}</td>
                  <td v-for="h in dataHeaders" :key="h" class="mono">
                    <input
                      v-model="dr.values[h]"
                      class="cellInput"
                      :type="isSensitiveColumn(h) ? 'password' : 'text'"
                      :disabled="running"
                      :title="isSensitiveColumn(h) ? '敏感值：不落盘、不写入报告' : h"
                    />
                  </td>
                  <td>
                    <button
                      type="button"
                      class="link"
                      :disabled="running"
                      title="只重跑这一行数据（按稳定 dataRowId）"
                      @click="rerunDataRows(new Set([di]))"
                    >
                      重跑
                    </button>
                    <button
                      type="button"
                      class="link"
                      :disabled="running"
                      title="删除该数据行"
                      @click="removeDataRow(di)"
                    >
                      删除
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <p class="sub" style="margin-top: 8px">
          总请求数：<b>{{ totalRequests }}</b>
          （{{ stepCount }} 个步骤 × {{ dataFileName ? `已选 ${dataCount}/${dataRows.length} 行` : '无文件 1 组' }} × {{ iterCount }} 轮）
          · 全表摘要 <code class="mono">{{ currentDataDigest.slice(0, 12) }}…</code>
        </p>
      </div>

      <div v-if="liveRows.length && running" class="panel">
        <strong>运行中… 已完成 {{ liveRows.length }} / {{ runningTotal }} 项</strong>
        <span class="mute">
          · 通过 {{ liveRows.filter((r) => r.outcome === 'passed').length }} / 模拟通过
          {{ liveRows.filter((r) => r.outcome === 'simulated').length }} / 失败
          {{ liveRows.filter((r) => r.outcome === 'failed' || r.outcome === 'error').length }}
        </span>
      </div>
    </template>

    <!-- Mock 服务（D07：HTTP Mock + Webhook 统一路由表） -->
    <template v-else-if="project.view === 1">
      <div class="panel">
        <div class="spread">
          <strong>本地 Mock Server（HTTP Mock + Webhook 统一路由）</strong>
          <span class="badge" :class="{ passBadge: mockStatus.running }">
            {{ mockStatus.running ? '运行中 · ' + mockStatus.url : '未启动' }}
          </span>
        </div>
        <p class="sub">
          从当前集合同时编译 {{ mockOrder.length }} 条有效路由（HTTP Mock 在前、Webhook 在后；列表顺序即首次命中顺序）。
          默认响应示例优先读取接口的「默认示例」（defaultExampleId），其次第一个可用示例，最后回退默认 JSON。
          端口在「项目设置 → 桌面端设置」中配置（当前 {{ desktopSettings.mockPort || 4010 }}），Webhook 与 HTTP Mock 共用该端口。
        </p>
        <p class="sub">
          路由 ID 基于稳定接口 ID（重排接口不会改变路由身份）；启动 / 更新失败时主进程保留旧服务。
          路由表变更后需重新点击「启动 Mock」/ 触发 Webhook 以合并更新路由。
        </p>
        <p v-if="!desktop" class="notice">
          检测到网页端：本地 Mock Server 仅在桌面客户端可用；网页端可使用「模拟执行」验证流程。
          <button
            class="link"
            type="button"
            title="切换执行位置到模拟执行"
            @click="apis.setExecMode('sim')"
          >
            切换到模拟执行
          </button>
        </p>
        <p v-if="mockStatus.running && mockServerConflicts.length" class="notice">
          主进程报告 {{ mockServerConflicts.length }} 条路由冲突：
          <span v-for="(c, i) in mockServerConflicts" :key="i" class="mute">{{ c }}<template v-if="i < mockServerConflicts.length - 1">；</template></span>
        </p>
        <p v-if="mockStatus.running && mockStatus.routes !== mockOrder.length" class="notice">
          注意：运行中的主进程路由数（{{ mockStatus.routes }}）与当前路由表（{{ mockOrder.length }}）不一致，监听地址暂不展示；请重新启动 Mock 合并更新路由表。
        </p>
      </div>

      <div class="tablebox panel">
        <table>
          <thead>
            <tr>
              <th style="width: 52px">顺序</th>
              <th>方法</th>
              <th>路径</th>
              <th>状态</th>
              <th>接口</th>
              <th>类型</th>
              <th>响应体来源</th>
              <th>监听地址（确认路由后显示）</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in mockRoutes" :key="r.id">
              <td>#{{ r.order }}</td>
              <td>
                <span class="method" :class="r.method">{{ r.method }}</span>
              </td>
              <td class="mono">{{ r.path }}</td>
              <td>{{ r.status }}</td>
              <td>{{ r.name }}</td>
              <td>
                <span class="tag">{{ r.kind === 'webhook' ? 'Webhook' : 'HTTP Mock' }}</span>
              </td>
              <td>{{ routeSourceLabel(r) }}</td>
              <td class="mono">{{ mockListenUrl(r) || '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- D07：冲突（重复跳过 + 路径重叠遮蔽）与实际命中顺序如实展示 -->
      <div v-if="mockConflicts.length" class="panel notice">
        <b>{{ mockConflicts.length }} 条路由冲突</b>
        <div v-for="(c, i) in mockConflicts" :key="c.id + '-' + i" class="mute">
          <span class="tag">{{ c.kind === 'duplicate' ? '重复已跳过' : '重叠遮蔽' }}</span>
          {{ c.message }}
        </div>
      </div>
      <div v-if="mockOrder.length" class="panel">
        <strong>实际命中顺序（先命中先返回）</strong>
        <div class="row" style="flex-wrap: wrap; gap: 6px; margin-top: 6px">
          <span v-for="o in mockOrder" :key="o.id" class="tag">
            #{{ o.order }} {{ o.method }} {{ o.path }} · {{ o.name }}
          </span>
        </div>
      </div>

      <h3 style="margin-top: 12px">命中日志</h3>
      <STable v-if="hits.length" :heads="['时间', '方法', '路径', '状态', '命中路由（顺序）', '监听地址', '耗时']">
        <tr v-for="(h, i) in hits" :key="i">
          <td>{{ h.time }}</td>
          <td>{{ h.method }}</td>
          <td class="mono">{{ h.path }}</td>
          <td>{{ h.status }}</td>
          <td>{{ hitRouteLabel(h) }}</td>
          <td class="mono">{{ hitListenUrl(h) || '—' }}</td>
          <td>{{ h.durationMs }} ms</td>
        </tr>
      </STable>
      <div v-else class="notice">暂无命中记录</div>
    </template>

    <!-- 运行记录（W06：条件固化、来源可见、报告历史切换 / 筛选） -->
    <template v-else>
      <!-- P1·04：跨刷新恢复由用户选择——恢复成功显式告知，可一键清除不再保留 -->
      <div v-if="restoredNotice" class="notice">
        已恢复上次运行记录（仅存于本机浏览器，关闭标签页后自动清除）。
        <button type="button" class="link" @click="clearSavedState">清除保存的记录</button>
      </div>
      <template v-if="lastReport">
        <div class="panel">
          <div class="spread">
            <div class="row">
              <span
                class="badge"
                :class="
                  lastReport.failed || lastReport.errors
                    ? 'failBadge'
                    : lastReport.passed
                      ? 'passBadge'
                      : ''
                "
              >
                {{
                  lastReport.stopped
                    ? `已停止 · ${lastReport.executed}/${lastReport.selected} 已执行`
                    : lastReport.haltedBy
                      ? `提前结束 · ${lastReport.executed}/${lastReport.selected} 已执行`
                      : `${lastReport.total} 项`
                }}
                · {{ lastReport.passed }} 通过 / {{ lastReport.failed }} 失败 / {{ lastReport.errors }} 错误
                <template v-if="lastReport.simulated"> / {{ lastReport.simulated }} 模拟通过</template>
                <template v-if="lastReport.skipped"> / {{ lastReport.skipped }} 跳过</template>
                <template v-if="lastReport.cancelled"> / {{ lastReport.cancelled }} 已取消</template>
                <template v-if="lastReport.notRun"> / {{ lastReport.notRun }} 未执行</template>
              </span>
              <span class="mute">
                {{ lastReport.startedAt.slice(0, 19).replace('T', ' ') }} · 环境
                {{ lastReport.envName || '—' }}
                （{{ lastReport.envId || '—' }}） · 执行方式 {{ lastReport.modeLabel }} /
                {{ lastReport.executor }}
              </span>
            </div>
            <!-- P0·02：运行前确认的实际目标摘要（变量环境 + 脱敏后目标主机），报告与确认框同口径 -->
            <div v-if="lastReport.targetSummary" class="notice">
              <AppIcon name="link" :size="13" />
              {{ lastReport.targetSummary }}
            </div>
            <div class="row" style="flex-wrap: wrap">
              <button
                v-if="dataRows.length && selectedDataRows.size && !running"
                class="btn small"
                @click="rerunSelected"
              >
                重跑选中数据行（{{ selectedDataRows.size }}）
              </button>
              <button
                v-if="activeFailedRows().length && !running"
                class="btn small"
                title="仅重跑失败步骤（精确到迭代 / 数据行 / 步骤）；复核后新建关联报告，保留原结果"
                @click="rerunFailed"
              >
                仅重跑失败步骤（{{ activeFailedRows().length }}）
              </button>
              <button
                v-if="activeFailedRows().some((r) => !!r.dataRowId) && !running"
                class="btn small"
                title="重跑包含失败项的数据行（整行全部步骤与迭代）"
                @click="rerunFailedDataRows"
              >
                重跑失败数据行
              </button>
              <button class="btn small" @click="exportJsonReport">导出 JSON</button>
              <button class="btn small" @click="exportJUnit">导出 JUnit</button>
            </div>
          </div>
          <p class="sub">
            <template v-if="lastReport.scenarioName">场景：{{ lastReport.scenarioName }} · </template>
            来源 runId <code class="mono">{{ lastReport.runId }}</code>
            <template v-if="lastReport.originRunId !== lastReport.runId">
              · 首次运行 <code class="mono">{{ shortRunId(lastReport.originRunId) }}</code>
            </template>
            <template v-if="lastReport.parentRunId">
              · 关联上次运行 <code class="mono">{{ shortRunId(lastReport.parentRunId) }}</code>
            </template>
            <template v-if="lastReport.linkedReportId">
              · 来源报告 <code class="mono">{{ lastReport.linkedReportId }}</code>
            </template>
            · 并入运行 {{ lastReport.sourceRunIds.length }} 次
          </p>
          <p class="sub">
            接口版本 <code class="mono">{{ lastReport.interfaceVersion.slice(0, 12) }}…</code>
            · 配置版本 {{ lastReport.configVersion || '未记录' }}
            · 数据摘要 <code class="mono">{{ lastReport.dataDigest.slice(0, 12) }}…</code>
            · 计划摘要 <code class="mono">{{ lastReport.planDigest.slice(0, 12) }}…</code>
            · 迭代 {{ lastReport.iterations }}
            <template v-if="lastReport.dataRowCount"> · 数据行 {{ lastReport.dataRowCount }}</template>
            · 断言失败策略：{{ lastReport.assertStop ? '立即停止' : '继续执行' }}
          </p>
          <p v-if="lastReport.stopped" class="sub">
            运行被手动停止：已执行 {{ lastReport.executed }} 项，已取消
            {{ lastReport.cancelled }} 项，未执行 {{ lastReport.notRun }} 项（计划
            {{ lastReport.selected }} 项；取消与跳过分开统计）。
          </p>
          <p v-else-if="lastReport.haltedBy" class="sub">
            提前结束（{{ lastReport.haltedBy }}）：已执行 {{ lastReport.executed }} 项，未执行
            {{ lastReport.notRun }} 项（计划 {{ lastReport.selected }} 项）。
          </p>
          <p class="sub">
            报告保存在本会话：跳转 / 刷新后自动恢复，关闭标签页后丢失；需要留存请导出 JSON / JUnit。
            模拟执行（sim）结果在报告与导出中均标注为模拟通过，不计入真实通过。
          </p>
        </div>

        <!-- 历史报告切换：条件不同新建并关联，历史报告保持不变 -->
        <div v-if="reports.length > 1" class="panel">
          <strong>历史报告（{{ reports.length }}）· 重跑会新建关联报告</strong>
          <div class="row" style="flex-wrap: wrap; gap: 6px; margin-top: 6px">
            <button
              v-for="(rp, ri) in reports"
              :key="rp.id"
              type="button"
              class="btn small"
              :class="{ primary: rp.id === lastReport.id }"
              :title="`runId ${rp.runId} · 条件 ${rp.conditionKey}`"
              @click="setActiveReport(rp.id)"
            >
              报告 {{ ri + 1 }} · {{ rp.envName || '—' }} · {{ rp.modeLabel }}/{{ rp.executor }} ·
              {{ rp.passed }}通过/{{ rp.failed }}失败/{{ rp.errors }}错误
              <template v-if="rp.simulated">/{{ rp.simulated }}模拟</template>
              <template v-if="rp.cancelled">/{{ rp.cancelled }}取消</template>
              <template v-if="rp.notRun">/{{ rp.notRun }}未执行</template>
              · {{ rp.startedAt.slice(5, 19).replace('T', ' ') }}
            </button>
          </div>
        </div>

        <div class="panel">
          <div class="spread">
            <div class="row" style="flex-wrap: wrap">
              <strong>结果行（{{ filteredRows.length }} / {{ rows.length }}）</strong>
              <select v-model="reportFilter" class="field compactField" aria-label="筛选结果">
                <option v-for="f in REPORT_FILTERS" :key="f.value" :value="f.value">
                  {{ f.label }}
                </option>
              </select>
              <span class="mute">
                每行展示来源 runId / 执行端 / 环境 / 数据行 / 重试次数；模拟通过不计入真实通过
              </span>
            </div>
          </div>
          <div v-if="!filteredRows.length" class="notice" style="margin-top: 8px">
            当前筛选条件下没有结果行
          </div>
        </div>

        <div v-for="r in filteredRows" :key="r.key" class="panel" :class="rowClass(r)">
          <div class="spread">
            <div class="row" style="flex-wrap: wrap">
              <AppIcon
                :name="r.outcome === 'passed' ? 'circle-check' : r.outcome === 'simulated' ? 'radio' : 'x'"
                :size="16"
              />
              <span v-if="r.method" class="method" :class="r.method">{{ methodLabel(r.method as never) }}</span>
              <button v-if="r.idx >= 0" type="button" class="link" @click="onOpen(r.idx)">{{ r.name }}</button>
              <span v-else class="mute">{{ r.name }}</span>
              <span v-if="r.simulated" class="tag">模拟执行</span>
              <span v-if="rowDataTag(r)" class="tag">{{ rowDataTag(r) }}</span>
              <span class="tag">来源 {{ shortRunId(r.runId) }}</span>
              <span class="tag">环境 {{ r.envName || '—' }}</span>
              <span class="tag">{{ r.modeLabel }} / {{ r.executor }}</span>
              <span v-if="r.attempt > 1" class="tag">重试 {{ r.attempt }}</span>
              <span class="mute">
                <template v-if="r.outcome === 'cancelled' || r.outcome === 'notRun' || r.outcome === 'skipped'">
                  {{ r.statusText }}
                </template>
                <template v-else-if="r.notSent">{{ r.statusText }}</template>
                <template v-else>{{ r.status }} {{ r.statusText }} · {{ r.elapsed }} ms</template>
              </span>
            </div>
            <div class="row">
              <button
                v-if="r.outcome !== 'passed' && r.apiId"
                type="button"
                class="link"
                title="跳转到接口定义；测试页当前状态会保留，返回后可继续查看本报告"
                @click="openFromReport(r)"
              >
                打开接口定义
              </button>
              <button
                v-if="(r.dataRow !== undefined || r.dataRowId) && !running"
                type="button"
                class="link"
                title="只重跑该数据行（按稳定 dataRowId）"
                @click="rerunRow(r)"
              >
                重跑该行
              </button>
              <span
                class="badge"
                :class="{
                  passBadge: r.outcome === 'passed',
                  failBadge: r.outcome === 'failed' || r.outcome === 'error',
                }"
              >
                {{ reportOutcomeLabel(r) }}
              </span>
            </div>
          </div>
          <!-- 输入摘要 + 错误 / 断言明细：失败行默认展开，可折叠 -->
          <details
            v-if="r.outcome !== 'passed' || r.error || r.scriptError || r.assertions.length || r.logs.length"
            class="rowDetail"
            :open="r.outcome === 'failed' || r.outcome === 'error'"
          >
            <summary>
              输入摘要：
              <span v-if="r.method" class="method" :class="r.method">{{ r.method }}</span>
              <code class="mono">{{ r.url || r.name }}</code>
              <span class="mute">· 耗时 {{ r.elapsed }} ms</span>
            </summary>
            <div v-if="r.simulated" class="notice">
              模拟执行结果（{{ r.modeLabel }} / {{ r.executor }}）：未发起真实网络请求，不计为真实通过。
            </div>
            <div v-if="r.error" class="notice failcard">{{ r.error }}</div>
            <div v-if="r.scriptError" class="notice failcard">脚本错误：{{ r.scriptError }}</div>
            <ul v-if="r.assertions.length" class="assertList">
              <li v-for="(a, ai) in r.assertions" :key="ai" :class="a.pass ? 'passBadge' : 'failBadge'">
                {{ a.pass ? '✓' : '✗' }} {{ a.name }}
                <span v-if="a.detail" class="mute">— {{ a.detail }}</span>
              </li>
            </ul>
            <details v-if="r.logs.length">
              <summary>脚本日志（{{ r.logs.length }}）</summary>
              <div v-for="(l, li) in r.logs" :key="li" class="logLine">
                <template v-for="(part, pi) in logLineParts(l)" :key="pi">
                  <JsonViewer v-if="part.json !== undefined" :value="part.json" />
                  <pre v-else>{{ part.text }}</pre>
                </template>
              </div>
            </details>
          </details>
        </div>
      </template>
      <div v-else-if="project.runCount" class="notice">
        历史累计运行 {{ project.runCount }} 次；本次会话暂无详细结果，请到「集合运行」重新执行。
      </div>
      <div v-else class="notice">暂无运行记录，请到「集合运行」执行一次集合。</div>
    </template>
  </article>
  </WorkbenchDialog>
</template>
<style scoped>
.page.canvasRunner {padding:0;border:0;margin:0;max-width:none;width:100%}
.page.canvasRunner .pageHead h1{font-size:18px;overflow-wrap:anywhere}
</style>

<style scoped>
/* F-03：窄屏头部纵向堆叠，主操作（运行场景/集合）独占一行，保证可见可点 */
@media (max-width: 760px) {
  .pageHead {
    flex-direction: column;
    align-items: stretch;
    gap: 12px;
  }
  .pageHeadTitle {
    min-width: 0;
  }
  .pageHeadTitle .sub {
    overflow-wrap: anywhere;
  }
  .pageHead > .row {
    width: 100%;
    flex-wrap: wrap;
  }
  .pageHead > .row .btn.primary {
    flex: 1 1 auto;
    justify-content: center;
  }
}
.runItem {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 2px;
  border-bottom: 1px solid var(--edge);
  font-size: 13px;
}
.btn.small {
  padding: 3px 8px;
  font-size: 12px;
}
.dataTable {
  max-height: 240px;
  overflow: auto;
}
.passRow {
  border-left: 3px solid var(--green, #16a34a);
}
.failRow {
  border-left: 3px solid var(--red, #dc2626);
}
.simRow {
  border-left: 3px solid var(--blue, #2563eb);
}
.mutedRow {
  border-left: 3px solid var(--edge, #cbd5e1);
  opacity: 0.85;
}
.pasteBox {
  flex: 1 1 320px;
  min-width: 240px;
  font-size: 12px;
  padding: 4px 6px;
  resize: vertical;
}
.cellInput {
  width: 100%;
  min-width: 80px;
  font-size: 12px;
  padding: 5px 7px;
  border: 1px solid transparent;
  border-radius: 6px;
}
.passBadge {
  color: var(--green, #16a34a);
}
.failBadge {
  color: var(--red, #dc2626);
}
.assertList {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 12px;
}
.rowDetail {
  margin-top: 6px;
}
.rowDetail summary {
  cursor: pointer;
  font-size: 12px;
}
.rowDetail .notice {
  margin-top: 6px;
}
.failcard {
  color: var(--red);
}
.logLine {
  margin: 2px 0;
}
.logLine :deep(.code) {
  padding: 4px 0;
  font-size: 12px;
}
.logLine :deep(.jsonPlain) {
  padding: 4px 0;
  font-size: 12px;
}
</style>

<style scoped>
.runSequence { padding-left:24px; overflow-wrap:anywhere; }
.runSequence li { margin-block:12px; }
.runSummary { display:none; }
@media(max-width:760px) {
  .runnerOpen { padding-bottom:calc(100px + env(safe-area-inset-bottom)); }
  .runnerOpen .panel .spread { flex-wrap:wrap; gap:8px; }
  .runnerOpen label.row:has(input[type=checkbox]) { display:grid; grid-template-columns:auto minmax(0,1fr); align-items:start; }
  .runnerOpen label.row .sub { white-space:normal; }
  .runnerOpen .pageHead > .runActions {
    position:fixed; inset:auto 0 0; z-index:5; background:var(--bg); border-top:1px solid var(--line);
    display:flex; justify-content:space-between; align-items:center; gap:10px; flex-wrap:nowrap;
    padding:10px 14px calc(10px + env(safe-area-inset-bottom)); width:100%;
  }
  .runnerOpen .pageHead > .runActions .btn { flex:none; width:auto; min-height:40px; }
  .runSummary { display:block; font-size:13px; overflow-wrap:anywhere; }
}
</style>
