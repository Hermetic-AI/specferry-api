/**
 * 自定义测试场景（本地持久化，键 specferry.scenarios.v1）。
 * 步骤用接口稳定 ID（apiId）关联，不依赖接口树下标排序；接口改名 / 移动后关联不变。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { loadLocal, mergeById, persistWatch, pickField } from '@/storage/persist'
import { useApis, useOnlineApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { getApiBase } from '@/api/http'
import { useUi } from '@/stores/ui'

import { normalizeBindings, type Binding } from '@/utils/flow'
export interface ScenarioStep {
  bindings?: Binding[]
  position?: { x: number; y: number }
  id: string
  /** 关联接口的稳定 ID */
  apiId: string
  /** 步骤备注 / 脚本提示 */
  script: string
  /** 是否启用（缺省 true） */
  enabled?: boolean
}

export interface Scenario {
  direction?: 'vertical' | 'horizontal'
  id: string
  name: string
  steps: ScenarioStep[]
  /** 步骤间隔毫秒 */
  intervalMs: number
  /** 遇错停止 */
  stopOnError: boolean
  /** 有限并发度（默认 1 = 顺序执行；1-8） */
  concurrency?: number
  /** 是否显式允许执行写操作步骤（默认不选 / 需显式开启） */
  allowWrite?: boolean
}

interface ScenariosPersisted {
  scenarios?: Scenario[]
  activeId?: string
}

function newId(prefix: string): string {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
}

function normalizeStep(raw: unknown): ScenarioStep | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as Partial<ScenarioStep>
  if (typeof o.apiId !== 'string') return null
  return {
    id: typeof o.id === 'string' && o.id ? o.id : newId('step'),
    apiId: o.apiId,
    bindings: normalizeBindings(o.bindings),
    position:
      o.position && Number.isFinite(o.position.x) && Number.isFinite(o.position.y)
        ? o.position
        : undefined,
    script: typeof o.script === 'string' ? o.script : '',
    enabled: o.enabled !== false,
  }
}

export function normalizeScenario(raw: unknown): Scenario | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as Partial<Scenario>
  if (typeof o.name !== 'string') return null
  return {
    id: typeof o.id === 'string' && o.id ? o.id : newId('sc'),
    name: o.name,
    direction: o.direction === 'horizontal' ? 'horizontal' : 'vertical',
    steps: Array.isArray(o.steps)
      ? o.steps.map(normalizeStep).filter((s): s is ScenarioStep => !!s)
      : [],
    intervalMs:
      typeof o.intervalMs === 'number' && o.intervalMs >= 0 ? Math.round(o.intervalMs) : 300,
    stopOnError: o.stopOnError !== false,
    concurrency:
      typeof o.concurrency === 'number' && o.concurrency >= 1
        ? Math.min(8, Math.round(o.concurrency))
        : 1,
    allowWrite: o.allowWrite === true,
  }
}

/** 内置默认场景：创建 → 查询 → 查询 → 删除（按名称 / 方法在当前集合中定位接口 ID） */
function buildSeedScenarios(): Scenario[] {
  let items: { id?: string; name: string; m: string }[] = []
  try {
    items = useApis().items
  } catch {
    items = []
  }
  const findId = (name: string, m: string): string =>
    items.find((x) => x.name === name && x.m === m)?.id ?? ''
  const createId = findId('创建订单', 'POST')
  const detailId = findId('获取订单详情', 'GET')
  const deleteId = findId('删除订单', 'DELETE')
  const fallbackId = items[0]?.id ?? ''
  const steps: ScenarioStep[] = [
    { id: newId('step'), apiId: createId || fallbackId, script: '创建订单', enabled: true },
    {
      id: newId('step'),
      apiId: detailId || fallbackId,
      script: '查询订单（第一次）',
      enabled: true,
    },
    {
      id: newId('step'),
      apiId: detailId || fallbackId,
      script: '查询订单（第二次）',
      enabled: true,
    },
    { id: newId('step'), apiId: deleteId || fallbackId, script: '删除订单', enabled: true },
  ]
  return [
    {
      id: newId('sc'),
      name: '订单全流程',
      steps,
      intervalMs: 300,
      stopOnError: true,
      concurrency: 1,
      allowWrite: false,
    },
  ]
}

export const useScenarios = defineStore('scenarios', () => createScenarios())

// 团队场景与执行记录按账号、项目和分支隔离，不加载本地集合的示例步骤。
export function scenarioScope() {
  const p = usePlatform()
  return p.isOnline ? JSON.stringify([getApiBase(), p.user?.userId, p.projectId, p.lineId]) : ''
}

export function useActiveScenarios() {
  const scope = scenarioScope()
  if (!scope) return useScenarios()
  return defineStore('onlineScenarios:' + scope, () => createScenarios(scope))()
}

function createScenarios(scope = '') {
  const key = scope ? 'scenarios.online.v1.' + scope : 'scenarios.v1'
  const ui = useUi()
  const saved = loadLocal<ScenariosPersisted>(key, () => ({}))
  const restored = Array.isArray(saved.scenarios)
    ? saved.scenarios.map(normalizeScenario).filter((s): s is Scenario => !!s)
    : []
  const scenarios = ref<Scenario[]>(scope || restored.length ? restored : buildSeedScenarios())
  const activeId = ref<string>(
    typeof saved.activeId === 'string' && scenarios.value.some((s) => s.id === saved.activeId)
      ? saved.activeId
      : (scenarios.value[0]?.id ?? ''),
  )

  // F-04：跨标签三路合并——不同场景的改动同时保留，同场景冲突采用另一标签版本并提示
  persistWatch(
    key,
    [scenarios, activeId],
    () => ({
      scenarios: scenarios.value,
      activeId: activeId.value,
    }),
    {
      reconcile: ({ externalRaw, baseRaw, localValue }) => {
        try {
          const external = JSON.parse(externalRaw) as ScenariosPersisted
          const local = localValue as ScenariosPersisted
          const base = baseRaw ? (JSON.parse(baseRaw) as ScenariosPersisted) : {}
          const { merged, conflicts } = mergeById(
            Array.isArray(base.scenarios) ? base.scenarios : [],
            Array.isArray(local.scenarios) ? local.scenarios : [],
            Array.isArray(external.scenarios) ? external.scenarios : [],
          )
          const activePick = pickField(base.activeId, local.activeId, external.activeId)
          const nextActive = merged.some((s) => s.id === activePick.value)
            ? (activePick.value as string)
            : (merged[0]?.id ?? '')
          scenarios.value = merged
          activeId.value = nextActive
          if (conflicts.length) {
            ui.toast('场景在另一标签页同时被修改，冲突场景已采用另一标签页版本')
          }
          return { value: { scenarios: merged, activeId: nextActive } }
        } catch {
          return { value: localValue }
        }
      },
    },
  )

  const active = computed<Scenario | null>(
    () => scenarios.value.find((s) => s.id === activeId.value) ?? scenarios.value[0] ?? null,
  )

  function byId(id: string): Scenario | undefined {
    return scenarios.value.find((s) => s.id === id)
  }
  function setActive(id: string): void {
    if (scenarios.value.some((s) => s.id === id)) activeId.value = id
  }
  /** 侧栏显式选择场景（触发测试页切到场景运行，即使重复点击同一场景） */
  const pickedTick = ref(0)
  function pickScenario(id: string): void {
    if (!scenarios.value.some((s) => s.id === id)) return
    activeId.value = id
    pickedTick.value++
  }
  function uniqueName(base: string): string {
    let name = base
    let n = 2
    while (scenarios.value.some((s) => s.name === name)) name = `${base} ${n++}`
    return name
  }

  /** 新建场景 */
  function addScenario(name = '新场景'): Scenario {
    const sc: Scenario = {
      id: newId('sc'),
      name: uniqueName(name),
      steps: [],
      intervalMs: 300,
      stopOnError: true,
      concurrency: 1,
      allowWrite: false,
    }
    scenarios.value.push(sc)
    activeId.value = sc.id
    ui.toast('已新建场景 · ' + sc.name)
    return sc
  }

  /** 复制场景（步骤生成新 ID） */
  function duplicateScenario(id: string): Scenario | null {
    const src = byId(id)
    if (!src) return null
    const clone: Scenario = {
      ...JSON.parse(JSON.stringify(src)),
      id: newId('sc'),
      name: uniqueName(src.name + ' 副本'),
      steps: src.steps.map((st) => ({
        ...st,
        id: newId('step'),
      })),
    }
    const ids = new Map(src.steps.map((st, i) => [st.id, clone.steps[i]!.id]))
    clone.steps.forEach((st) => {
      st.position = st.position ? { ...st.position } : undefined
      st.bindings = normalizeBindings(st.bindings).map((b) => ({
        ...b,
        source: ids.get(b.source) ?? '',
      }))
    })
    const idx = scenarios.value.findIndex((s) => s.id === id)
    scenarios.value.splice(idx + 1, 0, clone)
    activeId.value = clone.id
    ui.toast('已复制场景 · ' + clone.name)
    return clone
  }

  /** 重命名场景 */
  function renameScenario(id: string, name: string): boolean {
    const sc = byId(id)
    const trimmed = name.trim()
    if (!sc) return false
    if (!trimmed) {
      ui.toast('场景名称不能为空')
      return false
    }
    sc.name = trimmed
    return true
  }

  /** 删除场景 */
  function removeScenario(id: string): void {
    const i = scenarios.value.findIndex((s) => s.id === id)
    if (i < 0) return
    const [removed] = scenarios.value.splice(i, 1)
    if (activeId.value === id)
      activeId.value = scenarios.value[Math.min(i, scenarios.value.length - 1)]?.id ?? ''
    ui.toast('已删除场景「' + (removed?.name ?? '') + '」')
  }

  /** 场景排序（拖动排序；不改变接口树顺序） */
  function reorderScenarios(from: number, to: number): void {
    if (
      from === to ||
      from < 0 ||
      to < 0 ||
      from >= scenarios.value.length ||
      to >= scenarios.value.length
    )
      return
    const [moved] = scenarios.value.splice(from, 1)
    if (moved) scenarios.value.splice(to, 0, moved)
  }

  /** 场景内步骤排序 */
  function reorderSteps(scenarioId: string, from: number, to: number): void {
    const sc = byId(scenarioId)
    if (!sc) return
    if (from === to || from < 0 || to < 0 || from >= sc.steps.length || to >= sc.steps.length)
      return
    const [moved] = sc.steps.splice(from, 1)
    if (moved) sc.steps.splice(to, 0, moved)
  }

  function updateScenario(
    id: string,
    patch: Partial<Pick<Scenario, 'intervalMs' | 'stopOnError' | 'concurrency' | 'allowWrite'>>,
  ): void {
    const sc = byId(id)
    if (!sc) return
    if (patch.intervalMs !== undefined)
      sc.intervalMs = Math.max(0, Math.round(Number(patch.intervalMs) || 0))
    if (patch.stopOnError !== undefined) sc.stopOnError = patch.stopOnError
    if (patch.concurrency !== undefined)
      sc.concurrency = Math.min(8, Math.max(1, Math.round(Number(patch.concurrency) || 1)))
    if (patch.allowWrite !== undefined) sc.allowWrite = patch.allowWrite === true
  }

  /** 添加步骤（apiId 缺省取当前集合第一个接口） */
  function addStep(scenarioId: string, apiId?: string, script = ''): ScenarioStep | null {
    const sc = byId(scenarioId)
    if (!sc) return null
    const fallback = (scope ? useOnlineApis() : useApis()).items[0]?.id ?? ''
    const step: ScenarioStep = {
      id: newId('step'),
      apiId: apiId ?? fallback,
      script,
      enabled: true,
    }
    sc.steps.push(step)
    return step
  }

  function updateStep(scenarioId: string, index: number, patch: Partial<ScenarioStep>): void {
    const sc = byId(scenarioId)
    const st = sc?.steps[index]
    if (!st) return
    if (patch.apiId !== undefined) st.apiId = patch.apiId
    if (patch.script !== undefined) st.script = patch.script
    if (patch.enabled !== undefined) st.enabled = patch.enabled
  }

  function removeStep(scenarioId: string, index: number): void {
    const sc = byId(scenarioId)
    if (!sc) return
    sc.steps.splice(index, 1)
  }

  /** 使用某接口的场景（删除接口影响提示用） */
  function scenariosUsingApi(apiId: string): Scenario[] {
    return scenarios.value.filter((s) => s.steps.some((st) => st.apiId === apiId))
  }

  return {
    scenarios,
    activeId,
    active,
    byId,
    setActive,
    pickedTick,
    pickScenario,
    addScenario,
    duplicateScenario,
    renameScenario,
    removeScenario,
    reorderScenarios,
    reorderSteps,
    updateScenario,
    addStep,
    updateStep,
    removeStep,
    scenariosUsingApi,
  }
}
