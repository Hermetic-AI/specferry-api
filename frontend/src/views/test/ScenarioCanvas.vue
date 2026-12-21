<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import { groups, type ApiItem } from '@/mocks/apis'
import AppIcon from '@/components/icons/AppIcon.vue'
import ScenarioSide from '@/components/layout/ScenarioSide.vue'
import WorkbenchDialog from '@/components/layout/WorkbenchDialog.vue'
import { useWorkbench } from '@/composables/useWorkbench'
import FlowStage from './FlowStage.vue'
import { useLocalStorage } from '@vueuse/core'
import { useFlowHistory } from './useFlowHistory'
import { jsonFields, type FlowTrace } from './flowTrace'
import ResponsePicker from './ResponsePicker.vue'
import { useModels } from '@/stores/models'
import FlowConsole from './FlowConsole.vue'
import {
  layoutSteps,
  displayName,
  type Endpoint,
  type Point,
  type StepFeedback,
} from './scenarioLayout'
import { responsePaths } from '@/utils/responsePaths'
import { useDataSource } from '@/stores/dataSource'
import TeamFlows from './TeamFlows.vue'
import { issue, isCondition, pathKeys, type DebugRange, type Binding } from '@/utils/flow'
import { useActiveScenarios, scenarioScope } from '@/stores/scenarios'

const props = defineProps<{
  items: ApiItem[]
  onlineGroups: string[]
  feedback: Record<string, StepFeedback>
  running: boolean
  simulated: boolean
  canRun: boolean
  traces: FlowTrace[]
  summary: string
  completed: number
  paused: string
}>()
const emit = defineEmits<{
  run: []
  stop: []
  settings: []
  history: []
  debug: [id: string, mode: DebugRange]
  resume: [single: boolean]
}>()
const store = useActiveScenarios()
const { past, future, restore } = useFlowHistory(() => store.active)
const breaks = defineModel<string[]>('breaks', { required: true })
const horizontal = computed(() => store.active?.direction === 'horizontal')
const insertion = ref<number>()
const scope = 'specferry.canvas.' + (scenarioScope() || 'local')
const favorite = useLocalStorage<string[]>(scope + '.stars', [])
const recent = useLocalStorage<string[]>(scope + '.recent', [])
const width = useLocalStorage(scope + '.width', 0)
const filter = ref('全部'),
  method = ref('')
function resize(e: PointerEvent) {
  const el = e.currentTarget as HTMLElement
  if (e.type === 'pointerdown') el.setPointerCapture(e.pointerId)
  if (el.hasPointerCapture(e.pointerId))
    width.value = Math.round(
      Math.max(
        220,
        Math.min(
          420,
          window.innerWidth * 0.32,
          e.clientX - el.parentElement!.getBoundingClientRect().left,
        ),
      ),
    )
}
function star(id: string) {
  favorite.value = favorite.value.includes(id)
    ? favorite.value.filter((v) => v !== id)
    : [...favorite.value, id]
}
function breakpoint(id: string) {
  breaks.value = breaks.value.includes(id)
    ? breaks.value.filter((k) => k !== id)
    : [...breaks.value, id]
}
watch(
  () => props.paused,
  (id) => {
    if (id) choose(id)
  },
)
function debug(id: string, mode: DebugRange) {
  choose(id)
  emit('debug', id, mode)
}
function insert(index: number) {
  insertion.value = index
  showLibrary()
}
const usage = computed(() => {
  const counts = new Map<string, number>()
  for (const step of steps.value) counts.set(step.apiId, (counts.get(step.apiId) ?? 0) + 1)
  return counts
})
const { narrow, phone, openLibrary, searchInput, menu, toggle } = useWorkbench()
const aq = ref(''),
  modal = ref(''),
  picked = ref(''),
  cfg = ref(0),
  full = ref(false)
const inspector = ref(!phone.value),
  lib = ref(!narrow.value)
const folded = ref(new Set<string>())
watch(narrow, (v) => (lib.value = !v))
watch(phone, (v) => (inspector.value = !v))
watch(openLibrary, (v) => {
  if (v) {
    showLibrary()
    openLibrary.value = false
  }
})
function showLibrary() {
  full.value = false
  lib.value = true
  if (phone.value) inspector.value = false
  nextTick(() => searchInput.value?.focus())
}
function toggleLibrary() {
  if (lib.value) lib.value = false
  else showLibrary()
}
const ds = useDataSource()
const localModels = ds.mode.value === 'online' ? undefined : useModels()
function pathsFor(source: string) {
  const id = steps.value.find((s) => s.id === source)?.apiId
  const api = props.items.find((a) => a.id === id)
  if (!api || !id) return []
  const schema = online.value
    ? responsePaths(ds.onlineObjects.value, id)
    : Object.entries(api.modelRefs?.responses ?? {})
        .filter(([code]) => code.startsWith('2'))
        .flatMap(
          ([, ref]) =>
            localModels?.models
              .find((m) => m.id === ref)
              ?.fields.map(([key]) =>
                /^[a-zA-Z_]\w*$/.test(key) ? '$.' + key : '$[' + JSON.stringify(key) + ']',
              ) ?? [],
        )
  const sample = api.examples?.find((e) => e.status >= 200 && e.status < 300)
  const live =
    [...props.traces].reverse().find((t) => t.id === source && t.response.length)?.response ?? []
  return [...new Set([...schema, ...live, ...jsonFields(sample?.body)])]
}
const fields = computed(() => {
  const result = new Map<string, string[]>()
  for (const r of current.value?.bindings ?? []) {
    if (result.has(r.source)) continue
    result.set(r.source, pathsFor(r.source))
  }
  return result
})
function acceptField(e: DragEvent, r: Binding) {
  const path = e.dataTransfer?.getData('text/flow-path')
  if (path && fields.value.get(r.source)?.includes(path)) mapField(r, path)
}
function mapField(r: Binding, path: string) {
  r.path = path
  if (isCondition(r)) return
  const key = path.split('.').at(-1) ?? ''
  if (/^(access_?token|token)$/i.test(key)) {
    r.target = 'header'
    r.key = 'Authorization'
    r.format = 'Bearer {{value}}'
  } else {
    if (r.format === 'Bearer {{value}}') r.format = ''
    if (r.target === 'header' && r.key === 'Authorization') r.target = 'query'
    if (r.target === 'query' || r.target === 'body') r.key = key
  }
}

const online = computed(() => ds.mode.value === 'online')
const steps = computed(() => store.active?.steps ?? [])
const endpoints = computed(() => {
  const map = new Map<string, Endpoint>()
  const names = online.value ? props.onlineGroups : groups
  for (const a of props.items) {
    if (!a.id) continue
    const path =
      a.docEndpoint?.path ||
      a.url.replace(/^(?:https?:\/\/[^/]+|\{\{[^}]+\}\})/i, '').split(/[?#]/)[0] ||
      '/'
    const group = [names[a.g], a.folder].filter(Boolean).join(' / ') || '未分组'
    map.set(a.id, {
      id: a.id,
      method: a.m,
      path,
      name: displayName(a.name, path, a.m),
      assertions: a.assertRules?.filter((r) => r.enabled !== false).length,
      group,
    })
  }
  return map
})
const apis = computed(() =>
  Array.from(endpoints.value.values()).filter((a) =>
    /^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)$/i.test(a.method),
  ),
)
const visibleApis = computed(() => {
  const result = new Map<string, Endpoint[]>()
  const list =
    filter.value === '最近'
      ? recent.value.map((id) => endpoints.value.get(id)).filter((v): v is Endpoint => !!v)
      : apis.value
  for (const ep of list) {
    if (method.value && ep.method !== method.value) continue
    if (filter.value === '收藏' && !favorite.value.includes(ep.id)) continue
    if (
      ![ep.name, ep.group, ep.path, ep.method]
        .join(' ')
        .toLowerCase()
        .includes(aq.value.toLowerCase())
    )
      continue
    const group = filter.value === '最近' ? '最近添加' : ep.group
    if (!result.has(group)) result.set(group, [])
    result.get(group)!.push(ep)
  }
  return Array.from(result, ([name, items]) => ({ name, items }))
})
function fold(name: string) {
  if (folded.value.has(name)) folded.value.delete(name)
  else folded.value.add(name)
}
const nodes = computed(() =>
  layoutSteps(steps.value, endpoints.value, props.feedback, horizontal.value),
)
const pickedIndex = computed(() => steps.value.findIndex((s) => s.id === picked.value))
const selected = computed(() => nodes.value[pickedIndex.value])
const current = computed(() => steps.value[pickedIndex.value])
const sources = computed(() => nodes.value.slice(0, pickedIndex.value).filter((n) => !n.disabled))
const prior = computed(() =>
  steps.value.slice(0, pickedIndex.value).filter((s) => s.enabled !== false),
)
const problem = computed(() =>
  issue(steps.value, (s) => props.items.find((a) => a.id === s.apiId)?.url),
)
const targetKeys = computed(() =>
  pathKeys(props.items.find((a) => a.id === current.value?.apiId)?.url ?? ''),
)
function locate() {
  const idx = Number(problem.value.match(/步骤 (\d+)/)?.[1]) - 1
  if (steps.value[idx]) choose(steps.value[idx].id)
}
function choose(id: string, open = true) {
  picked.value = id
  cfg.value =
    current.value?.bindings?.some(isCondition) &&
    !current.value.bindings.some((b) => !isCondition(b))
      ? 1
      : 0
  if (open) {
    full.value = false
    inspector.value = true
    if (narrow.value) lib.value = false
  }
}
watch(
  () => store.active?.id,
  () => {
    insertion.value = undefined
    choose(steps.value.find((s) => s.bindings?.length)?.id ?? steps.value[0]?.id ?? '', false)
    if (modal.value === '团队场景') modal.value = ''
  },
  { immediate: true },
)
watch(
  () => steps.value.map((s) => s.id),
  (ids) => {
    if (!ids.includes(picked.value)) choose(ids[0] ?? '', false)
  },
)
function addNode(id: string, index = insertion.value ?? steps.value.length, position?: Point) {
  if (props.running || !apis.value.some((a) => a.id === id)) return
  const sc = store.active ?? store.addScenario()
  const step = store.addStep(sc.id, id)
  if (!step) return
  recent.value = [id, ...recent.value.filter((k) => k !== id)].slice(0, 20)
  insertion.value = undefined
  if (index >= 0 && index < sc.steps.length - 1) {
    store.reorderSteps(sc.id, sc.steps.length - 1, index)
    // Keep the user's free layout. Let the inserted node take the target's
    // old slot and resolve collisions downstream in layoutSteps.
    const next = sc.steps[index + 1]
    if (!position && next?.position) position = { ...next.position }
  }
  if (position) step.position = position
  choose(step.id, !phone.value)
  if (narrow.value) lib.value = false
}
function duplicate(id = picked.value) {
  if (id !== picked.value) choose(id, false)
  const origin = current.value,
    sc = store.active
  if (!origin || !sc || props.running) return
  const step = store.addStep(sc.id, origin.apiId, origin.script)
  if (!step) return
  step.bindings = origin.bindings?.map((r) => ({ ...r }))
  step.enabled = origin.enabled
  store.reorderSteps(sc.id, sc.steps.length - 1, pickedIndex.value + 1)
  choose(step.id)
}
function delNode(ids: string[]) {
  const sc = store.active,
    index = steps.value.findIndex((s) => ids.includes(s.id))
  if (!sc || index < 0 || props.running) return
  if (
    sc.steps.some((s) => !ids.includes(s.id) && s.bindings?.some((b) => ids.includes(b.source))) &&
    !window.confirm('后续步骤仍引用此响应。删除后需要重新选择来源，确定继续？')
  )
    return
  sc.steps = sc.steps.filter((s) => !ids.includes(s.id))
  choose(sc.steps[index]?.id ?? sc.steps.at(-1)?.id ?? '', false)
}
const flowName = ref('')
function newFlow() {
  if (!flowName.value.trim()) return
  store.addScenario(flowName.value.trim())
  flowName.value = ''
  modal.value = ''
  showLibrary()
}
const ruleList = computed(
  () => current.value?.bindings?.filter((r) => isCondition(r) === !!cfg.value) ?? [],
)
function rulesCount(i: number) {
  return current.value?.bindings?.filter((r) => isCondition(r) === !!i).length ?? 0
}
function removeRule(i: number) {
  const rules = current.value?.bindings,
    b = ruleList.value[i]
  if (rules && b) rules.splice(rules.indexOf(b), 1)
}
function addBinding(condition: boolean) {
  const step = current.value,
    source = prior.value.at(-1)
  if (!step || !source) return
  const key = targetKeys.value.find(
    (k) => !step.bindings?.some((b) => b.target === 'path' && b.key === k),
  )
  const leaf = key || 'id'
  const match = pathsFor(source.id).find((p) => p.endsWith('.' + (condition ? 'status' : leaf)))
  ;(step.bindings ??= []).push({
    source: source.id,
    path: match ?? (condition ? '$.status' : '$.data.' + leaf),
    target: condition ? 'equals' : key ? 'path' : 'query',
    key: condition ? 'success' : leaf,
  })
}
</script>
<template>
  <div class="sf-workbench canvas">
    <section class="flowmain">
      <header class="flowbar spread">
        <div class="wb-row">
          <button class="wb-icon" @click="toggleLibrary" title="切换接口库">
            <AppIcon name="panel-left" :size="19" /></button
          ><span class="back muted">我的流程</span
          ><AppIcon class="way" name="chevron-right" :size="14" />
          <div class="popanchor">
            <button :disabled="running" @click.stop="toggle('flows')" title="切换流程">
              <h2>{{ store.active?.name || '选择流程' }}</h2>
              <AppIcon name="chevron-down" :size="15" />
            </button>
            <div class="wb-menu left" v-if="menu === 'flows'">
              <button
                v-for="sc in store.scenarios"
                :key="sc.id"
                :class="{ chosen: sc.id === store.active?.id }"
                @click="store.pickScenario(sc.id)"
              >
                <AppIcon name="workflow" /><span class="trunc">{{ sc.name }}</span>
              </button>
              <hr />
              <button @click="modal = '管理流程'">
                <AppIcon name="sliders-horizontal" />管理流程与步骤</button
              ><button @click="modal = '新建流程'"><AppIcon name="plus" />新建流程</button>
            </div>
          </div>
          <span class="autosave"><AppIcon name="cloud-ok" :size="17" />本机自动保存</span>
        </div>
        <div class="wb-actions">
          <button class="wb-ghost" @click="emit('history')" title="运行记录">
            <AppIcon name="history" :size="17" /><span>运行记录</span>
          </button>
          <button class="wb-ghost" @click="emit('settings')" title="运行设置">
            <AppIcon name="sliders-horizontal" :size="16" /><span>运行设置</span>
          </button>
          <span class="sep wb-wide" style="margin: 0 4px"></span>
          <button
            class="wb-btn"
            v-if="online"
            title="分享流程"
            :disabled="running"
            @click="modal = '团队场景'"
          >
            <AppIcon name="share" :size="16" /><span class="wb-wide">分享</span>
          </button>
          <button
            class="wb-btn wb-primary"
            v-if="canRun"
            @click="running ? emit('stop') : emit('run')"
            :disabled="!nodes.length && !running"
          >
            <AppIcon :name="running ? 'square' : 'go'" :size="16" />{{
              running ? '停止运行' : simulated ? '模拟运行' : '运行场景'
            }}
          </button>
        </div>
      </header>
      <div
        class="flowgrid"
        :style="width && !narrow ? { '--side': width + 'px' } : {}"
        :class="{ hidelib: !lib, hideconfig: !inspector || !selected, full: full }"
      >
        <aside class="wb-side wb-library" v-if="lib && !full">
          <div class="spread sideTitle">
            <div class="wb-title">
              <h2>接口库</h2>
              <span class="wb-count">{{ apis.length }}</span>
            </div>
            <button class="wb-icon" title="收起接口库" @click="lib = false">
              <AppIcon name="panel-left" :size="17" />
            </button>
          </div>
          <div class="wb-find wb-row">
            <label class="wb-search"
              ><AppIcon name="search" /><input
                ref="searchInput"
                aria-label="搜索接口或路径"
                v-model.trim="aq"
                placeholder="搜索接口或路径"
              /><button class="wb-icon" title="清空" v-if="aq" @click="aq = ''">
                <AppIcon name="x" /></button
              ><kbd v-else>/</kbd></label
            >
          </div>
          <div class="libfilters">
            <button
              v-for="t in ['全部', '收藏', '最近']"
              :key="t"
              :class="{ active: filter === t }"
              @click="filter = t"
            >
              {{ t }}
            </button>
            <select v-model="method" aria-label="请求方法">
              <option value="">方法</option>
              <option v-for="m in [...new Set(apis.map((a) => a.method))]" :key="m">{{ m }}</option>
            </select>
            <button
              :title="folded.size ? '展开全部' : '折叠全部'"
              :disabled="!!aq"
              @click="folded = folded.size ? new Set() : new Set(visibleApis.map((g) => g.name))"
            >
              <AppIcon :name="folded.size ? 'folder' : 'folder-open'" :size="15" />
            </button>
          </div>
          <div class="insertNotice spread" v-if="insertion != null">
            插入为第 {{ insertion + 1 }} 步<button @click="insertion = undefined">取消</button>
          </div>
          <div class="wb-tree">
            <div v-for="g in visibleApis" :key="g.name">
              <button class="wb-folder" @click="fold(g.name)">
                <AppIcon
                  :name="!folded.has(g.name) || aq ? 'chevron-down' : 'chevron-right'"
                  :size="14"
                /><AppIcon
                  :name="!folded.has(g.name) || aq ? 'folder-open' : 'folder'"
                  :size="16"
                /><span class="trunc" :title="g.name">{{ g.name }}</span
                ><small>{{ g.items.length }}</small>
              </button>
              <div v-if="!folded.has(g.name) || aq">
                <div v-for="ep in g.items" :key="ep.id" class="epRow">
                  <button
                    :disabled="running"
                    class="wb-endpoint"
                    :title="ep.method + ' ' + ep.path + ' · 拖入画布或点击添加'"
                    :draggable="!running"
                    @dragstart="$event.dataTransfer?.setData('text/plain', ep.id)"
                    @click="addNode(ep.id)"
                  >
                    <i class="grip"></i
                    ><span class="grow"
                      ><span class="trunc"
                        >{{ ep.name
                        }}<small v-if="usage.has(ep.id)" class="used"
                          >×{{ usage.get(ep.id) }}</small
                        ></span
                      >
                      <span class="linepath"
                        ><span class="wb-verb" :class="ep.method">{{ ep.method }}</span
                        ><code>{{ ep.path }}</code></span
                      ></span
                    >
                  </button>
                  <button
                    class="star"
                    :class="{ marked: favorite.includes(ep.id) }"
                    :aria-label="(favorite.includes(ep.id) ? '取消收藏' : '收藏') + ep.name"
                    @click="star(ep.id)"
                  >
                    {{ favorite.includes(ep.id) ? '★' : '☆' }}
                  </button>
                </div>
              </div>
            </div>
            <p class="wb-empty" v-if="!visibleApis.length">未找到相关接口</p>
          </div>
          <div class="sidefoot wb-row">
            <AppIcon name="grip" :size="16" />拖入画布或点击添加接口
          </div>
          <div
            v-if="!narrow"
            class="resizeLib"
            title="拖动调整宽度 · 双击重置"
            @pointerdown="resize"
            @pointermove="resize"
            @dblclick="width = 0"
          ></div>
        </aside>
        <FlowStage
          :breaks="breaks"
          :can-run="canRun"
          :can-undo="!!past.length"
          :can-redo="!!future.length"
          @breakpoint="breakpoint"
          @duplicate="duplicate"
          @restore="restore"
          @insert="insert"
          @debug="debug"
          :nodes="nodes"
          :picked="picked"
          :running="running"
          :inspector="inspector && !!selected"
          v-model:full="full"
          @choose="choose"
          @remove="delNode"
          @add="addNode"
          @open-library="showLibrary"
        />
        <aside class="wb-config" v-if="inspector && !full && selected && current && store.active">
          <div class="spread cfgHead">
            <div class="wb-title">
              <h2>步骤配置</h2>
              <label class="wb-count stepSelect"
                >{{ String(pickedIndex + 1).padStart(2, '0')
                }}<select
                  aria-label="当前步骤"
                  :value="picked"
                  @change="choose(($event.target as HTMLSelectElement).value)"
                >
                  <option v-for="(n, index) in nodes" :key="n.id" :value="n.id">
                    {{ index + 1 }} · {{ n.name }}
                  </option>
                </select></label
              >
            </div>
            <button class="wb-icon" title="关闭配置" @click="inspector = false">
              <AppIcon name="x" :size="18" />
            </button>
          </div>
          <fieldset class="cfgBody" :disabled="running" :key="picked">
            <label class="wb-label" for="stepname">步骤名称</label
            ><input
              id="stepname"
              v-model="current.script"
              :placeholder="endpoints.get(current.apiId)?.name || '失效接口'"
            />
            <div class="cfgPath wb-row">
              <span class="wb-verb" :class="selected.method">{{ selected.method }}</span><code
                class="trunc"
                :title="selected.path"
                >{{ selected.path }}</code
              >
            </div>
            <div class="wb-tabs">
              <button
                v-for="(t, i) in ['参数映射', '执行条件']"
                :key="t"
                :class="{ active: cfg === i }"
                @click="cfg = i"
              >
                {{ t }}<span class="wb-count" v-if="rulesCount(i)">{{ rulesCount(i) }}</span>
              </button>
            </div>
            <div v-for="(r, i) in ruleList" class="mapbox" :key="i">
              <div class="spread">
                <b>{{ cfg ? '条件' : '映射' }} {{ i + 1 }}</b
                ><button class="wb-icon" @click="removeRule(i)" title="移除规则">
                  <AppIcon name="trash-2" :size="14" />
                </button>
              </div>
              <label class="wb-label">上游步骤</label>
              <div class="selectwrap">
                <select v-model="r.source" aria-label="上游步骤">
                  <option v-for="n in sources" :key="n.id" :value="n.id">
                    {{ String(nodes.indexOf(n) + 1).padStart(2, '0') }}　{{ n.name }}
                  </option></select
                ><AppIcon name="chevron-down" :size="15" />
              </div>
              <label class="wb-label">响应字段</label>
              <div class="selectwrap">
                <input
                  v-model.trim="r.path"
                  class="mono blue"
                  aria-label="响应路径"
                  :list="'paths-' + i"
                  @dragover.prevent
                  @drop.prevent="acceptField($event, r)"
                  placeholder="$.data.id"
                /><datalist :id="'paths-' + i">
                  <option v-for="opt in fields.get(r.source)" :key="opt" :value="opt"></option>
                </datalist>
              </div>
              <ResponsePicker
                v-if="fields.get(r.source)?.length"
                :key="r.source"
                :paths="fields.get(r.source) ?? []"
                :selected="r.path"
                @choose="mapField(r, $event)"
              />
              <div class="maparrow"><AppIcon name="arrow-right" :size="16" /></div>
              <label class="wb-label">{{ cfg ? '判断方式' : '写入位置' }}</label>
              <div class="selectwrap">
                <select v-model="r.target" :aria-label="cfg ? '判断方式' : '写入位置'">
                  <template v-if="cfg"
                    ><option value="equals">等于时执行</option>
                    <option value="different">不等时执行</option></template
                  ><template v-else
                    ><option value="body">请求体 · JSON</option>
                    <option value="path">路径参数</option>
                    <option value="query">查询参数</option>
                    <option value="header">请求头</option></template
                  ></select
                ><AppIcon name="chevron-down" :size="15" />
              </div>
              <input
                class="mono"
                style="margin-top: 9px"
                v-model="r.key"
                :aria-label="cfg ? '比较值' : '目标字段'"
                :placeholder="cfg ? '比较值' : '目标字段'"
                :list="r.target === 'path' ? 'target-keys' : undefined"
              />
              <details v-if="!cfg" class="fieldList" :open="!!r.format || !!r.cast">
                <summary>类型转换与模板</summary>
                <select aria-label="类型转换" v-model="r.cast">
                  <option :value="undefined">保留原类型</option>
                  <option value="string">字符串</option>
                  <option value="number">数字</option>
                  <option value="boolean">布尔值</option>
                </select>
                <input aria-label="值模板" v-model="r.format" placeholder="例如 Bearer {{value}}" />
              </details>
            </div>
            <datalist id="target-keys">
              <option v-for="k in targetKeys" :key="k" :value="k"></option>
            </datalist>
            <p v-if="!sources.length" class="minimal" style="margin: 12px 0">
              当前步骤没有可用的上游响应。
            </p>
            <p v-else-if="!ruleList.length" class="minimal" style="margin: 12px 0">
              {{
                cfg ? '未设置条件，默认执行此步骤。' : '从之前的步骤提取字段，作为本次请求的参数。'
              }}
            </p>
            <button
              class="dashed wb-btn"
              v-if="sources.length"
              @click="addBinding(!!cfg)"
              :aria-label="cfg ? '添加执行条件' : '添加参数映射'"
            >
              <AppIcon name="plus" />{{ cfg ? '添加条件' : '添加映射' }}
            </button>
            <p v-if="cfg && ruleList.length" class="minimal">所有条件同时成立时执行，否则跳过。</p>

            <div class="settings">
              <div class="spread">
                <b>步骤设置</b><AppIcon name="sliders-horizontal" class="light" :size="16" />
              </div>
              <button
                class="setting spread"
                style="width: 100%"
                role="switch"
                :aria-checked="breaks.includes(picked)"
                @click="breakpoint(picked)"
                title="仅当前画布会话有效"
              >
                执行前暂停（断点）<i class="wb-switch"></i>
              </button>
              <button
                class="setting spread"
                style="width: 100%"
                role="switch"
                :aria-checked="current.enabled !== false"
                @click="current.enabled = current.enabled === false"
              >
                启用此步骤<i class="wb-switch"></i>
              </button>
            </div>
          </fieldset>
          <div class="nodeActions">
            <button class="wb-ghost" @click="duplicate()" :disabled="running">
              <AppIcon name="copy" :size="15" />复制步骤</button
            ><button class="wb-ghost danger" @click="delNode([picked])" :disabled="running">
              <AppIcon name="trash-2" :size="15" />删除步骤
            </button>
          </div>
        </aside>
      </div>
      <button class="preflight" v-if="problem" role="alert" @click="locate">
        {{ problem }}　定位步骤 →
      </button>
      <FlowConsole
        :completed="completed"
        :traces="traces"
        :running="running"
        :paused="paused"
        :summary="summary"
        :picked="picked"
        @choose="choose"
        @resume="emit('resume', $event)"
        @history="emit('history')"
      />
    </section>
  </div>
  <WorkbenchDialog v-if="modal" :title="modal" @close="modal = ''">
    <TeamFlows :invalid="!!problem" v-if="modal === '团队场景'" />
    <form v-else-if="modal === '新建流程'" class="row" @submit.prevent="newFlow">
      <input
        class="field"
        aria-label="流程名称"
        placeholder="流程名称"
        maxlength="100"
        v-model="flowName"
      />
      <button class="btn primary" :disabled="!flowName.trim()">创建流程</button>
    </form>
    <div v-else class="manageFlow">
      <ScenarioSide />
      <p class="sub">
        按步骤顺序执行。拖动步骤调整顺序，也可以从节点下方的连接点拖到目标节点，将目标排在来源后面。
      </p>
    </div>
  </WorkbenchDialog>
</template>
<style scoped>
.wb-library {
  position: relative;
}
.resizeLib {
  position: absolute;
  top: 0;
  bottom: 0;
  right: 0;
  width: 5px;
  cursor: col-resize;
  touch-action: none;
}
.resizeLib:hover {
  background: var(--soft);
}
.libfilters {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 0 14px 10px;
  flex: none;
}
.libfilters button,
.libfilters select {
  font-size: 12px;
  padding: 4px 6px;
  white-space: nowrap;
  color: var(--muted);
  background: transparent;
  border: 0;
  border-radius: 6px;
}
.libfilters select {
  margin-left: auto;
  max-width: 78px;
  min-width: 50px;
  padding: 4px 0;
}
.libfilters button.active,
.libfilters button:hover,
.insertNotice,
.fieldList summary:hover {
  background: var(--soft);
  color: var(--accent);
}
.epRow {
  position: relative;
  padding-right: 22px;
}
.epRow .star {
  position: absolute;
  right: 2px;
  top: 14px;
  font-size: 17px;
  color: var(--muted);
  opacity: 0;
}
.epRow:hover .star,
.epRow .star:focus-visible,
.epRow .star.marked {
  opacity: 1;
}
.epRow .star.marked {
  color: #c48317;
}
.used {
  padding-left: 7px;
  color: var(--accent);
  font-size: 11px;
}
.insertNotice,
.preflight {
  font-size: 12px;
  padding: 8px 16px;
}
.preflight {
  color: var(--red);
  background: var(--bg);
  border-top: 1px solid var(--line);
  text-align: left;
  overflow-wrap: anywhere;
}
.fieldList {
  margin-top: 8px;
}
.fieldList summary {
  font-size: 12px;
  color: var(--accent);
  cursor: pointer;
  padding: 4px 0;
}
.fieldList input,
.fieldList select {
  margin: 4px 0;
}
@media (pointer: coarse) {
  .epRow .star {
    opacity: 1;
  }
}

#stepname:not(:focus)::placeholder {
  color: var(--ink);
}
.cfgBody {
  border: 0;
  margin: 0;
  min-width: 0;
  min-height: 0;
  flex: 1;
}
.stepSelect {
  position: relative;
  cursor: pointer;
}
.stepSelect select {
  position: absolute;
  inset: 0;
  padding: 0;
  opacity: 0;
  height: 100%;
  cursor: pointer;
}
.stepSelect:focus-within {
  outline: 2px solid var(--accent);
}
.flowbar .popanchor,
.flowbar .popanchor > button {
  min-width: 0;
}
.flowbar .popanchor h2 {
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 26vw;
}
.flowbar .wb-menu {
  overflow: auto;
  max-width: min(300px, 70vw);
  max-height: 60vh;
}
.manageFlow :deep(.scRow .scActs) {
  display: inline-flex;
}
.manageFlow :deep(.scEditor) {
  font-size: 14px;
  padding-inline: 0;
}
.manageFlow :deep(.scStep) {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) minmax(0, 1fr);
  align-items: center;
  gap: 10px;
  padding: 12px;
  background: var(--soft);
  border: 1px solid var(--line);
  border-radius: 10px;
  margin-top: 8px;
}
.manageFlow :deep(.scStep .field) {
  margin: 0 !important;
  min-width: 0;
  font-size: 13px !important;
  height: 34px;
}
.manageFlow :deep(.scStep .grip) {
  color: var(--faint);
  font-size: 14px;
}
.manageFlow :deep(.scStep .icon:hover) {
  color: var(--red);
}
@media (max-width: 620px) {
  .manageFlow :deep(.scStep) {
    grid-template-columns: minmax(0, 1fr);
  }
}
.manageFlow {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 10px;
}
.manageFlow :deep(.projectList) {
  max-height: 200px;
  overflow: auto;
}
.manageFlow :deep(.projectTitle) {
  display: flex;
  gap: 10px;
  align-items: center;
}
@media (max-width: 760px) {
  .flowbar .popanchor h2 {
    max-width: 22vw;
  }
  .flowbar .wb-actions {
    flex: none;
  }
}
</style>
