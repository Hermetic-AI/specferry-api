import {
  debugScope,
  type DebugRange,
  issue,
  resolveInputs,
  type Input,
} from '@/utils/flow'
import { computed, onBeforeUnmount, ref, watch, type ComputedRef, type Ref } from 'vue'
import { apiVersionOf, createExecContext, useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { requestPrivacy } from '@/vars/requestPrivacy'
import { planUnits, identityOf, targetOrigin, writes, type PlanStep, type RunUnit, type Retry } from './runPlan'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import { scenarioScope, useActiveScenarios } from '@/stores/scenarios'
import { desktopSettings } from '@/desktop/settings'
import { execModeSupport, resolveExecutor } from '@/exec'
import type { ExecKind, ExecMode, ExecutorKind } from '@/exec/types'
import { protoOf, type HttpMethod } from '@/mocks/apis'
import { getByJsonPath } from '@/vars/jsonpath'
import { caseVars, readChecks, type EndpointCase } from '@/utils/endpointChecks'
import RunConfirmDialog from '@/components/domain/RunConfirmDialog.vue'
import type { StepFeedback } from './scenarioLayout'
import type { FlowTrace } from './flowTrace'
import { traceFields } from './flowTrace'
import { isPlaceholderSecretValue } from '@/vars/mask'
import {
  classifyOutcome,
  conditionKeyOf,
  createReportId,
  createRunId,
  dataDigestOf,
  interfaceVersionOf,
  nextAttemptFor,
  planDigestOf,
  runRowIdentity,
  sensitiveValuesOfRow,
  summarizeRows,
  type DataRow,
  type RunConditions,
  type RunOutcome,
  type RunReport,
  type RunRow,
} from '@/utils/runContext'

/**
 * 集合 / 场景运行引擎（自 TestView.vue 抽出，行为不变）：
 * - preparePlan：从当前视图状态构造不可变运行计划（目标分组、条件固化、写操作校验）
 * - requestRun：弹确认框；确认时校验计划未变更后执行
 * - runPlan：有限并发执行；每次重跑生成关联报告，原报告不可变
 * - stopRun / rerun*：停止与按稳定 ID 重跑（失败步骤 / 数据行）
 * 视图通过 deps 注入视图局部状态（勾选、数据文件、运行设置），store 实例由视图传入保证同源。
 */

export const MODE_LABEL: Record<ExecMode, string> = {
  browser: '浏览器直连',
  proxy: '开发代理',
  sim: '模拟执行',
  agent: '本地 Agent',
}

export const OUTCOME_LABEL: Record<RunOutcome, string> = {
  passed: '通过',
  failed: '失败',
  error: '错误',
  skipped: '跳过',
  cancelled: '已取消',
  notRun: '未执行',
  simulated: '模拟通过',
}

/** 接口方法 → 执行引擎协议种类（D03 统一支持表校验用） */
export function kindOfMethod(m: string): ExecKind {
  const p = protoOf(m as HttpMethod)
  return p === 'HTTP' ? 'http' : (p.toLowerCase() as ExecKind)
}

export interface RunnerDeps {
  apis: ReturnType<typeof useApis> | ReturnType<typeof useOnlineApis>
  project: ReturnType<typeof useProject>
  ui: ReturnType<typeof useUi>
  source: ReturnType<typeof useDataSource>
  scenarios: ReturnType<typeof useActiveScenarios>
  /** 在线项目作用域（scenarioScope()），本地为 '' */
  scope: string | null
  /** 流程画布页（/canvas）：运行时同步轨迹与断点反馈 */
  /** 流程画布模式（/test?edit=canvas 或 /canvas）；路由查询可变，取函数（P1·13） */
  canvasPage: () => boolean
  runKind: Ref<'collection' | 'scenario'>
  planSteps: ComputedRef<PlanStep[]>
  iterCount: ComputedRef<number>
  concurrency: Ref<number>
  assertStop: Ref<boolean>
  allowWriteOps: Ref<boolean>
  dataError: Ref<string>
  dataFileName: Ref<string>
  dataRows: Ref<DataRow[]>
  dataHeaders: Ref<string[]>
  selectedDataRows: Ref<Set<number>>
  currentDataDigest: ComputedRef<string>
  dataCount: ComputedRef<number>
  breaks: Ref<string[]>
  /** 详情抽屉是否保留响应正文（已脱敏；请求很多时可关闭以省内存） */
  keepBodies: Ref<boolean>
  /** 失败自动重试次数（0-3；仅只读请求的网络 / 状态错误，写操作不重试，P1·15） */
  retry: Ref<number>
  /** 运行结束后是否保留脚本改写的环境变量（默认丢弃本次改动，P1·17） */
  keepVars: Ref<boolean>
  /** 步骤用例绑定（P1·21）：apiId → 用例名；接口详情「测试用例」里保存的用例 */
  caseBindings?: Ref<Record<string, string>>
  /** 运行开始时的视图回调（如解除「已清除记录」状态） */
  onRunStart: () => void
  /** 运行开始前的异步准备（P1·22：「从空 Cookie 开始」时清空本地 Cookie 容器） */
  beforeRun?: () => Promise<void> | void
  /** 画布页打开运行设置（runBlockReason 阻止时） */
  onOpenRunner: () => void
  /** 画布页请求运行时先关闭运行设置弹层 */
  onRequestRun: () => void
  /** 运行结束回调（画布页关闭运行设置弹层；测试页留在结果表不跳页签，P0·04） */
  onRunFinished?: () => void
  /** 运行结束上报本机运行历史（P1·11；参数为刚生成的报告） */
  onRunHistory?: (rep: RunReport) => void
}

/** 计划构造期间的运行时回调：冻结版本号（条件固化）与画布打开运行设置 */
export interface PlanCtx {
  frozenVersion: () => string
  onOpenRunner: () => void
}

export type RunPlan = NonNullable<ReturnType<typeof preparePlanImpl>>

function selectedRowKey(deps: RunnerDeps) {
  return JSON.stringify(deps.dataRows.value.filter((_, i) => deps.selectedDataRows.value.has(i)).map(r => r.id))
}

function currentSource(deps: RunnerDeps) {
  return deps.scope
    ? JSON.stringify([scenarioScope(), deps.source.onlineContextKey.value, deps.source.onlineRev.value, deps.source.onlineRootHash.value])
    : JSON.stringify([scenarioScope(), deps.source.mode.value, deps.source.workspaceRoot.value, deps.source.workspaceActiveCollectionId.value])
}

/** D03：测试入口统一校验「执行模式 × 协议」支持表（与下拉 / 单请求 / 批量共用） */
export function protocolIssues(deps: RunnerDeps, plan: PlanStep[], mode = deps.apis.execMode) {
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

function validateFlow(deps: RunnerDeps, plan: PlanStep[]) {
  const ids = new Set(plan.map(s => s.key))
  const steps = deps.scenarios.active?.steps ?? []
  return issue(steps.map(s => ids.has(s.id) ? s : { ...s, enabled: false }), s => deps.apis.items.find(a => a.id === s.apiId)?.url)
}

function runBlockReason(deps: RunnerDeps, plan: PlanStep[]): string | null {
  const unsupported = protocolIssues(deps, plan)
  const writeSteps = plan.filter(writes)
  if (deps.canvasPage() && plan.some(s => deps.breaks.value.includes(s.key)) && Number(deps.concurrency.value) > 1)
    return '使用断点时请将并发度设为 1'
  if (deps.runKind.value === 'scenario') {
    const problem = validateFlow(deps, plan)
    if (problem) return problem
  }
  if (unsupported.length) {
    const first = unsupported[0]!
    const more = unsupported.length > 1 ? ` 等 ${unsupported.length} 个步骤` : ''
    return `步骤「${first.name}」（${first.method}）${more}：${first.reason}`
  }
  if (writeSteps.length && !deps.allowWriteOps.value) {
    return '计划包含 ' + writeSteps.length + ' 个写操作（' + writeSteps.map(s => s.wireMethod + ' ' + s.name).join('、') +
      '）：请先勾选「允许执行写操作」后再运行'
  }
  return null
}

function confirmNotes(deps: RunnerDeps, plan: PlanStep[], partial: boolean) {
  const notes: string[] = []
  if (deps.apis.execMode !== 'sim') notes.push('批量 HTTP 和 SSE 每步只发送一次，不自动跟随跳转或重试认证。')
  if (partial) notes.push('局部调试将按原顺序运行下列步骤，包括必需的上游映射和条件来源。')
  if (plan.some(s => deps.breaks.value.includes(s.key))) notes.push('已设置断点，到达对应步骤前将暂停。')
  if (plan.some(s => s.bindings?.length)) notes.push('本场景使用上游响应传参或条件判断，实际发送数量及参数按运行结果确定。')
  const missing = plan.filter((s) => s.idx < 0).length
  if (missing) notes.push(`${missing} 个步骤关联的接口已删除，将跳过并标记`)
  if (deps.dataRows.value.length)
    notes.push(`数据文件「${deps.dataFileName.value || '本地数据'}」共 ${deps.dataRows.value.length} 行，迭代 ${deps.iterCount.value} 次`)
  else if (deps.iterCount.value > 1) notes.push(`无数据文件，重复迭代 ${deps.iterCount.value} 次（每次独立运行变量）`)
  if (deps.apis.execMode === 'sim')
    notes.push('当前为模拟执行：零真实网络流量，结果标注为模拟通过，不记为真实通过')
  return notes
}

/** 运行前构造不可变计划：目标分组、条件固化、写操作校验；返回 null 表示被阻止（已 toast） */
export function preparePlanImpl(deps: RunnerDeps, ctx: PlanCtx, ids?: Set<string>, retry?: Retry) {
  const parent = retry?.parent
  const isScenario = deps.runKind.value === 'scenario'
  const sc = isScenario ? deps.scenarios.active : null
  const range = parent?.debugStepIds ? new Set(parent.debugStepIds) : ids
  const fullPlan = deps.planSteps.value.filter(s => !range || range.has(s.key))
  const iters = deps.iterCount.value
  const planDigest = planDigestOf(fullPlan, iters)
  if (parent) {
    if (parent.scenarioId !== sc?.id || !parent.stepIds ||
        parent.iterations !== iters || parent.stepIds.length !== fullPlan.length ||
        fullPlan.some(s => !parent.stepIds?.includes(s.key) || s.idx < 0 ||
          !Object.hasOwn(parent.apiVersions, s.apiId)) ||
        (parent.debugStepIds && parent.planDigest !== planDigest)) {
      deps.ui.toast('原步骤或迭代已变化，请重新选择运行范围')
      return
    }
    if (retry?.failed && fullPlan.some(s => s.bindings?.length)) {
      deps.ui.toast('有上下游依赖，请运行完整场景以重新获取参数')
      return
    }
  }
  if (fullPlan.some(s => !s.apiId || !s.key) || new Set(fullPlan.map(s => s.key)).size !== fullPlan.length) {
    deps.ui.toast('缺少唯一的步骤或接口标识，请重新选择')
    return
  }
  if (!fullPlan.length) {
    deps.ui.toast(isScenario ? '当前场景没有启用的步骤' : '请先勾选要运行的接口')
    return
  }
  if (deps.dataError.value || !deps.dataCount.value) {
    deps.ui.toast(deps.dataError.value || '请至少选择一行数据或清除数据文件')
    return
  }
  const envIdx = deps.project.envIndex ?? 0
  const envId = deps.project.envs[envIdx]?.id ?? ''
  const dataList = deps.dataRows.value.map(r => ({ id: r.id, values: { ...r.values } }))
  const selection = planUnits(fullPlan, dataList, deps.selectedDataRows.value, iters, (step, vars) => ({
    url: deps.apis.buildUrlAt(step.idx, vars, envIdx),
    fixed: /^[a-z]+:\/\//i.test(deps.apis.items[step.idx]?.url ?? ''),
  }), retry)
  if (!selection) {
    deps.ui.toast('原数据行或步骤已不存在，请重新选择')
    return
  }
  const activeSet = new Set(selection.units.flatMap(u => u.steps))
  const planned = fullPlan.filter(s => activeSet.has(s))
  const block = runBlockReason(deps, planned)
  if (block) {
    if (deps.canvasPage() && !validateFlow(deps, planned)) ctx.onOpenRunner()
    deps.ui.toast(block)
    return
  }
  const apiVersions = Object.fromEntries(fullPlan.map(s => [s.apiId, apiVersionOf(deps.apis.items[s.idx])]))
  const projectName = deps.scope ? deps.source.contextLabel.value :
    [deps.source.workspaceName.value || '本地集合', deps.apis.collection.name].filter(Boolean).join(' / ')
  const revision = deps.scope ? deps.source.onlineRev.value : undefined
  const contextKey = currentSource(deps)
  const envName = deps.project.envs[deps.project.envIndex ?? 0]?.name ?? '未选择'
  const mode = deps.apis.execMode
  const notes = confirmNotes(deps, planned, !!range)
  const rowIds = new Set(selection.rowIds)
  if (planned.some(s => s.bindings?.length || deps.apis.items[s.idx]?.pre))
    notes.push('上游变量和脚本参数待解析。若实际主机或方法变化，将阻止发送并要求重新核对。')
  if (selection.rowIds.length) {
    const rows = dataList.flatMap((row, i) => rowIds.has(row.id) ? [i + 1] : [])
    notes.push('本次数据行：' + rows.join('、'))
  }
  const summary = [projectName, '变量环境 ' + envName, ...selection.groups.map(g =>
    '实际目标 ' + g.origin + ' · ' + g.methods.join(' / ') + ' × ' + g.total)].join('；')
  return {
    ...selection, planned, fullPlan, parent, range, envIdx, envId, envName, iters,
    dataDigest: dataDigestOf(deps.dataHeaders.value, dataList.filter(r => rowIds.has(r.id))),
    apiVersions, contextKey, revision, projectName, mode, summary, notes, planDigest,
    baseUrl: targetOrigin(deps.project.envVar('baseUrl') || '') || '未配置基址',
    scenarioName: sc?.name, scenarioId: sc?.id, intervalMs: Math.max(0, sc?.intervalMs ?? 0),
    stopOnError: !!sc && sc.stopOnError !== false,
    assertStopNow: deps.assertStop.value, allowWrite: deps.allowWriteOps.value,
    workers: Math.min(8, Math.max(1, Math.floor(Number(deps.concurrency.value)) || 1)),
    breakAt: new Set(deps.breaks.value), dataList, headersSnapshot: [...deps.dataHeaders.value],
    frozenVersion: ctx.frozenVersion(), dataVersion: deps.currentDataDigest.value, selection: selectedRowKey(deps),
  }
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

/** 按快照还原本地环境变量：改写的键回旧值，新增的键移除（P1·17 默认丢弃语义） */
function restoreEnvSnapshot(
  project: RunnerDeps['project'],
  snap: Array<{ id: string; vars: Array<Record<string, unknown>> }>,
): void {
  for (const s of snap) {
    const env = project.envs.find((e) => e.id === s.id)
    if (!env) continue
    const before = new Map(s.vars.map((v) => [String(v.key), v]))
    const vars = env.vars ?? []
    const kept = vars
      .filter((v) => before.has(v.key))
      .map((v) => Object.assign(v, before.get(v.key)))
    for (const [k, v] of before) {
      if (!vars.some((row) => row.key === k)) kept.push(v as never)
    }
    env.vars = kept as typeof env.vars
  }
}

export function useCollectionRunner(deps: RunnerDeps) {
  const running = ref(false)
  const runningTotal = ref(0)
  const runningContext = ref<{ modeLabel: string; envName: string }>()
  const stopRequested = ref(false)
  /** 运行中实时进度行（仅 UI 进度展示；最终结果以报告为准） */
  const liveRows = ref<RunRow[]>([])
  const feedback = ref<Record<string, StepFeedback>>({})
  const traces = ref<FlowTrace[]>([])
  const runSummary = ref('')
  const breaks = deps.breaks
  const paused = ref('')
  let releasePause: ((step: boolean) => void) | undefined
  function resume(step: boolean) { releasePause?.(step) }
  function waitForResume(id: string, signal: AbortSignal) {
    return new Promise<boolean>((resolve) => {
      const abort = () => finish(false)
      function finish(single: boolean) {
        signal.removeEventListener('abort', abort)
        paused.value = ''
        releasePause = undefined
        resolve(single)
      }
      paused.value = id
      releasePause = finish
      if (signal.aborted) abort()
      else signal.addEventListener('abort', abort, { once: true })
    })
  }
  watch(() => deps.scenarios.active?.id, () => {
    feedback.value = {}
    traces.value = []
    breaks.value = []
    liveRows.value = []
    runSummary.value = ''
  })
  let controller: AbortController | null = null
  onBeforeUnmount(() => {
    controller?.abort()
    deps.apis.clearRunAuthOverride() // 运行级临时认证不跨页面残留
  })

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

  // 版本只在本页面有效，重载后无法确认等价，保守地创建关联报告。密钥不参与可导出的摘要。
  let configVersion = createRunId()
  watch([() => deps.project.envs, () => deps.project.globalVars, () => deps.apis.collection,
    () => deps.apis.runVars, () => desktopSettings], () => { configVersion = createRunId() },
    { deep: true, flush: 'sync' })

  /** 密钥值列表（环境 + 集合变量中标记 secret 的值，URL 摘要脱敏用） */
  const secretValues = computed<string[]>(() => {
    const out: string[] = []
    const push = (v: { value: string; secret?: boolean; type?: string }): void => {
      if ((v.secret === true || v.type === 'secret') && v.value && !isPlaceholderSecretValue(v.value)) {
        out.push(v.value)
      }
    }
    deps.project.globalVars.forEach(push)
    for (const e of deps.project.envs) e.vars.forEach(push)
    for (const v of deps.apis.collection.variables) push(v)
    return out
  })

  function debugRun(id: string, mode: DebugRange) {
    requestRun(debugScope(deps.scenarios.active?.steps ?? [], id, mode))
  }

  function requestRun(ids?: Set<string>, retry?: Retry): void {
    if (running.value || !deps.project.guard('runtest')) return
    if (deps.scope !== scenarioScope() || (deps.scope && !deps.source.onlineSnapshot.value)) {
      deps.ui.toast('项目已切换或尚未加载，请重新打开运行设置')
      return
    }
    const plan = preparePlanImpl(deps, { frozenVersion: () => configVersion, onOpenRunner: deps.onOpenRunner }, ids, retry)
    if (!plan) return
    if (deps.canvasPage()) deps.onRequestRun()
    deps.ui.openModal({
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
          if (running.value || !deps.project.guard('runtest')) return
          if (plan.contextKey !== currentSource(deps) || plan.frozenVersion !== configVersion ||
              plan.allowWrite !== deps.allowWriteOps.value || plan.iters !== deps.iterCount.value ||
              plan.dataVersion !== deps.currentDataDigest.value || plan.selection !== selectedRowKey(deps) ||
              plan.planDigest !== planDigestOf(deps.planSteps.value.filter(s => !plan.range || plan.range.has(s.key)), plan.iters) ||
              plan.envIdx !== (deps.project.envIndex ?? 0) || plan.scenarioId !== (deps.runKind.value === 'scenario' ? deps.scenarios.active?.id : undefined) ||
              plan.fullPlan.some(s => apiVersionOf(deps.apis.items[s.idx]) !== plan.apiVersions[s.apiId]) ||
              (mode !== plan.mode && mode !== 'sim') || protocolIssues(deps, plan.planned, mode).length) {
            deps.ui.toast('运行计划已变更或不支持该模式，请重新确认')
            return
          }
          void runPlan({ ...plan, mode })
        },
      },
    })
  }

  /** 只消费已确认范围。每次重跑生成关联报告，原报告不可变。 */
  async function runPlan(plan: RunPlan): Promise<void> {
    const { fullPlan, parent, range, mode: snapMode, envIdx, envName, envId, iters, workers,
      dataList, headersSnapshot, scenarioId, scenarioName, intervalMs, stopOnError,
      assertStopNow, breakAt, apiVersions, planDigest, frozenVersion, units: activeUnits } = plan
    deps.onRunStart()
    if (deps.beforeRun) await deps.beforeRun()
    running.value = true
    runningTotal.value = plan.total
    stopRequested.value = false
    liveRows.value = []
    feedback.value = {}
    traces.value = []
    runSummary.value = ''
    let singleStep = false
    const details = new WeakMap<RunUnit, ReturnType<typeof traceFields>>()
    const modeLabel = MODE_LABEL[snapMode]
    runningContext.value = { modeLabel, envName }
    if (scenarioId) {
      deps.scenarios.updateScenario(scenarioId, { concurrency: workers, allowWrite: plan.allowWrite })
    }
    const startedAt = new Date().toISOString()
    controller = new AbortController()
    const signal = controller.signal
    // 环境变量快照（P1·17 变量保留）：默认丢弃本次运行中脚本 setEnv / 提取对环境变量的改写
    const envSnapshot = deps.project.envs.map((e) => ({
      id: e.id,
      vars: (e.vars ?? []).map((v) => ({ ...v })),
    }))
    const retryN = Math.max(0, Math.min(3, Math.floor(Number(deps.retry.value) || 0)))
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

    const results = new WeakMap<RunUnit, Map<string, unknown>>()
    const sources = new Set(fullPlan.flatMap(s => s.bindings?.map(b => b.source) ?? []))
    const runStep = async (unit: RunUnit, step: PlanStep, prevRow?: RunRow): Promise<RunRow> => {
      const identityKey = identityOf(unit.iteration, unit.dataRowId, step)
      const prev = prevRow ?? prevByIdentity.get(identityKey)
      const attempt = prevRow
        ? prevRow.attempt + 1
        : prev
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
      const x = deps.apis.items[step.idx]
      const changed = () => currentSource(deps) !== plan.contextKey || (deps.project.envs[envIdx]?.id ?? '') !== envId ||
        deps.apis.items[step.idx]?.id !== step.apiId || apiVersionOf(deps.apis.items[step.idx]) !== apiVersions[step.apiId]
      if (!x || changed()) return makeBaseRow(unit, step, attempt, {
        notSent: true, preFailed: true, error: '项目、环境或接口已变化，请重新确认',
      })
      const outputs = results.get(unit) ?? new Map<string, unknown>()
      results.set(unit, outputs)
      let flowInputs: Input[]
      const rawInputs: string[] = []
      try {
        const inputs = resolveInputs(step.bindings ?? [], outputs, rawInputs)
        if (!inputs) return makeBaseRow(unit, step, attempt, { outcome: 'skipped', skipped: true, notSent: true, statusText: '条件不满足' })
        flowInputs = inputs
      } catch (e) {
        return makeBaseRow(unit, step, attempt, { notSent: true, preFailed: true, statusText: '取值失败', error: (e as Error).message })
      }
      const kind = kindOfMethod(step.method)
      const dataRow = dataList.length ? dataList[unit.drIndex] : undefined
      const scopedSecrets = deps.apis.secretValuesAt(step.idx, unit.sharedRun, envIdx)
      const rowSecrets = dataRow
        ? [...secretValues.value, ...scopedSecrets, ...sensitiveValuesOfRow(headersSnapshot, dataRow.values)]
        : [...secretValues.value, ...scopedSecrets]
      // sim 模式：snapMode === 'sim' 由 runOnce → execute 在协议分支前短路到模拟器，零网络 / IPC
      rowSecrets.push(...rawInputs, ...flowInputs.map(input => String(input.value)))
      // 用例绑定（P1·21）：该步骤指定了接口用例时，用例变量并入本行运行变量（覆盖同名变量）
      const caseName = deps.caseBindings?.value?.[step.apiId]
      let bound: EndpointCase | undefined
      if (caseName && x) {
        bound = readChecks(deps.apis.checksKey(x)).cases.find((c) => c.name === caseName)
        if (bound) {
          for (const [k, v] of Object.entries(caseVars(bound.variables))) unit.sharedRun[k] = v
        }
      }
      const outcomeRes = await deps.apis.runOnce(step.idx, {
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
      // 响应正文仅运行期间留存（脱敏 + 截断），详情抽屉查看；不进持久化 / 导出
      const bodyText = r.body ?? ''
      const keepBody = !!deps.keepBodies.value && !!r.body && !r.bodyTruncated
      const responseBody = keepBody ? mask(bodyText.slice(0, 20000)) : undefined
      const responseBodyTruncated = keepBody && bodyText.length > 20000
      if (deps.canvasPage()) details.set(unit, traceFields(outcomeRes.request?.body, r.body, flowInputs, unit.sharedRun))
      let assertions = outcomeRes.assertions ?? []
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
      // 用例检查（P1·21）：期望状态码 + 包含文本计入断言；检查不通过把「通过」降级为「失败」
      let finalOutcome = outcomeKind
      if (bound) {
        const checks: Array<{ name: string; pass: boolean; detail?: string; source: 'rule' }> = []
        if (bound.status) {
          const st = r.status ?? 0
          checks.push({
            name: `[用例] 状态码为 ${bound.status}`,
            pass: st === bound.status,
            detail: st === bound.status ? String(st) : `期望 ${bound.status}，实际 ${st || '无响应'}`,
            source: 'rule',
          })
        }
        const contains = (bound.contains || '').trim()
        if (contains) {
          const hit = bodyText.includes(contains)
          checks.push({ name: `[用例] 包含「${contains}」`, pass: hit, detail: hit ? '已包含' : '响应中未找到该文本', source: 'rule' })
        }
        if (checks.some((c) => !c.pass) && finalOutcome === 'passed') finalOutcome = 'failed'
        assertions = [...assertions, ...checks]
      }
      const pass = finalOutcome === 'passed'
      if (sources.has(step.key) && (pass || finalOutcome === 'simulated') && r.body && !r.bodyTruncated) {
        try { outputs.set(step.key, JSON.parse(r.body)) } catch { /* Missing output blocks dependent requests. */ }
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
        maskedUrl: flowInputs.some(b => b.target === 'query' || b.target === 'path') ? '[已隐藏流程参数]' : mask(outcomeRes.maskedUrl ?? deps.apis.maskRequestUrl(sent || x?.url || '', step.idx, unit.sharedRun, envIdx)),
        apiVersion: apiVersions[step.apiId],
        iteration: unit.iteration,
        dataRowId: unit.dataRowId,
        dataDigest: unit.dataDigest ?? dataDigestNow,
        startedAt: rowStartedAt,
      })
      const builtRow = makeBaseRow(unit, step, attempt, {
        url: execCtx.maskedUrl,
        outcome: finalOutcome,
        pass,
        notSent,
        preFailed,
        skipped: false,
        status: r.status ?? 0,
        statusText: mask(statusText),
        elapsed: Math.round(r.timing?.total ?? 0),
        assertions: assertions.map(a => ({ ...a, name: mask(a.name), detail: a.detail && mask(a.detail) })),
        scriptError: outcomeRes.scriptError && mask(outcomeRes.scriptError),
        logs: (outcomeRes.logs ?? []).map(mask),
        responseBody,
        responseBodyTruncated: responseBodyTruncated || undefined,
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
      // 认证步骤需要未脱敏的响应体来提取 token（token 是响应值，不在脱敏列表）
      if (r.body) rawBodies.set(builtRow, r.body)
      return builtRow
    }

    const executed = new Map<string, RunRow>()
    let haltReason = ''
    let nextUnit = 0
    const queue = activeUnits.slice()
    /** 认证步骤的原始响应体（脱敏前的行不带正文；token 是响应值不在脱敏列表里） */
    const rawBodies = new WeakMap<RunRow, string>()

    // 认证步骤（P1·16）：配置了「运行前先取 token」时，最先单独执行该接口，
    // 按路径提取字段写入各数据行的运行变量，并自动以 Bearer 注入后续请求；失败则中止本次运行
    const authCfg = deps.apis.runAuthStep
    if (authCfg) {
      const aStep = fullPlan.find((s) => s.apiId === authCfg.apiId && s.idx >= 0)
      const aUnit = aStep ? activeUnits.find((u) => u.steps.some((s) => s.key === aStep.key)) : undefined
      if (aStep && aUnit) {
        const aRow = await runStep(aUnit, aStep)
        executed.set(identityOf(aUnit.iteration, aUnit.dataRowId, aStep), aRow)
        liveRows.value.push(aRow)
        const ok = aRow.outcome === 'passed' || aRow.outcome === 'simulated'
        let token = ''
        if (ok) {
          try {
            const v = getByJsonPath(JSON.parse(rawBodies.get(aRow) ?? 'null') as unknown, authCfg.path)
            token = v === null || v === undefined ? '' : String(v)
          } catch {
            /* 响应不是 JSON 或提取失败 → 视为认证失败 */
          }
        }
        if (!token) {
          haltReason = '认证步骤失败'
        } else {
          for (const u of activeUnits) u.sharedRun[authCfg.varName] = token
          // 后续请求自动以 Bearer 注入提取到的 token（接口自带凭据的除外）
          deps.apis.setRunAuthOverride({ type: 'Bearer Token', token })
          // 从执行队列剔除认证步骤（已单独跑过），结果行保留
          for (const u of activeUnits) u.steps = u.steps.filter((s) => s.key !== aStep.key)
        }
      }
    }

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
          if (deps.canvasPage() && (singleStep || breakAt.has(step.key))) {
            feedback.value[step.key] = { outcome: 'running', label: '已暂停' }
            singleStep = await waitForResume(step.key, signal)
            if (signal.aborted || stopRequested.value) return
          }
          if (deps.canvasPage()) feedback.value[step.key] = { outcome: 'running', label: '运行中' }
          details.delete(unit)
          let row = await runStep(unit, step)
          // 失败自动重试（P1·15）：仅只读请求的 error（网络 / 状态异常），写操作不重试；报告保留尝试次数
          for (let t = 0; t < retryN && row.outcome === 'error' &&
            ['GET', 'HEAD', 'OPTIONS'].includes(step.wireMethod); t += 1) {
            row = await runStep(unit, step, row)
          }
          if (deps.canvasPage()) {
            traces.value.push({
              id: step.key, row, label: OUTCOME_LABEL[row.outcome],
              ...(details.get(unit) ?? { request: [], response: [], variables: [] }),
            })
            if (traces.value.length > 500) traces.value.shift()
          }
          if (deps.canvasPage()) feedback.value[step.key] = {
            outcome: row.outcome,
            assertions: row.assertions.length,
            label: row.outcome === 'passed' && row.status
              ? '✓ ' + row.status + ' · ' + row.elapsed + 'ms'
              : (row.status ? row.status + ' · ' : '') + OUTCOME_LABEL[row.outcome] + ' ' + row.elapsed + 'ms',
          }
          executed.set(identityKey, row)
          liveRows.value.push(row)
          const assertFailed = row.assertions.some((a) => !a.pass)
          const notPass = row.outcome !== 'passed' && row.outcome !== 'simulated'
          if (stopOnError && notPass && row.statusText !== '条件不满足' && !haltReason) {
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
    // 认证步骤失败时跳过执行池：统一收尾会把剩余行标为「未执行（认证步骤失败）」
    if (!haltReason) {
      await Promise.all(
        Array.from({ length: Math.min(workers, queue.length) }, () => worker()),
      )
    }

    running.value = false
    controller = null
    deps.project.runCount++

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
    if (deps.canvasPage()) {
      runSummary.value = [runCounts.passed + ' 通过', runCounts.failed + ' 失败', runCounts.errors + ' 错误', runCounts.skipped + ' 跳过',
        runCounts.simulated && runCounts.simulated + ' 模拟', runCounts.cancelled && runCounts.cancelled + ' 取消',
        runCounts.notRun && runCounts.notRun + ' 未执行'].filter(Boolean).join(' / ')
      for (const p of plannedIdentities) {
        const row = newRowsByIdentity.get(p.identity)!
        if (!executed.has(p.identity) && (!feedback.value[p.step.key] || feedback.value[p.step.key]?.label === '已暂停'))
          feedback.value[p.step.key] = { outcome: row.outcome, label: OUTCOME_LABEL[row.outcome] }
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
    // P1·17 变量保留：默认丢弃本次运行中脚本改写的环境变量；勾选「变量保留」时保持现状
    if (!deps.keepVars.value) restoreEnvSnapshot(deps.project, envSnapshot)
    deps.apis.clearRunAuthOverride() // 临时认证仅本次运行有效（值不落盘、不进报告）
    deps.onRunHistory?.(newReport)
    deps.onRunFinished?.()

    const failTotal = runCounts.failed + runCounts.errors
    const plain = (v: { executed: number }): string => `执行 ${v.executed} / 共 ${scopePlanned}`
    if (userStopped) {
      deps.ui.toast(
        `已停止（cancelled ${runCounts.cancelled} · 未执行 ${runCounts.notRun}）：${plain(runCounts)} / 失败 ${failTotal}`,
      )
    } else if (haltReason) {
      deps.ui.toast(
        `提前结束（${haltReason}）：${plain(runCounts)} / 未执行 ${runCounts.notRun} / 失败 ${failTotal}`,
      )
    } else if (failTotal) {
      deps.ui.toast(`运行完成：${runCounts.passed} 通过 / ${runCounts.failed} 失败 / ${runCounts.errors} 错误`)
    } else if (runCounts.simulated) {
      deps.ui.toast(`模拟执行完成：${runCounts.simulated} 项断言通过（模拟结果，不计为真实通过）`)
    } else {
      deps.ui.toast(`运行完成：${runCounts.passed} 个请求全部通过`)
    }
  }

  function stopRun(): void {
    stopRequested.value = true
    controller?.abort()
  }

  function rerunDataRows(set: Set<number>): void {
    if (running.value) return
    if (!deps.dataRows.value.length) {
      deps.ui.toast('没有数据文件，无法按行重跑')
      return
    }
    const valid = [...set].filter((i) => i >= 0 && i < deps.dataRows.value.length)
    if (!valid.length) {
      deps.ui.toast('请先选择要重跑的数据行')
      return
    }
    if (!deps.project.guard('runtest')) return
    const rowIds = new Set(valid.map(i => deps.dataRows.value[i]!.id))
    requestRun(undefined, { parent: lastReport.value ?? undefined, rowIds })
  }

  function rerunSelected(): void {
    rerunDataRows(deps.selectedDataRows.value)
  }

  function rerunRow(r: RunRow): void {
    if (!r.dataRowId || !deps.dataRows.value.some(d => d.id === r.dataRowId)) {
      deps.ui.toast('原数据行已不存在，请重新选择')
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
      deps.ui.toast('无法定位原数据行，请重新选择')
      return
    }
    requestRun(undefined, { parent: lastReport.value!, rowIds: new Set(failed.map(r => r.dataRowId!)) })
  }

  return {
    running, runningTotal, runningContext, stopRequested, liveRows,
    feedback, traces, runSummary, paused, resume, breaks,
    reports, activeReportId, lastReport, rows,
    configVersion: () => configVersion,
    debugRun, requestRun, stopRun,
    rerunDataRows, rerunSelected, rerunRow, rerunFailed, rerunFailedDataRows, activeFailedRows,
    secretValues,
  }
}
