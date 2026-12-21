<script setup lang="ts">
import { computed, nextTick, ref, reactive, watch } from 'vue'
import { useEventListener, useResizeObserver, onKeyStroke } from '@vueuse/core'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useActiveScenarios } from '@/stores/scenarios'
import {
  insertionIndex,
  connections,
  nodeH,
  positionOf,
  type FlowNode,
  type Point,
} from './scenarioLayout'
const props = defineProps<{
  nodes: FlowNode[]
  picked: string
  running: boolean
  inspector: boolean
  canUndo: boolean
  canRedo: boolean
  breaks: string[]
  canRun: boolean
}>()
const full = defineModel<boolean>('full', { required: true })
const emit = defineEmits<{
  choose: [id: string]
  remove: [ids: string[]]
  duplicate: [id: string]
  debug: [id: string, mode: 'single' | 'from' | 'to']
  breakpoint: [id: string]
  restore: [redo: boolean]
  insert: [index: number]
  add: [id: string, index: number, position?: Point]
  openLibrary: []
}>()
const store = useActiveScenarios()
const stage = ref<HTMLElement>()
const tool = ref('pick'),
  offset = reactive({ x: 0, y: 0 }),
  scale = ref(1)
type Drag = {
  kind: 'node' | 'link' | 'pan' | 'box'
  start: Point
  origin: Point
  node: FlowNode | null
  pointer: number
}
const drag = ref<Drag | null>(null),
  pending = ref<Point>()
const horizontal = computed(() => store.active?.direction === 'horizontal')
const selection = ref<string[]>([])
const menu = ref<{ x: number; y: number; id: string }>()
const snap = ref(true)
const arrange = ref(false)
const nodeMenu = (e: MouseEvent, id: string) => {
  const r = stage.value!.getBoundingClientRect()
  const node = (e.currentTarget as Element).closest('.wb-node')?.getBoundingClientRect()
  const top = node && e.type === 'click' ? node.bottom + 6 : e.clientY
  menu.value = {
    id,
    x: Math.max(4, Math.min(r.width - 178, e.clientX - r.left)),
    y: Math.max(4, Math.min(r.height - 294, top - r.top)),
  }
}
useEventListener(window, 'click', () => {
  menu.value = undefined
  arrange.value = false
})
const nodes = computed(() => {
  const d = drag.value,
    p = pending.value
  if (!d || d.kind !== 'node' || !p) return props.nodes
  return props.nodes.map((n) =>
    selection.value.includes(n.id)
      ? { ...n, x: n.x + p.x - d.origin.x, y: n.y + p.y - d.origin.y }
      : n,
  )
})
const capY = computed(() =>
  horizontal.value
    ? Math.min(...nodes.value.map((n) => n.x - n.w / 2 - 140), -66)
    : Math.min(0, ...nodes.value.map((n) => n.y - 67)),
)
const endY = computed(() =>
  horizontal.value
    ? Math.max(0, ...nodes.value.map((n) => n.x + n.w / 2)) + 58
    : Math.max(45, ...nodes.value.map((n) => n.y + nodeH)) + 54,
)
const wires = computed(() =>
  connections(nodes.value, props.picked, capY.value, endY.value, horizontal.value),
)
const bounds = computed(() =>
  horizontal.value
    ? {
        x1: capY.value,
        x2: endY.value + 82,
        y1: Math.min(0, ...nodes.value.map((n) => n.y)),
        y2: Math.max(nodeH, ...nodes.value.map((n) => n.y + nodeH)),
      }
    : {
        x1: Math.min(-60, ...nodes.value.map((n) => n.x - n.w / 2)),
        x2: Math.max(60, ...nodes.value.map((n) => n.x + n.w / 2)),
        y1: capY.value,
        y2: endY.value + 32,
      },
)
const miniView = computed(() => {
  const b = bounds.value
  return [b.x1 - 22, b.y1, b.x2 - b.x1 + 44, b.y2 - b.y1].join(' ')
})
function fit(auto = false) {
  if (!stage.value) return
  const { clientWidth: w, clientHeight: h } = stage.value,
    b = bounds.value
  const top = w >= 735 ? 26 : 58
  const bottom = w >= 715 ? 28 : 54
  const z = Math.min(
    (w - 48) / (b.x2 - b.x1),
    (h - top - bottom) / (b.y2 - b.y1),
    h > 880 ? 1.1 : 1,
  )
  scale.value = Math.max(
    auto ? Math.min(horizontal.value && z > 0.6 ? 0.6 : 0.68, (w - 32) / 300) : 0.08,
    Math.floor(z * 100) / 100,
  )
  offset.x = Math.round((w - (b.x2 + b.x1) * scale.value) / 2)
  if (auto && horizontal.value && (b.x2 - b.x1) * scale.value > w) {
    const chosen = nodes.value.find((n) => n.id === props.picked)
    offset.x = Math.min(
      24 - b.x1 * scale.value,
      Math.max(w - 24 - b.x2 * scale.value, w / 2 - (chosen?.x ?? b.x1) * scale.value),
    )
  }
  offset.y = Math.max(
    top - b.y1 * scale.value,
    Math.round((h + top - bottom - (b.y1 + b.y2) * scale.value) / 2),
  )
  if (auto && !horizontal.value) {
    const chosen = nodes.value.find((n) => n.id === props.picked)
    if (chosen && offset.y + (chosen.y + nodeH) * scale.value > h - bottom)
      offset.y = h - bottom - (chosen.y + nodeH) * scale.value
  }
}

function zoom(delta: number, cx?: number, cy?: number) {
  if (!stage.value) return
  const next = Math.min(2, Math.max(0.08, +(scale.value + delta).toFixed(2)))
  const w = cx ?? stage.value.clientWidth / 2,
    h = cy ?? stage.value.clientHeight / 2
  offset.x = w - ((w - offset.x) * next) / scale.value
  offset.y = h - ((h - offset.y) * next) / scale.value
  scale.value = next
}
function wheel(e: WheelEvent) {
  if (!stage.value) return
  const r = stage.value.getBoundingClientRect()
  if (e.ctrlKey || e.metaKey)
    zoom(e.deltaY < 0 ? 0.07 : -0.07, e.clientX - r.left, e.clientY - r.top)
  else {
    offset.x -= e.deltaX
    offset.y -= e.deltaY
  }
}

useResizeObserver(stage, () => fit(true))
onKeyStroke('Escape', () => {
  full.value = false
  selection.value = []
  menu.value = undefined
  arrange.value = false
  cancelDrag()
})
const steps = computed(() => store.active?.steps ?? [])
function tidy(direction?: 'vertical' | 'horizontal') {
  if (props.running) return
  if (direction && store.active) store.active.direction = direction
  for (const s of steps.value) delete s.position
  nextTick(() => fit(true))
}
watch(
  () => JSON.stringify([store.active?.id, ...steps.value.map((s) => s.id)]),
  () => {
    selection.value = []
    menu.value = undefined
    cancelDrag()
    nextTick(() => fit(true))
  },
  { immediate: true },
)
watch(
  () => horizontal.value + '|' + props.nodes.map((n) => n.lane).join(','),
  () => fit(true),
)
// 长流程保持节点可读。添加或从步骤列表选择后，将屏幕外的当前步骤带回视野。
watch(
  () => props.picked,
  async (id) => {
    if (selection.value.length && !selection.value.includes(id)) selection.value = []
    await nextTick()
    const el = stage.value,
      node = nodes.value.find((n) => n.id === id)
    if (!el || !node) return
    const x = node.x * scale.value + offset.x,
      y = node.y * scale.value + offset.y
    if (x - (node.w * scale.value) / 2 < 0 || x + (node.w * scale.value) / 2 > el.clientWidth)
      offset.x = el.clientWidth / 2 - node.x * scale.value
    if (y < 0 || y + nodeH * scale.value > el.clientHeight)
      offset.y = el.clientHeight / 2 - (node.y + nodeH / 2) * scale.value
  },
)
function point(e: MouseEvent): Point {
  const rect = stage.value!.getBoundingClientRect()
  return {
    x: (e.clientX - rect.left - offset.x) / scale.value,
    y: (e.clientY - rect.top - offset.y) / scale.value,
  }
}
function dropped(e: DragEvent) {
  if (props.running) return
  const p = point(e)
  const edge = (e.target as Element)?.closest<HTMLElement>('[data-insert]')
  const index = edge
    ? Number(edge.dataset.insert)
    : insertionIndex(nodes.value, p, horizontal.value)
  const free =
    nodes.value.length &&
    nodes.value.every((n) =>
      horizontal.value
        ? Math.abs(n.y + nodeH / 2 - p.y) > nodeH + 12
        : Math.abs(n.x - p.x) > n.w + 12,
    )
  emit(
    'add',
    e.dataTransfer?.getData('text/plain') ?? '',
    index,
    free ? positionOf({ ...p, y: p.y - nodeH / 2 }, 286) : undefined,
  )
}
function onDown(e: PointerEvent, node: FlowNode | null, link = false) {
  if (
    e.button !== 0 ||
    drag.value ||
    (!node && e.target !== stage.value && !(e.target as HTMLElement).closest('.cap'))
  )
    return
  const kind =
    tool.value === 'pan' ? 'pan' : !node ? (e.shiftKey ? 'box' : 'pan') : link ? 'link' : 'node'
  if (!node) selection.value = []
  else if (kind === 'node') {
    if (e.shiftKey || e.ctrlKey || e.metaKey) {
      selection.value = selection.value.includes(node.id)
        ? selection.value.filter((id) => id !== node.id)
        : [...selection.value, node.id]
      return
    }
    if (!selection.value.includes(node.id)) selection.value = [node.id]
  }
  if (props.running && kind === 'link') return
  drag.value = {
    kind,
    node,
    pointer: e.pointerId,
    origin: kind === 'box' ? point(e) : kind === 'pan' ? { ...offset } : { x: node!.x, y: node!.y },
    start: { x: e.clientX, y: e.clientY },
  }
  ;(e.currentTarget as HTMLElement).setPointerCapture(e.pointerId)
}
function cancelDrag() {
  drag.value = null
  pending.value = undefined
}
useEventListener(window, 'pointermove', (e: PointerEvent) => {
  const d = drag.value
  if (!d || e.pointerId !== d.pointer) return
  const x = e.clientX - d.start.x,
    y = e.clientY - d.start.y
  if (Math.hypot(x, y) < 3 && !pending.value) return
  if (d.kind === 'pan') {
    offset.x = d.origin.x + x
    offset.y = d.origin.y + y
  } else if (d.kind === 'box' || d.kind === 'link') pending.value = point(e)
  else if (!props.running) {
    const p = { x: d.origin.x + x / scale.value, y: d.origin.y + y / scale.value }
    if (snap.value && !e.altKey)
      for (const n of props.nodes) {
        if (selection.value.includes(n.id)) continue
        if (Math.abs(p.x - n.x) < 8) p.x = n.x
        if (Math.abs(p.y - n.y) < 8) p.y = n.y
      }
    pending.value = p
  }
})
const box = computed(() => {
  const a = drag.value?.origin,
    b = pending.value
  if (!a || !b || drag.value?.kind !== 'box') return undefined
  return {
    x: Math.min(a.x, b.x),
    y: Math.min(a.y, b.y),
    w: Math.abs(a.x - b.x),
    h: Math.abs(a.y - b.y),
  }
})
useEventListener(window, 'pointercancel', cancelDrag)
useEventListener(window, 'pointerup', (e: PointerEvent) => {
  const d = drag.value
  if (!d || e.pointerId !== d.pointer) return
  const node = d.node,
    position = pending.value
  const area = box.value
  const moved = nodes.value
  cancelDrag()
  if (area) {
    selection.value = props.nodes
      .filter(
        (n) =>
          n.x + n.w / 2 >= area.x &&
          n.x - n.w / 2 <= area.x + area.w &&
          n.y + nodeH >= area.y &&
          n.y <= area.y + area.h,
      )
      .map((n) => n.id)
    return
  }
  if (!node || d.kind === 'pan') return
  if (d.kind === 'link') {
    const target = document
      .elementFromPoint(e.clientX, e.clientY)
      ?.closest<HTMLElement>('[data-step]')?.dataset.step
    if (!target || node.id === target || !store.active || props.running) return
    const from = steps.value.findIndex((s) => s.id === target),
      after = steps.value.findIndex((s) => s.id === node.id)
    if (from < 0 || after < 0 || from === after + 1) return
    store.reorderSteps(store.active.id, from, from < after ? after : after + 1)
    tidy()
    emit('choose', target)
    return
  }
  const step = steps.value.find((s) => s.id === node.id)
  if (position && step && !props.running) {
    const others = props.nodes.filter((n) => !selection.value.includes(n.id))
    const to = insertionIndex(
      others,
      { x: position.x, y: position.y + nodeH / 2 },
      horizontal.value,
    )
    const from = steps.value.indexOf(step)
    const onTrack = others.some((n) =>
      horizontal.value ? Math.abs(n.y - position.y) < 45 : Math.abs(n.x - position.x) < 115,
    )
    if (selection.value.length === 1 && onTrack && from !== to && store.active) {
      store.reorderSteps(store.active.id, from, to)
      tidy()
    } else {
      const group = moved.filter((n) => selection.value.includes(n.id))
      if (
        group.some((n) =>
          others.some(
            (o) => Math.abs(n.x - o.x) < (n.w + o.w) / 2 + 8 && Math.abs(n.y - o.y) < nodeH + 8,
          ),
        )
      )
        return
      for (const n of group) {
        const item = steps.value.find((s) => s.id === n.id)
        if (item) item.position = positionOf(n, n.w)
      }
    }
  } else {
    selection.value = [node.id]
    emit('choose', node.id)
  }
})
useEventListener(window, 'keydown', (e: KeyboardEvent) => {
  if (
    props.running ||
    document.querySelector('[role="dialog"]') ||
    (e.target as HTMLElement)?.closest('input,select,textarea,[contenteditable]')
  )
    return
  const cmd = e.metaKey || e.ctrlKey,
    key = e.key.toLowerCase()
  if (cmd && (key === 'z' || key === 'y')) emit('restore', e.shiftKey || key === 'y')
  else if (cmd && key === 'd' && props.picked) emit('duplicate', props.picked)
  else if (cmd && key === 'a') selection.value = nodes.value.map((n) => n.id)
  else if (key === 'delete' && selection.value.length) emit('remove', selection.value)
  else return
  e.preventDefault()
})
function navigate(e: PointerEvent) {
  if (e.type === 'pointermove' && !e.buttons) return
  const el = e.currentTarget as SVGSVGElement
  const matrix = el.getScreenCTM()
  if (!matrix || !stage.value) return
  el.setPointerCapture(e.pointerId)
  const p = new DOMPoint(e.clientX, e.clientY).matrixTransform(matrix.inverse())
  offset.x = stage.value.clientWidth / 2 - p.x * scale.value
  offset.y = stage.value.clientHeight / 2 - p.y * scale.value
}
function insert(before?: string) {
  emit('insert', before ? steps.value.findIndex((s) => s.id === before) : steps.value.length)
}
</script>
<template>
  <section
    class="wb-stage"
    ref="stage"
    aria-label="接口编排画布"
    :class="{ horizontal, canpan: tool === 'pan', moving: !!drag }"
    :style="{
      backgroundPosition: offset.x + 'px ' + offset.y + 'px',
      backgroundSize: 20 * scale + 'px ' + 20 * scale + 'px',
    }"
    @drop.prevent="dropped($event)"
    @dragover.prevent
    @pointerdown="onDown($event, null)"
    @wheel.prevent="wheel($event)"
  >
    <div class="floatbar topleft" @pointerdown.stop>
      <button class="wb-icon" :class="{ on: tool === 'pick' }" title="选择" @click="tool = 'pick'">
        <AppIcon name="cursor" :size="18" />
      </button>
      <button class="wb-icon" :class="{ on: tool === 'pan' }" title="平移" @click="tool = 'pan'">
        <AppIcon name="hand" :size="17" />
      </button>
      <span class="sep"></span>
      <button
        class="wb-icon"
        title="撤销上一次布局调整"
        aria-label="撤销编辑"
        @click="emit('restore', false)"
        :disabled="!canUndo || running"
      >
        <AppIcon name="undo" :size="17" />
      </button>
      <button
        class="wb-icon"
        title="重做"
        @click="emit('restore', true)"
        :disabled="!canRedo || running"
      >
        <AppIcon name="redo" :size="17" />
      </button>
      <span class="sep"></span>
      <button class="wb-ghost" @click="tidy()" :disabled="running" title="自动布局">
        <AppIcon name="layout" :size="16" /><span class="wb-wide">自动布局</span>
      </button>
      <button class="wb-icon" title="布局方向与吸附" @click.stop="arrange = !arrange">
        <AppIcon name="chevron-down" />
      </button>
      <div class="wb-menu left" v-if="arrange">
        <button :disabled="running" @click="tidy('vertical')">纵向排列</button>
        <button :disabled="running" @click="tidy('horizontal')">横向排列</button>
        <button @click="snap = !snap">自动吸附 · {{ snap ? '开' : '关' }}</button>
        <small>自由拖动 · Alt 暂停吸附</small>
        <small>Shift 框选 · Delete 删除</small>
      </div>
    </div>
    <div v-if="selection.length > 1" class="floatbar batch" @pointerdown.stop>
      已选 {{ selection.length }} 步
      <button class="wb-ghost danger" :disabled="running" @click="emit('remove', selection)">
        批量删除
      </button>
    </div>
    <div
      v-if="menu"
      class="wb-menu context"
      :style="{ left: menu.x + 'px', top: menu.y + 'px' }"
      @pointerdown.stop
    >
      <button @click="emit('choose', menu.id)">配置步骤</button>
      <template v-if="canRun && !running">
        <button @click="emit('debug', menu.id, 'single')">运行此步骤</button>
        <button @click="emit('debug', menu.id, 'to')">运行到这里</button>
        <button @click="emit('debug', menu.id, 'from')">从这里运行</button>
        <button @click="emit('breakpoint', menu.id)">
          {{ breaks.includes(menu.id) ? '取消' : '设置' }}断点
        </button>
      </template>
      <hr />
      <button :disabled="running" @click="emit('duplicate', menu.id)">复制步骤</button>
      <button class="danger" :disabled="running" @click="emit('remove', [menu.id])">
        删除步骤
      </button>
    </div>
    <div class="floatbar topright" @pointerdown.stop v-if="!inspector && !full && picked">
      <button class="wb-ghost" @click="emit('choose', picked)">
        <AppIcon name="sliders-horizontal" />步骤配置
      </button>
    </div>
    <div
      v-if="nodes.length"
      class="plane"
      :style="{
        transform: 'translate(' + offset.x + 'px,' + offset.y + 'px) scale(' + scale + ')',
      }"
    >
      <svg class="wires" width="1" height="1">
        <defs>
          <marker
            :key="i"
            v-for="(color, i) in ['#94a5c1', '#5076ed', '#25a884']"
            :id="'arrow' + i"
            markerWidth="6.4"
            markerHeight="6.4"
            refX="5.6"
            refY="3.2"
            orient="auto"
          >
            <path :fill="color" d="M0 0 6.3 3.2 0 6.4 1.6 3.2Z" />
          </marker>
        </defs>
        <path
          v-for="(w, j) in wires"
          :key="j"
          class="wire"
          :class="{ hot: w.hot, pass: w.pass, live: w.live }"
          :d="w.d"
          :marker-end="'url(#arrow' + (w.pass ? 2 : w.hot ? 1 : 0) + ')'"
        ></path>
        <path
          v-if="drag?.kind === 'link' && pending && drag.node"
          class="wire hot live"
          :d="
            'M ' +
            (drag.node.x + (horizontal ? drag.node.w / 2 : 0)) +
            ' ' +
            (drag.node.y + (horizontal ? nodeH / 2 : nodeH)) +
            ' L ' +
            pending.x +
            ' ' +
            pending.y
          "
        />
      </svg>
      <div
        class="cap"
        :style="
          horizontal ? { left: capY + 'px', top: '26px' } : { left: '-41px', top: capY + 'px' }
        "
      >
        <i class="starticon"><AppIcon name="go" :size="11" /></i>开始
      </div>
      <div
        class="cap endcap"
        :style="
          horizontal ? { left: endY + 'px', top: '26px' } : { left: '-41px', top: endY + 'px' }
        "
      >
        <i class="starticon"><AppIcon name="square" :size="9" /></i>结束
      </div>
      <div
        v-if="box"
        class="box"
        :style="{
          left: box.x + 'px',
          top: box.y + 'px',
          width: box.w + 'px',
          height: box.h + 'px',
        }"
      ></div>
      <template v-for="(w, j) in wires" :key="j">
        <button
          v-if="!running && !drag"
          class="edgeplus"
          :data-insert="w.before ? nodes.findIndex((n) => n.id === w.before) : nodes.length"
          title="在此插入接口"
          :style="{ left: w.plus.x + 'px', top: w.plus.y + 'px' }"
          @pointerdown.stop
          @click="insert(w.before)"
        >
          <AppIcon name="plus" :size="15" />
        </button>
        <span
          v-if="w.label"
          class="wirelabel"
          :title="w.label"
          :class="{ branch: w.branch, fail: w.fail, hot: w.hot }"
          :style="{ left: w.x + 'px', top: w.y + 'px' }"
          ><AppIcon v-if="!w.branch" name="braces" :size="13" /><span class="trunc">{{
            w.label
          }}</span></span
        ></template
      >
      <div
        v-for="(node, i) in nodes"
        :key="node.id"
        class="wb-node"
        :class="[
          node.state,
          {
            sel:
              selection.length > 1
                ? selection.includes(node.id)
                : node.id === picked || selection.includes(node.id),
            disabledNode: node.disabled,
          },
        ]"
        :style="{
          width: node.w + 'px',
          height: nodeH + 'px',
          left: node.x - node.w / 2 + 'px',
          top: node.y + 'px',
        }"
        :aria-label="node.name"
        role="button"
        tabindex="0"
        @pointerdown.stop="onDown($event, node)"
        @keydown.enter.self="emit('choose', node.id)"
        :data-step="node.id"
        @contextmenu.prevent.stop="nodeMenu($event, node.id)"
        @dblclick="emit('choose', node.id)"
        :title="node.name + ' · 双击配置 · 右键更多操作'"
      >
        <span class="port"></span>
        <i v-if="breaks.includes(node.id)" class="pauseDot" title="执行前暂停"></i>
        <div class="nodetitle">
          <span class="nicon" :class="node.tint"><AppIcon :name="node.icon" :size="18" /></span
          ><span class="trunc grow">{{ node.name || '未命名步骤' }}</span
          ><span v-if="node.result" class="wb-timing">{{ node.result }}</span
          ><span class="stepno" v-else>{{
            node.disabled ? '停用' : String(i + 1).padStart(2, '0')
          }}</span>
          <button
            class="wb-icon"
            title="步骤操作"
            @pointerdown.stop
            @dblclick.stop
            @click.stop="nodeMenu($event, node.id)"
          >
            <AppIcon name="ellipsis" />
          </button>
        </div>
        <div class="nodepath">
          <span class="wb-verb wb-badge" :class="node.method">{{ node.method }}</span><code
            class="trunc"
            :title="node.path"
            >{{ node.path }}</code
          >
          <span v-if="node.rules.length" class="indicator" title="映射与条件"
            ><AppIcon name="braces" :size="12" />{{ node.rules.length }}</span
          >
          <span v-if="node.assertions" class="indicator" title="断言">✓ {{ node.assertions }}</span>
        </div>
        <span
          class="port out"
          title="拖到另一节点，将其排在当前步骤之后"
          @pointerdown.stop="onDown($event, node, true)"
          @dblclick.stop
        ></span>
      </div>
    </div>
    <div v-else class="emptyStage" @pointerdown.stop>
      <div class="bigcube"><AppIcon name="workflow" /></div>
      <h2>添加第一个接口</h2>
      <p>从接口库拖入或点击接口，按顺序编排调用流程。</p>
      <button class="wb-btn" @click="emit('openLibrary')"><AppIcon name="plus" />选择接口</button>
    </div>
    <div class="floatbar bottomleft" @pointerdown.stop>
      <button class="wb-icon" title="缩小" @click="zoom(-0.1)">
        <AppIcon name="minus" :size="17" /></button
      ><button class="zoomn" title="原始比例" @click="zoom(1 - scale)">
        {{ Math.round(scale * 100) }}%
      </button>
      <button class="wb-icon" title="放大" @click="zoom(0.1)">
        <AppIcon name="plus" :size="17" /></button
      ><i class="sep"></i>
      <button class="wb-icon" title="适应窗口" @click="fit()">
        <AppIcon name="scan" :size="17" />
      </button>
      <button class="wb-icon" :title="full ? '退出全屏' : '全屏画布'" @click="full = !full">
        <AppIcon :name="full ? 'minimize-2' : 'maximize-2'" :size="16" />
      </button>
    </div>
    <button
      v-if="nodes.length"
      class="minimap"
      title="拖动定位 · 双击适应窗口"
      @dblclick="fit()"
      @pointerdown.stop
    >
      <svg
        @pointerdown.stop="navigate"
        @pointermove="navigate"
        width="90"
        height="62"
        :viewBox="miniView"
      >
        <path
          v-for="(w, j) in wires"
          :key="j"
          :d="w.d"
          stroke="#9daeca"
          stroke-width="8"
          fill="none"
        ></path>
        <rect
          v-for="n in nodes"
          :key="n.id"
          :x="n.x - n.w / 2"
          :y="n.y"
          :width="n.w"
          :height="nodeH"
          rx="18"
          :fill="n.id === picked ? '#5279f1' : '#b7c6df'"
        ></rect>
        <rect
          v-if="stage"
          :x="-offset.x / scale"
          :y="-offset.y / scale"
          :width="stage.clientWidth / scale"
          :height="stage.clientHeight / scale"
          fill="#4267f411"
          stroke="#4267f4"
          vector-effect="non-scaling-stroke"
        />
      </svg>
    </button>
  </section>
</template>
<style scoped>
.wb-stage .minimap:after {
  display: none;
}
.horizontal .wirelabel {
  transform: translate(-50%, -50%);
  max-width: 125px;
}

.wb-stage .wb-node .nodetitle {
  gap: 7px;
}
.wb-stage .wb-node .wb-timing {
  white-space: nowrap;
}
.horizontal .wb-node .port {
  left: 0;
  top: 50%;
}
.horizontal .wb-node .port.out {
  left: 100%;
}
.wb-stage .context {
  position: absolute;
  bottom: auto;
  right: auto;
  width: 170px;
  min-width: 162px;
  max-height: 95%;
  overflow: auto;
  z-index: 12;
}
.wb-stage .wb-menu small {
  display: block;
  padding: 5px 10px;
  color: var(--muted);
}
.wb-stage .wb-menu.left {
  top: 42px;
  left: 0;
  min-width: 186px;
}
.wb-stage .batch {
  left: 50%;
  transform: translateX(-50%);
  bottom: 12px;
  white-space: nowrap;
  padding-left: 12px;
}
.plane .edgeplus {
  pointer-events: auto;
  opacity: 0;
  margin: -12px 0 0 -12px;
  border-radius: 50%;
  width: 24px;
  height: 24px;
  box-shadow: 0 0 0 7px var(--soft);
  background: var(--solid);
  color: white;
  display: grid;
  place-items: center;
  z-index: 3;
  transition: opacity 0.15s;
}
.edgeplus:hover,
.edgeplus:focus-visible {
  opacity: 1;
}
.box {
  background: #4169ed14;
  border: 1px dashed var(--accent);
  z-index: 5;
}
.pauseDot {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  background: var(--red);
  position: absolute;
  left: -4px;
  top: 12px;
}
.indicator {
  font-size: 11px;
  display: flex;
  gap: 3px;
  align-items: center;
  color: var(--accent);
}
.nodepath code {
  flex: 1;
}
.wb-stage .minimap svg {
  cursor: crosshair;
  touch-action: none;
}

.port.out {
  cursor: crosshair;
}
.port.out::before {
  content: '';
  position: absolute;
  inset: -7px;
}
.port.out:hover {
  background: var(--solid);
}
.disabledNode {
  opacity: 0.58;
}
.wb-node.error,
.wb-node.failed {
  border-color: var(--red);
}
.wb-node:not(.passed) .wb-timing {
  color: var(--muted);
}
.wb-node.running .wb-timing,
.wb-node.simulated .wb-timing {
  color: var(--accent);
}
.wb-node.error .wb-timing,
.wb-node.failed .wb-timing {
  color: var(--red);
}
.wirelabel {
  max-width: 150px;
}
.emptyStage {
  display: grid;
  justify-items: center;
  align-content: center;
  height: 100%;
  padding: 16px;
  gap: 12px;
  text-align: center;
}
.emptyStage p {
  color: var(--muted);
}
@media (max-width: 600px) {
  .topright .wb-ghost {
    font-size: 0;
    gap: 0;
  }
  .topleft .wb-wide {
    display: none;
  }
  .floatbar .wb-icon {
    width: 25px;
  }
}
</style>
