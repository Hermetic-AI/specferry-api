<script setup lang="ts">
import { ref, computed, shallowRef, watchEffect } from 'vue'
import { VueFlow, Controls, Background, type Node } from '@xyflow/vue'
import '@xyflow/vue/style.css'
import { responsePaths } from '@/utils/responsePaths'
import { useDataSource } from '@/stores/dataSource'
import TeamFlows from './TeamFlows.vue'
import { issue, isCondition } from '@/utils/flow'
import { useActiveScenarios } from '@/stores/scenarios'
const props = defineProps<{
  feedback: Record<string, string>
  items: { id?: string; name: string; m: string }[]
}>()
const store = useActiveScenarios(),
  q = ref('')
const ds = useDataSource()
function suggestions(source: string) {
  const id = steps.value.find((s) => s.id === source)?.apiId
  return id && ds.mode.value === 'online' ? responsePaths(ds.onlineObjects.value, id) : []
}
const selected = ref('')
const steps = computed(() => store.active?.steps ?? [])
const current = computed(
  () => steps.value.find((s) => s.id === selected.value) ?? steps.value.at(-1),
)
const prior = computed(() =>
  steps.value
    .slice(
      0,
      steps.value.findIndex((s) => s.id === current.value?.id),
    )
    .filter((s) => s.enabled !== false),
)
function title(id: string) {
  const step = steps.value.find((s) => s.id === id)
  if (!step) return '来源已删除'
  return (
    steps.value.indexOf(step) +
    1 +
    ' · ' +
    (props.items.find((a) => a.id === step.apiId)?.name ?? '失效接口')
  )
}
function addBinding(condition: boolean) {
  const step = current.value,
    source = prior.value.at(-1)
  if (!step || !source) return
  ;(step.bindings ??= []).push({
    source: source.id,
    path: condition ? '$.status' : '$.data.id',
    target: condition ? 'equals' : 'path',
    key: condition ? 'success' : 'id',
  })
}
const available = computed(() =>
  props.items.filter(
    (a) =>
      a.id &&
      /^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)$/i.test(a.m) &&
      (a.name + a.m).toLowerCase().includes(q.value.toLowerCase()),
  ),
)
const nodes = shallowRef<Node[]>([])
watchEffect(() => {
  nodes.value = (store.active?.steps ?? []).map((s, i) => {
    const a = props.items.find((x) => x.id === s.apiId)
    return {
      id: s.id,
      position: s.position ? { ...s.position } : { x: 90, y: 30 + i * 105 },
      data: {
        label:
          i +
          1 +
          '. ' +
          (s.enabled ? '' : '[停用] ') +
          (a ? a.m + ' ' + a.name : '接口已删除') +
          (s.bindings?.length ? ' · ' + s.bindings.length + ' 条规则' : '') +
          (props.feedback[s.id] ? ' · ' + props.feedback[s.id] : ''),
      },
    }
  })
})
const edges = computed(() =>
  nodes.value
    .slice(1)
    .map((n, i) => ({ id: 'e' + n.id, source: nodes.value[i]!.id, target: n.id })),
)
function connect(c: { source: string; target: string }) {
  const sc = store.active
  if (!sc || c.source === c.target) return
  const from = sc.steps.findIndex((s) => s.id === c.target),
    after = sc.steps.findIndex((s) => s.id === c.source)
  if (from >= 0 && after >= 0) store.reorderSteps(sc.id, from, from < after ? after : after + 1)
}
let project: ((p: { x: number; y: number }) => { x: number; y: number }) | undefined
function add(id: string, event?: DragEvent) {
  if (!available.value.some((a) => a.id === id)) return
  const sc = store.active ?? store.addScenario()
  const step = store.addStep(sc.id, id)
  if (step) selected.value = step.id
  if (step && event && project) step.position = project({ x: event.clientX, y: event.clientY })
}
function move({ node }: { node: Node }) {
  const step = store.active?.steps.find((s) => s.id === node.id)
  if (step) step.position = { ...node.position }
}
</script>
<template>
  <p>拖入或点击接口追加步骤。连接两个节点会将目标移到来源之后。双击节点移除步骤。本机自动保存。</p>
  <TeamFlows />
  <div class="canvas">
    <aside>
      <input v-model="q" class="field" placeholder="搜索 HTTP 接口" /><button
        v-for="a in available"
        :key="a.id"
        draggable="true"
        @dragstart="$event.dataTransfer?.setData('text/plain', a.id!)"
        @click="add(a.id!)"
      >
        {{ a.m }} · {{ a.name }}
      </button>
    </aside>
    <div
      @dragover.prevent
      @drop.prevent="add($event.dataTransfer?.getData('text/plain') ?? '', $event)"
    >
      <VueFlow
        v-model:nodes="nodes"
        :edges="edges"
        :delete-key-code="null"
        @init="(instance) => (project = instance.screenToFlowPosition)"
        @node-click="({ node }) => (selected = node.id)"
        @connect="connect"
        @node-drag-stop="move"
        @node-double-click="
          ({ node }) =>
            store.active &&
            store.removeStep(
              store.active.id,
              store.active.steps.findIndex((s) => s.id === node.id),
            )
        "
      >
        <Background /><Controls
      /></VueFlow>
    </div>
  </div>
  <section v-if="current" class="config">
    <div class="row">
      <strong>步骤配置</strong>
      <select
        class="field"
        aria-label="当前步骤"
        :value="current.id"
        @change="selected = ($event.target as HTMLSelectElement).value"
      >
        <option v-for="s in steps" :key="s.id" :value="s.id">{{ title(s.id) }}</option>
      </select>
      <button class="btn" :disabled="!prior.length" @click="addBinding(false)">添加参数映射</button>
      <button class="btn" :disabled="!prior.length" @click="addBinding(true)">添加执行条件</button>
    </div>
    <p v-if="!prior.length">选择后续步骤，即可使用上游的 JSON 响应。</p>
    <p v-else>
      从上游 JSON 提取单个值。多条条件须同时成立，否则跳过此步骤。路径参数填写占位符名称，JSON
      请求体填写字段路径。
    </p>
    <div class="rule" v-for="(b, i) in current.bindings" :key="i">
      <select aria-label="上游步骤" class="field" v-model="b.source">
        <option v-for="s in prior" :key="s.id" :value="s.id">{{ title(s.id) }}</option>
      </select>
      <datalist :id="'paths-' + i">
        <option v-for="p in suggestions(b.source)" :key="p" :value="p" />
      </datalist>
      <input
        :list="'paths-' + i"
        class="field"
        aria-label="响应路径"
        v-model.trim="b.path"
        placeholder="$.data.id"
      />
      <select class="field" aria-label="映射位置" v-model="b.target">
        <option value="path">路径参数</option>
        <option value="query">查询参数</option>
        <option value="header">请求头</option>
        <option value="body">JSON 请求体</option>
        <option value="equals">等于时执行</option>
        <option value="different">不等时执行</option>
      </select>
      <input
        aria-label="目标字段或条件值"
        class="field"
        v-model="b.key"
        :placeholder="isCondition(b) ? '比较值' : '目标字段名'"
      />
      <button class="link" @click="current.bindings?.splice(i, 1)">移除</button>
    </div>
    <p class="notice" v-if="issue(steps)">{{ issue(steps) }}</p>
  </section>
</template>
<style scoped>
.config {
  padding: 14px 0;
}
.config .row {
  flex-wrap: wrap;
}
.config .row select {
  max-width: 220px;
}
.rule {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr)) auto;
  gap: 8px;
  margin: 8px 0;
}
.rule .field {
  min-width: 0;
  width: 100%;
}
@media (max-width: 900px) {
  .rule {
    grid-template-columns: 1fr 1fr;
  }
}
.canvas {
  display: grid;
  grid-template-columns: 190px 1fr;
  height: 460px;
  border: 1px solid #ccd5ed;
  border-radius: 10px;
  overflow: hidden;
}
.canvas > * {
  min-height: 0;
  min-width: 0;
}
aside {
  overflow: auto;
  padding: 8px;
  border-right: 1px solid #ccd5ed;
}
aside button {
  display: block;
  text-align: left;
  padding: 10px 4px;
  cursor: grab;
  color: inherit;
  background: none;
  border: none;
}
aside button:hover {
  color: #315fff;
}
</style>
