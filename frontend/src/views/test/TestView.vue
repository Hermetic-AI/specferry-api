<script setup lang="ts">
import {normalizeBindings} from '@/utils/flow'
import {defineAsyncComponent} from 'vue'
const ScenarioCanvas=defineAsyncComponent(()=>import('./ScenarioCanvas.vue'))
import WorkbenchDialog from '@/components/layout/WorkbenchDialog.vue'

import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  useApis,
  useOnlineApis,
} from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { wireMethod, writes, type PlanStep } from './runPlan'
import { useCollectionRunner, MODE_LABEL, OUTCOME_LABEL, protocolIssues as protocolIssuesOf, kindOfMethod } from './useCollectionRunner'
import { exportRunCsv, exportRunHtml, exportRunJson, exportRunJunit, rowDataTagOf } from '@/utils/runExport'
import { createTestSets, isSuite, newTestSetId, testSetExportPayload, type TestPriority, type TestSet } from '@/stores/testSets'
import { createTestData, datasetRowsFor, newTestDataId, type TestDataset } from '@/stores/testData'
import { appendRunHistory } from '@/stores/runHistory'
import RunHistoryView from './RunHistoryView.vue'
import TestDataEditor from './TestDataEditor.vue'
import CookieManager from './CookieManager.vue'
import { readChecks } from '@/utils/endpointChecks'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { scenarioScope, useActiveScenarios } from '@/stores/scenarios'
import { execModeSupport } from '@/exec'
import type { ExecMode } from '@/exec/types'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import { methodLabel } from '@/mocks/project'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import { splitJsonParts, type JsonTextPart } from '@/utils/json'
import { desktopApi } from '@/desktop'
import { desktopSettings } from '@/desktop/settings'
import type { DesktopMockHit, DesktopMockStatus } from '@/desktop/types'
import {
  compileMockRoutes,
  dataDigestOf,
  isSensitiveColumn,
  newDataRowId,
  shortRunId,
  type CompiledMockRoute,
  type DataRow,
  type MockRouteConflict,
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
const TABS = ['测试', 'Mock 服务', '运行记录']

const router = useRouter()
const route = useRoute()
// 画布模式：/canvas 旧链接经路由重定向到 /test?edit=canvas（P1·13）；查询驱动，可随页切换
const canvasPage = computed(() => route.name === 'canvas' || route.query.edit === 'canvas')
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
const EXEC_MODES: ExecMode[] = ['browser', 'proxy', 'sim', 'agent']
const execLabel = computed(() => MODE_LABEL[apis.execMode] ?? apis.execMode)

/* ---------------- 运行模式 / 计划 ---------------- */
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
/* ---------------- 数据文件（CSV / JSON，可粘贴 / 编辑） ---------------- */
const iterations = ref(1)
const assertStop = ref(false)
/** 是否保留响应正文（脱敏 + 截断，供详情抽屉查看；请求很多时可关闭以节省内存，P0·09） */
const keepBodies = ref(true)
/** 失败自动重试次数（P1·15；仅只读请求，写操作不重试） */
const retry = ref(0)
/** 运行结束后保留脚本改写的环境变量（P1·17；默认丢弃本次改动） */
const keepVars = ref(false)
/** 步骤用例绑定草稿（P1·21）：apiId → 用例名；随测试集保存 */
const caseBindings = ref<Record<string, string>>({})
/** 运行前清空本地 Cookie（P1·22；仅桌面端本地 Agent 有 Cookie 容器） */
const cookieIsolated = ref(false)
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
  selectedDsId.value = '' // 命名数据集选择一并清除
}

function toggleDataRow(i: number): void {
  const next = new Set(selectedDataRows.value)
  if (next.has(i)) next.delete(i)
  else next.add(i)
  selectedDataRows.value = next
}

/* ---------------- 运行报告筛选 ---------------- */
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
const breaks = ref<string[]>([])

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

/** 只存摘要 / 状态 / 断言 / 耗时，脚本日志等正文不落存储；数据行原文不进入报告 */
function toSavedRow(r: RunRow): SavedRunRow {
  const copy: RunRow = { ...r }
  delete (copy as Partial<RunRow>).logs
  // 响应正文仅运行期间留存，不写入会话持久化
  delete (copy as Partial<RunRow>).responseBody
  delete (copy as Partial<RunRow>).responseBodyTruncated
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
        rows: rp.rows.map((r) => ({ ...r, logs: [], responseBody: undefined })),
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
  if (canvasPage.value) {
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
  stopRun() // 运行引擎内部会中止进行中的请求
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

/** 运行前确认（F05）：列出执行位置 / 环境 / 写操作，确认后才真正发请求 */
const pendingList = computed(() => runnable.value.filter((r) => selected.value.has(r.i)))

const planSteps = computed<PlanStep[]>(() => {
  if (activeKind.value === 'suite') return suitePlanSteps.value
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

const planProtocolIssues = computed(()=>protocolIssuesOf(runnerDeps, planSteps.value))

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

/* ---------------- 运行引擎（useCollectionRunner，自本文件抽出） ---------------- */
const runnerDeps = {
  apis, project, ui, source, scenarios,
  scope, canvasPage: () => canvasPage.value,
  runKind, planSteps, iterCount, concurrency, assertStop, allowWriteOps,
  dataError, dataFileName, dataRows, dataHeaders, selectedDataRows, currentDataDigest, dataCount,
  breaks, keepBodies, retry, keepVars, caseBindings,
  onRunStart: () => { stateDisabled.value = false },
  beforeRun: async () => {
    // P1·22：勾选「从空 Cookie 开始」时，运行前清空本地 Cookie 容器
    if (cookieIsolated.value && desktop) {
      try {
        await desktop.net.clearCookies()
        ui.toast('已清空本地 Cookie：本次运行从空 Cookie 开始')
      } catch {
        /* 清空失败不阻塞运行 */
      }
    }
  },
  onOpenRunner: () => openRunner(0),
  onRequestRun: () => { runnerOpen.value = false },
  onRunFinished: () => { if (canvasPage.value) runnerOpen.value = false },
  onRunHistory: (rep: RunReport) => {
    // P1·11：本机运行历史（IndexedDB，每作用域最近 50 次；不含响应正文与密钥）
    void appendRunHistory({
      id: rep.id,
      scopeKey: historyScopeKey.value,
      planName: rep.scenarioName || currentSet.value?.name || rep.projectName || '未命名运行',
      kind: rep.scenarioId ? 'scenario' : 'collection',
      at: rep.finishedAt,
      envName: rep.envName,
      mode: rep.mode,
      modeLabel: rep.modeLabel,
      executor: rep.executor,
      durationMs: Math.max(0, Date.parse(rep.finishedAt) - Date.parse(rep.startedAt)),
      stopped: !!rep.stopped,
      haltedBy: rep.haltedBy,
      counts: {
        total: rep.total, executed: rep.executed, passed: rep.passed, failed: rep.failed,
        errors: rep.errors, skipped: rep.skipped, cancelled: rep.cancelled, notRun: rep.notRun,
        simulated: rep.simulated,
      },
      rows: rep.rows.map((r) => ({
        stepId: r.stepId, apiId: r.apiId, name: r.name, method: r.method, outcome: r.outcome,
        status: r.status, elapsed: r.elapsed, dataRow: r.dataRow, dataRowId: r.dataRowId,
        iteration: r.iteration, attempt: r.attempt, error: r.error,
        assertPass: r.assertions.filter((a) => a.pass).length, assertTotal: r.assertions.length,
      })),
    })
  },
}
const {
  running, runningTotal, runningContext, liveRows, feedback, traces, runSummary, paused, resume,
  reports, activeReportId, lastReport, rows,
  debugRun, requestRun, stopRun,
  rerunDataRows, rerunSelected, rerunRow, rerunFailed, rerunFailedDataRows, activeFailedRows,
} = useCollectionRunner(runnerDeps)

/* ---------------- 测试集（P1·10/18）：命名保存的集合运行计划 ---------------- */
/** 测试集 / 运行历史的作用域键（在线项目按上下文，本地按集合，切换时重新加载） */
const historyScopeKey = computed(() =>
  scope
    ? 'online:' + (source.onlineContextKey.value || scope)
    : 'local:' + (source.workspaceActiveCollectionId.value || source.workspaceRoot.value || 'default'),
)
const testSetStore = createTestSets(historyScopeKey.value)
watch(historyScopeKey, (k) => testSetStore.reload(k))
/** 命名测试数据集（P1·20）：同一作用域；编辑器经 ui.openModal 打开 */
const testDataStore = createTestData(historyScopeKey.value)
watch(historyScopeKey, (k) => testDataStore.reload(k))

/** 当前选中的测试集；空串表示「未保存的选择」 */
const currentSetId = ref('')
const planDirty = ref(false)
const planMenuOpen = ref(false)
const metaOpen = ref(false)
const renameOpen = ref(false)
const renameDraft = ref('')
const currentSet = computed(() => (currentSetId.value ? testSetStore.get(currentSetId.value) : undefined))
const planName = computed(() => currentSet.value?.name ?? '未保存的选择')

/** 应用测试集期间不标记脏状态 */
let applyingSet = false
watch(
  [selected, iterations, concurrency, assertStop, allowWriteOps, keepBodies, retry, keepVars, caseBindings],
  () => {
    if (!applyingSet && currentSetId.value) planDirty.value = true
  },
)

function snapshotSettings() {
  return {
    iterations: iterCount.value,
    concurrency: Math.min(8, Math.max(1, Number(concurrency.value) || 1)),
    assertStop: assertStop.value,
    allowWriteOps: allowWriteOps.value,
    keepBodies: keepBodies.value,
  }
}

/** 载入测试集 / 套件：按稳定 ID 恢复勾选与运行设置（已删除的接口自动跳过） */
function applySet(s: TestSet): void {
  applyingSet = true
  const ids = new Set(
    isSuite(s) ? (s.members ?? []).flatMap((mid) => testSetStore.get(mid)?.steps ?? []) : s.steps,
  )
  selected.value = new Set(apis.items.map((x, i) => (x.id && ids.has(x.id) ? i : -1)).filter((i) => i >= 0))
  if (isSuite(s)) suiteMembers.value = [...(s.members ?? [])]
  iterations.value = s.settings.iterations || 1
  concurrency.value = Math.min(8, Math.max(1, Number(s.settings.concurrency) || 1))
  assertStop.value = !!s.settings.assertStop
  allowWriteOps.value = !!s.settings.allowWriteOps
  keepBodies.value = s.settings.keepBodies !== false
  caseBindings.value = { ...s.cases }
  currentSetId.value = s.id
  planDirty.value = false
  planMenuOpen.value = false
  applyingSet = false
  const total = isSuite(s) ? (s.members ?? []).length : s.steps.length
  const used = selected.value.size
  const dropped = total - used
  ui.toast(`已载入${isSuite(s) ? '套件' : '测试集'}「${s.name}」${dropped > 0 ? `（${dropped} 个接口已不在集合中，自动跳过）` : ''}`)
}

function savePlan(): void {
  if (runKind.value !== 'collection') return
  const existing = currentSet.value
  // 套件：保存成员顺序与运行设置
  if (existing && isSuite(existing)) {
    if (!suiteMembers.value.length) {
      ui.toast('请先添加套件成员')
      return
    }
    testSetStore.upsert({ ...existing, members: [...suiteMembers.value], settings: snapshotSettings(), cases: { ...caseBindings.value } })
    planDirty.value = false
    ui.toast(`已更新套件「${existing.name}」（${suiteMembers.value.length} 个成员）`)
    return
  }
  const steps = planSteps.value.map((s) => s.apiId)
  if (!steps.length) {
    ui.toast('请先勾选要保存的接口')
    return
  }
  const set: TestSet = existing
    ? { ...existing, steps, settings: snapshotSettings(), cases: { ...caseBindings.value } }
    : {
        id: newTestSetId(),
        name: `测试集 ${testSetStore.sets.value.length + 1}`,
        steps,
        meta: {},
        settings: snapshotSettings(),
        cases: { ...caseBindings.value },
        updatedAt: '',
      }
  testSetStore.upsert(set)
  currentSetId.value = set.id
  planDirty.value = false
  ui.toast(existing ? `已更新测试集「${set.name}」（${steps.length} 个接口）` : `已保存测试集「${set.name}」，可在菜单里重命名`)
}

function renamePlan(): void {
  const s = currentSet.value
  const name = renameDraft.value.trim()
  renameOpen.value = false
  if (!s || !name || name === s.name) return
  testSetStore.upsert({ ...s, name })
  ui.toast('已重命名')
}

function copyPlan(): void {
  const s = currentSet.value
  if (!s) return
  const copy: TestSet = {
    ...s,
    id: newTestSetId(),
    name: s.name + ' 副本',
    meta: s.meta ? { ...s.meta, tags: [...(s.meta.tags ?? [])] } : {},
    steps: [...s.steps],
    members: s.members ? [...s.members] : undefined,
    updatedAt: '',
  }
  testSetStore.upsert(copy)
  planMenuOpen.value = false
  applySet(copy)
}

function deletePlan(): void {
  const s = currentSet.value
  if (!s) return
  if (!window.confirm(`删除测试集「${s.name}」？接口与运行记录不受影响。`)) return
  testSetStore.remove(s.id)
  currentSetId.value = ''
  planDirty.value = false
  planMenuOpen.value = false
  ui.toast('已删除测试集')
}

function exportPlan(): void {
  const s = currentSet.value
  if (!s) return
  project.downloadFile(`specferry-testset-${s.name}-${new Date().toISOString().slice(0, 10)}.json`, testSetExportPayload(s))
  ui.toast('已导出测试集 JSON，可在其他人的本机导入使用')
}

function setMetaPriority(p: TestPriority): void {
  const s = currentSet.value
  if (!s) return
  const meta = { ...s.meta, priority: s.meta?.priority === p ? '' : p }
  testSetStore.upsert({ ...s, meta })
}

function updateMetaTags(v: string): void {
  const s = currentSet.value
  if (!s) return
  testSetStore.upsert({ ...s, meta: { ...s.meta, tags: v.split(/[,，\s]+/).filter(Boolean) } })
}

function updateMetaDesc(v: string): void {
  const s = currentSet.value
  if (!s) return
  testSetStore.upsert({ ...s, meta: { ...s.meta, description: v } })
}

/* ---------------- 测试套件（P1·19）：多个测试集按顺序合并运行 ---------------- */
/** 套件成员的编辑草稿（仅套件模式下使用） */
const suiteMembers = ref<string[]>([])
const suiteAddOpen = ref(false)
const suiteGenPrio = ref<'P0' | 'P1' | 'P2'>('P0')
const activeKind = computed<'set' | 'suite'>(() => (isSuite(currentSet.value) ? 'suite' : 'set'))

/** 套件的合并步骤：按成员草稿顺序拼接，重复出现的接口加序号后缀保证 key 唯一 */
const suitePlanSteps = computed<PlanStep[]>(() => {
  if (!suiteMembers.value.length) return []
  const out: PlanStep[] = []
  const seen = new Map<string, number>()
  for (const mid of suiteMembers.value) {
    const ms = testSetStore.get(mid)
    if (!ms) continue
    const ids = new Set(ms.steps)
    apis.items.forEach((x, i) => {
      if (!x.id || !ids.has(x.id)) return
      const n = (seen.get(x.id) ?? 0) + 1
      seen.set(x.id, n)
      out.push({
        key: 'col-' + x.id + (n > 1 ? '#' + n : ''),
        stepNo: out.length + 1,
        stepIndex: out.length,
        idx: i,
        apiId: x.id,
        name: x.name,
        method: x.m,
        wireMethod: wireMethod(x.m, apis.cfgAt(i).transport),
        label: '',
        groupLabel: ms.name,
      })
    })
  }
  return out
})

/** 套件分组（stepId → 成员名），传给 StepResultTable 插分组头 */
const stepGroups = computed<Record<string, string> | undefined>(() => {
  if (activeKind.value !== 'suite') return undefined
  const m: Record<string, string> = {}
  for (const s of suitePlanSteps.value) if (s.groupLabel) m[s.key] = s.groupLabel
  return Object.keys(m).length ? m : undefined
})

const suiteMemberName = (id: string): string => testSetStore.get(id)?.name ?? '（已删除的测试集）'
/** 套件按成员草稿判断能否保存；测试集按当前步骤数 */
const canSavePlan = computed(() => (activeKind.value === 'suite' ? suiteMembers.value.length > 0 : planSteps.value.length > 0))
const suiteMemberCount = (id: string): number => testSetStore.get(id)?.steps.length ?? 0
const suiteCandidates = computed(() =>
  testSetStore.sets.value.filter((s) => !isSuite(s) && !suiteMembers.value.includes(s.id)),
)

function newSuite(): void {
  const s: TestSet = {
    id: newTestSetId(),
    name: `套件 ${testSetStore.sets.value.filter((x) => isSuite(x)).length + 1}`,
    kind: 'suite',
    steps: [],
    members: [],
    meta: {},
    settings: snapshotSettings(),
    updatedAt: '',
  }
  testSetStore.upsert(s)
  applySet(s)
  ui.toast('已新建套件：添加测试集成员后运行')
}

function addSuiteMember(id: string): void {
  if (!suiteMembers.value.includes(id)) suiteMembers.value.push(id)
  suiteAddOpen.value = false
  planDirty.value = true
}

function removeSuiteMember(id: string): void {
  suiteMembers.value = suiteMembers.value.filter((x) => x !== id)
  planDirty.value = true
}

function moveSuiteMember(id: string, d: number): void {
  const i = suiteMembers.value.indexOf(id)
  const j = i + d
  if (i < 0 || j < 0 || j >= suiteMembers.value.length) return
  suiteMembers.value.splice(i, 1)
  suiteMembers.value.splice(j, 0, id)
  planDirty.value = true
}

/** 按优先级一键生成：把该优先级的全部测试集按列表顺序加入 */
function genSuiteByPrio(): void {
  const add = testSetStore.sets.value.filter(
    (s) => !isSuite(s) && s.meta?.priority === suiteGenPrio.value && !suiteMembers.value.includes(s.id),
  )
  suiteMembers.value.push(...add.map((s) => s.id))
  suiteAddOpen.value = false
  if (suiteMembers.value.length) planDirty.value = true
  ui.toast(add.length ? `已加入 ${add.length} 个 ${suiteGenPrio.value} 测试集` : `没有可加入的 ${suiteGenPrio.value} 测试集`)
}

/** 认证步骤候选（当前计划的全部接口） */
const authStepOptions = computed(() =>
  planSteps.value.filter((s) => s.idx >= 0).map((s) => ({ id: s.apiId, label: s.method + ' ' + s.name })),
)
function onAuthStepChange(v: { apiId: string; path: string; varName: string } | null): void {
  apis.setRunAuthStep(v)
}

/* ---------------- 命名测试数据集（P1·20） ---------------- */
const selectedDsId = ref('')
const dsEnvOptions = computed(() => project.envs.map((e) => ({ id: e.id, name: e.name })))
const selectedDs = computed(() => (selectedDsId.value ? testDataStore.get(selectedDsId.value) : undefined))

/** 载入命名数据集到数据面板（分环境配置取当前环境的那份） */
function applyNamedDataset(id: string): void {
  selectedDsId.value = id
  const d = selectedDs.value
  if (!d) return
  const envId = project.envs[project.envIndex ?? 0]?.id
  const rows = datasetRowsFor(d, envId)
  dataFileName.value = d.name
  dataHeaders.value = [...d.variables]
  dataRows.value = rows.map((r) => ({
    id: newDataRowId(),
    values: Object.fromEntries(d.variables.map((v, i) => [v, r[i] ?? ''])),
  }))
  selectedDataRows.value = new Set(rows.map((_, i) => i))
  dataError.value = ''
  pasteText.value = ''
  ui.toast(`已载入数据集「${d.name}」：${rows.length} 行`)
}

function openDatasetEditor(id?: string): void {
  const base = id ? testDataStore.get(id) : undefined
  const draft: TestDataset = base
    ? (JSON.parse(JSON.stringify(base)) as TestDataset)
    : { id: newTestDataId(), name: '未命名数据', variables: ['var1', 'var2'], secret: [false, false], rows: [['', '']], byEnv: {}, updatedAt: '' }
  ui.openModal('测试数据', TestDataEditor, {
    draft,
    envOptions: dsEnvOptions.value,
    onSave: (patch: TestDataset) => {
      testDataStore.upsert(JSON.parse(JSON.stringify(patch)) as TestDataset)
      ui.closeModal()
      // 正在使用该数据集时重新载入最新数据
      if (selectedDsId.value === patch.id) applyNamedDataset(patch.id)
    },
    onClose: () => ui.closeModal(),
  })
}

/* ---------------- 用例绑定（P1·21） ---------------- */
/** 接口 → 已保存用例名列表（供目录徽标、「有用例」筛选与绑定弹层） */
const caseNames = computed<Record<string, string[]>>(() => {
  const out: Record<string, string[]> = {}
  for (const x of apis.items) {
    if (!x.id) continue
    const names = readChecks(apis.checksKey(x)).cases.map((c) => c.name)
    if (names.length) out[x.id] = names
  }
  return out
})

function bindCase(apiId: string, name: string | null): void {
  const next = { ...caseBindings.value }
  if (name) next[apiId] = name
  else delete next[apiId]
  caseBindings.value = next
  planDirty.value = true
}

/** Cookie 管理（P1·22）：查看 / 清空桌面端本地 Cookie 容器 */
function openCookieManager(): void {
  ui.openModal('Cookie 管理', CookieManager, { onClose: () => ui.closeModal() })
}

/* ---------------- 运行栏 / 步骤结果表（P0 组件接线） ---------------- */
import RunBar from './RunBar.vue'
import CasePicker from './CasePicker.vue'
import StepResultTable from './StepResultTable.vue'
import RunDetailDrawer from './RunDetailDrawer.vue'

/** 执行方式变更（RunBar 下拉；保留 D03 支持表校验） */
function setExecMode(v: string): void {
  if (EXEC_MODES.includes(v as ExecMode)) apis.setExecMode(v as ExecMode)
}

/** 集合级认证摘要（运行栏「认证」chip 显示；真实生效链在发送时按接口 → 目录 → 集合解析） */
const collectionAuthType = computed(() => (apis.collection.auth || '').trim() || '无需认证')
const collectionAuthSource = computed(() =>
  collectionAuthType.value === '无需认证' ? '集合默认（无需认证）' : '集合配置',
)
/** 本次运行是否指定了临时认证（运行结束后由运行器清除） */
const authOverrideType = computed(() => apis.runAuthOverride?.type ?? null)
function onAuthChange(ov: { type: string; token?: string; cfg?: Record<string, unknown> } | null): void {
  apis.setRunAuthOverride(ov as never)
}

/** 运行中实时进度（RunBar 同一位置显示） */
const runProgress = computed(() => {
  if (!running.value) return null
  return {
    done: liveRows.value.length,
    total: runningTotal.value,
    passed: liveRows.value.filter((r) => r.outcome === 'passed').length,
    failed: liveRows.value.filter((r) => r.outcome === 'failed').length,
    errors: liveRows.value.filter((r) => r.outcome === 'error').length,
  }
})

/** 步骤结果表数据：运行中用实时行，结束后用报告行（含排序后的完整结果） */
const tableRows = computed<RunRow[]>(() => (rows.value.length ? rows.value : liveRows.value))

/** 详情抽屉（步骤即结果：点任意一行查看请求 / 断言 / 日志 / 响应正文） */
const drawerRow = ref<RunRow | null>(null)
function openStep(r: RunRow): void {
  drawerRow.value = r
}
function rerunStep(r: RunRow): void {
  if (r.dataRowId) rerunRow(r)
  else rerunFailed()
}
function drawerRerun(r: RunRow): void {
  drawerRow.value = null
  rerunStep(r)
}
/** 新一轮运行开始时关闭详情抽屉（旧行对象已失效） */
watch(running, (v) => {
  if (v) drawerRow.value = null
})

/** 行归属标签（数据行 / 轮次 / 场景步骤 / 重试次数），报告与导出共用 */
function rowDataTag(r: RunRow): string {
  return rowDataTagOf(r, lastReport.value)
}

function exportJsonReport(): void {
  const rep = lastReport.value
  if (!rep) return
  exportRunJson(rep, project.downloadFile)
  ui.toast('已导出 JSON 报告')
}

function exportJUnit(): void {
  const rep = lastReport.value
  if (!rep) return
  exportRunJunit(rep, project.downloadFile)
  ui.toast('已导出 JUnit 报告')
}

function exportCsvReport(): void {
  const rep = lastReport.value
  if (!rep) return
  exportRunCsv(rep, project.downloadFile)
  ui.toast('已导出 CSV 结果表')
}

function exportHtmlReport(): void {
  const rep = lastReport.value
  if (!rep) return
  exportRunHtml(rep, project.downloadFile)
  ui.toast('已导出 HTML 报告，可直接发给他人')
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
  <!-- 画布并入（P1·13）：画布模式下的返回入口 -->
  <button v-if="canvasPage" type="button" class="btn canvasBack" @click="router.push({ path: '/test' })">
    返回步骤列表
  </button>
  <WorkbenchDialog v-if="!canvasPage || runnerOpen" :inline="!canvasPage" wide
    :title="project.view===2?'运行记录':'运行设置'" @close="runnerOpen=false">
  <article class="page" :class="{canvasRunner:canvasPage,runnerOpen:project.view===0}">
    <div class="spread pageHead" v-if="!canvasPage || project.view===0">
      <div class="pageHeadTitle">
        <h1>{{canvasPage?scenarios.active?.name:'自动化测试'}}</h1>
        <p class="sub measured">
          <template v-if="!canvasPage">集合运行器 · 本地 Mock Server · </template>当前执行位置：{{ displayContext.modeLabel }} · 环境：{{ displayContext.envName }}
        </p>
      </div>
      <div class="row" v-if="project.view === 1 && session.permitted('mock')">
        <button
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
        <div v-if="planProtocolIssues.length" class="notice failcard" style="margin-top: 8px">
          <b>当前执行模式「{{ execLabel }}」不支持计划中的 {{ planProtocolIssues.length }} 个步骤：</b>
          <div v-for="(it, i) in planProtocolIssues" :key="i" class="mute">
            第 {{ it.stepNo }} 步 {{ it.method }} {{ it.name }}：{{ it.reason }}
          </div>
        </div>
        <div v-else-if="planWriteSteps.length && !allowWriteOps" class="notice" style="margin-top: 8px">
          计划包含 {{ planWriteSteps.length }} 个写操作：默认不执行，请先在运行栏勾选「允许执行写操作」。
        </div>
        <div v-if="apis.execMode === 'sim'" class="notice" style="margin-top: 8px">
          模拟执行：只走执行层模拟器，零真实网络 / IPC 调用；结果在报告与导出中标记为模拟通过，不记为真实通过。
        </div>
      </div>

      <!-- 测试集（P1·10/18）：保存 / 载入命名计划，带优先级与标签 -->
      <div v-if="runKind === 'collection' && !canvasPage" class="panel planBar">
        <div class="spread" style="flex-wrap: wrap; gap: 8px">
          <div class="row" style="gap: 6px; flex-wrap: wrap">
            <span class="planWrap">
              <button type="button" class="btn small" :title="currentSet?.meta?.description || '选择或保存测试集'" @click="planMenuOpen = !planMenuOpen">
                {{ planName }}<template v-if="planDirty"> ·</template> ▾
              </button>
              <div v-if="planMenuOpen" class="planMenu">
                <button type="button" class="mi" :class="{ on: !currentSetId }" @click="currentSetId = ''; planDirty = false; planMenuOpen = false">
                  未保存的选择
                </button>
                <button
                  v-for="s in testSetStore.sets.value"
                  :key="s.id"
                  type="button"
                  class="mi"
                  :class="{ on: s.id === currentSetId }"
                  :title="s.meta?.description || s.name"
                  @click="applySet(s)"
                >
                  <span v-if="s.meta?.priority" class="prio" :class="s.meta.priority">{{ s.meta.priority }}</span>
                  <span v-if="isSuite(s)" class="tag">套件</span>
                  {{ s.name }}
                  <small>{{ isSuite(s) ? (s.members?.length ?? 0) + ' 个成员' : s.steps.length + ' 步' }}</small>
                </button>
                <div class="miSep"></div>
                <button type="button" class="mi" @click="newSuite">＋ 新建套件（多个测试集合并运行）</button>
              </div>
            </span>
            <button v-if="currentSet" type="button" class="btn small" :class="{ primary: planDirty }" :disabled="planDirty && !canSavePlan" @click="savePlan()">
              {{ planDirty ? '保存修改' : '已保存' }}
            </button>
            <button v-else type="button" class="btn small primary" :disabled="!planSteps.length" title="把当前勾选与运行设置保存为命名测试集" @click="savePlan()">
              保存为测试集
            </button>
            <template v-if="currentSet">
              <button type="button" class="btn small" @click="metaOpen = !metaOpen">
                <span v-if="currentSet.meta?.priority" class="prio" :class="currentSet.meta.priority">{{ currentSet.meta.priority }}</span>
                <template v-if="currentSet.meta?.tags?.length">{{ currentSet.meta.tags.map((t) => '#' + t).join(' ') }}</template>
                <template v-else>计划信息</template>
              </button>
              <div v-if="metaOpen" class="planMenu metaPanel">
                <div class="miHead">优先级（再点一次取消）</div>
                <div class="row" style="gap: 4px; padding: 0 10px 4px">
                  <button v-for="p in ['P0', 'P1', 'P2', 'P3']" :key="p" type="button" class="btn small prioBtn" :class="{ primary: currentSet.meta?.priority === p }" @click="setMetaPriority(p as TestPriority)">
                    {{ p }}
                  </button>
                </div>
                <label class="metaRow">标签<input :value="(currentSet.meta?.tags ?? []).join(', ')" placeholder="回归, 冒烟" @change="updateMetaTags(($event.target as HTMLInputElement).value)" /></label>
                <label class="metaRow">说明<input :value="currentSet.meta?.description ?? ''" placeholder="这个测试集验证什么、什么时候跑" @change="updateMetaDesc(($event.target as HTMLInputElement).value)" /></label>
              </div>
            </template>
          </div>
          <div v-if="currentSet" class="row" style="gap: 4px">
            <template v-if="renameOpen">
              <input v-model="renameDraft" class="field compactField" style="width: 160px" placeholder="新名称" @keyup.enter="renamePlan" />
              <button type="button" class="btn small primary" @click="renamePlan">确定</button>
            </template>
            <button v-else type="button" class="link" @click="renameDraft = currentSet.name; renameOpen = true">重命名</button>
            <button type="button" class="link" @click="copyPlan">复制</button>
            <button type="button" class="link" @click="exportPlan">导出 JSON</button>
            <button type="button" class="link" style="color: var(--red)" @click="deletePlan">删除</button>
          </div>
        </div>
      </div>

      <!-- 运行栏（P0·02：环境 / 方式 / 迭代 / 并发 / 认证 / 运行一行集中；运行中变为进度与停止） -->
      <RunBar
        :running="running"
        :can-run="session.permitted('runtest') && !!dataCount"
        :run-kind="runKind"
        :exec-mode="apis.execMode"
        :mode-options="execModeOptions"
        v-model:iterations="iterations"
        v-model:concurrency="concurrency"
        v-model:assert-stop="assertStop"
        v-model:allow-write="allowWriteOps"
        v-model:keep-bodies="keepBodies"
        v-model:keep-vars="keepVars"
        v-model:retry="retry"
        v-model:cookie-isolated="cookieIsolated"
        :progress="runProgress"
        :auth-type="collectionAuthType"
        :auth-source="collectionAuthSource"
        :auth-override-type="authOverrideType"
        :auth-step="apis.runAuthStep ?? null"
        :auth-step-options="authStepOptions"
        :online="!!scope"
        :selected-count="stepCount"
        :total-runnable="runnable.length"
        :env-name="displayContext.envName"
        :mode-label="displayContext.modeLabel"
        @update:exec-mode="setExecMode"
        @auth-change="onAuthChange"
        @auth-step-change="onAuthStepChange"
        @open-cookies="openCookieManager"
        @open-collection-settings="router.push('/collection')"
        @run="requestRun()"
        @stop="stopRun"
      />

      <!-- 接口目录（P0·01：分组三态勾选树 + 搜索筛选，替代平铺列表；套件模式下换成成员管理） -->
      <div v-if="runKind === 'collection' && activeKind === 'set'" class="panel">
        <div class="spread">
          <strong>选择要运行的接口</strong>
          <span class="sub">按列表顺序执行，共享运行变量（脚本 <code>setRun</code> / 提取变量可跨步骤传递）。</span>
        </div>
        <CasePicker
          :apis="apis"
          :running="running"
          :selected="selected"
          :case-names="caseNames"
          :bindings="caseBindings"
          @update:selected="selected = $event"
          @open="onOpen"
          @bind="bindCase"
        />
      </div>

      <!-- 套件成员（P1·19）：按顺序依次运行，成员用各自的接口清单与断言 -->
      <div v-else-if="activeKind === 'suite'" class="panel">
        <div class="spread" style="flex-wrap: wrap; gap: 8px">
          <strong>套件成员（按顺序依次运行）</strong>
          <span class="planWrap">
            <button type="button" class="btn small" :disabled="!suiteCandidates.length" @click="suiteAddOpen = !suiteAddOpen">添加成员</button>
            <div v-if="suiteAddOpen" class="planMenu">
              <button
                v-for="s in suiteCandidates"
                :key="s.id"
                type="button"
                class="mi"
                @click="addSuiteMember(s.id)"
              >
                <span v-if="s.meta?.priority" class="prio" :class="s.meta.priority">{{ s.meta.priority }}</span>
                {{ s.name }}
                <small>{{ s.steps.length }} 步</small>
              </button>
              <div class="miSep"></div>
              <div class="row" style="padding: 2px 10px; gap: 6px">
                <select v-model="suiteGenPrio" class="field compactField" style="width: 76px" aria-label="按优先级生成">
                  <option value="P0">P0</option>
                  <option value="P1">P1</option>
                  <option value="P2">P2</option>
                </select>
                <button type="button" class="btn small" @click="genSuiteByPrio">按优先级生成</button>
              </div>
            </div>
          </span>
        </div>
        <div v-if="!suiteMembers.length" class="notice" style="margin-top: 8px">
          还没有成员。添加测试集，或按优先级一键生成；也可以先去勾选接口保存为测试集。
        </div>
        <div v-else class="tablebox" style="margin-top: 8px; max-height: 320px">
          <table>
            <thead>
              <tr><th style="width: 40px">#</th><th>成员</th><th style="width: 110px">规模</th><th style="width: 140px"></th></tr>
            </thead>
            <tbody>
              <tr v-for="(mid, mi) in suiteMembers" :key="mid">
                <td class="mute">{{ mi + 1 }}</td>
                <td>{{ suiteMemberName(mid) }}</td>
                <td class="mute">{{ suiteMemberCount(mid) }} 步</td>
                <td>
                  <button type="button" class="link" :disabled="mi === 0" @click="moveSuiteMember(mid, -1)">上移</button>
                  <button type="button" class="link" :disabled="mi === suiteMembers.length - 1" @click="moveSuiteMember(mid, 1)">下移</button>
                  <button type="button" class="link" style="color: var(--red)" @click="removeSuiteMember(mid)">移除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="sub" style="margin-top: 8px">
          套件共用环境与执行方式，成员按顺序依次运行、互不并发；结果按成员分组，合成一份报告。
        </p>
      </div>

      <!-- 场景步骤 -->
      <div v-else class="panel">
        <div class="spread">
          <button v-if="!canvasPage" class="btn" :disabled="running" @click="router.push({ path: '/test', query: { edit: 'canvas' } })">流程画布</button>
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
        <!-- 命名数据集（P1·20）：保存在本机，可分环境配置；点「管理」打开编辑器 -->
        <div class="row" style="margin-top: 8px; gap: 8px; flex-wrap: wrap">
          <span class="sub">命名数据集</span>
          <select
            class="field compactField"
            :value="selectedDsId"
            aria-label="选择数据集"
            :disabled="running"
            @change="($event.target as HTMLSelectElement).value ? applyNamedDataset(($event.target as HTMLSelectElement).value) : (selectedDsId = '')"
          >
            <option value="">不使用命名数据集</option>
            <option v-for="d in testDataStore.datasets.value" :key="d.id" :value="d.id">
              {{ d.name }} · {{ (d.byEnv && Object.keys(d.byEnv).length ? '分环境 · ' : '') + datasetRowsFor(d, project.envs[project.envIndex ?? 0]?.id).length + ' 行' }}
            </option>
          </select>
          <button type="button" class="btn small" :disabled="running" @click="openDatasetEditor(selectedDsId || undefined)">管理数据集</button>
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

      <!-- 结果区（P0·03/04：一张表既是步骤也是结果；运行结束留在本页，不再跳转页签） -->
      <template v-if="tableRows.length || running">
        <div class="panel">
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <div class="row" style="flex-wrap: wrap">
              <button
                v-if="!running && activeFailedRows().length"
                class="btn small"
                title="仅重跑失败步骤（精确到迭代 / 数据行 / 步骤）；复核后新建关联报告，保留原结果"
                @click="rerunFailed"
              >
                仅重跑失败步骤（{{ activeFailedRows().length }}）
              </button>
              <button
                v-if="!running && dataRows.length && selectedDataRows.size"
                class="btn small"
                @click="rerunSelected"
              >
                重跑选中数据行（{{ selectedDataRows.size }}）
              </button>
              <button class="btn small" :disabled="!lastReport" @click="exportJsonReport">导出 JSON</button>
              <button class="btn small" :disabled="!lastReport" @click="exportJUnit">导出 JUnit</button>
              <button class="btn small" :disabled="!lastReport" title="一行一个请求的结果表（CSV）" @click="exportCsvReport">导出 CSV</button>
              <button class="btn small" :disabled="!lastReport" title="自包含 HTML 报告，可直接发给他人" @click="exportHtmlReport">导出 HTML</button>
              <button class="btn small" :disabled="!lastReport" @click="project.view = 2">查看报告</button>
            </div>
            <span v-if="lastReport" class="sub">
              {{ lastReport.passed }} 通过 / {{ lastReport.failed }} 失败 / {{ lastReport.errors }} 错误
              <template v-if="lastReport.simulated"> / {{ lastReport.simulated }} 模拟通过</template>
              <template v-if="lastReport.notRun"> / {{ lastReport.notRun }} 未执行</template>
            </span>
          </div>
        </div>
        <StepResultTable
          :steps="planSteps"
          :rows="tableRows"
          :running="running"
          :running-total="runningTotal"
          :step-groups="stepGroups"
          @open-row="openStep"
          @rerun-row="rerunRow"
          @rerun-step="rerunStep"
        />
      </template>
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

      <!-- P1·11/12：本机运行历史（IndexedDB 最近 50 次）+ 趋势 + 两次对比 -->
      <RunHistoryView v-if="!canvasPage" :scope-key="historyScopeKey" />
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
              <button class="btn small" title="一行一个请求的结果表（CSV）" @click="exportCsvReport">导出 CSV</button>
              <button class="btn small" title="自包含 HTML 报告，可直接发给他人" @click="exportHtmlReport">导出 HTML</button>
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
        历史累计运行 {{ project.runCount }} 次；本次会话暂无详细结果，请到「测试」重新执行。
      </div>
      <div v-else class="notice">暂无运行记录，请到「测试」执行一次集合。</div>
    </template>

    <!-- 详情抽屉（P0·05）：点任意结果行查看请求 / 断言 / 脚本日志 / 响应正文 -->
    <RunDetailDrawer
      :open="!!drawerRow"
      :row="drawerRow"
      @close="drawerRow = null"
      @rerun="drawerRerun"
      @open-api="openFromReport"
    />
  </article>
  </WorkbenchDialog>
</template>
<style scoped>
.page.canvasRunner {padding:0;border:0;margin:0;max-width:none;width:100%}
.page.canvasRunner .pageHead h1{font-size:18px;overflow-wrap:anywhere}
.canvasBack { position: fixed; top: 12px; right: 14px; z-index: 10; }
/* 运行栏的运行动作在窄屏固定到底部，保证可见可点（F-03 同口径） */
@media (max-width: 760px) {
  .runnerOpen :deep(.runActions) {
    position: fixed; inset: auto 0 0; z-index: 5; background: var(--bg); border-top: 1px solid var(--line);
    display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: nowrap;
    padding: 10px 14px calc(10px + env(safe-area-inset-bottom)); width: 100%;
  }
  .runnerOpen :deep(.runActions) .btn { flex: none; width: auto; min-height: 40px; }
  .runnerOpen { padding-bottom: calc(100px + env(safe-area-inset-bottom)); }
}

/* 计划栏（P1·10/18） */
.planWrap { position: relative; display: inline-flex; }
.planMenu {
  position: absolute; top: calc(100% + 6px); left: 0; min-width: 260px; z-index: 30;
  background: var(--bg); border: 1px solid var(--edge); border-radius: 8px;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.18); padding: 6px;
  max-height: 320px; overflow: auto;
}
.planMenu .mi {
  display: flex; align-items: center; gap: 6px; width: 100%; min-height: 30px;
  padding: 0 10px; border-radius: 6px; font-size: 13px; text-align: left;
}
.planMenu .mi:hover { background: var(--hover); }
.planMenu .mi.on { background: var(--light); color: var(--accent); font-weight: 600; }
.planMenu .mi small { margin-left: auto; color: var(--faint); font-size: 11px; }
.miSep { height: 1px; background: var(--line); margin: 5px 4px; }
.metaPanel { min-width: 300px; padding: 8px 0; }
.miHead { font-size: 11px; color: var(--faint); padding: 4px 10px; font-weight: 600; }
.metaRow { display: flex; align-items: center; gap: 8px; padding: 4px 10px; font-size: 13px; color: var(--muted); }
.metaRow input { flex: 1; height: 30px; border: 1px solid var(--edge); border-radius: 7px; padding: 0 8px; font-size: 12px; }
.prio {
  display: inline-grid; place-items: center; min-width: 24px; height: 17px; padding: 0 5px;
  border-radius: 4px; font-size: 11px; font-weight: 700;
}
.prio.P0 { background: #fde9ed; color: var(--red); }
.prio.P1 { background: #fdf1e3; color: var(--amber); }
.prio.P2 { background: var(--light); color: var(--accent); }
.prio.P3 { background: var(--hover); color: var(--muted); }
.prioBtn { min-width: 38px; }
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
