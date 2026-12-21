<script setup lang="ts">
/**
 * 自动化测试侧栏：测试场景清单与编排。
 * 支持新建 / 复制 / 重命名 / 拖动排序 / 删除、步骤增删改与拖动排序、间隔与遇错停止设置；
 * 场景与步骤用接口稳定 ID 关联（不依赖接口树下标），本地持久化在 specferry.scenarios.v1。
 * 点击场景切换测试页为场景运行模式并切到「集合运行」页签（A07）。
 */
import { computed, nextTick, ref } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import { useApis, useOnlineApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { useActiveScenarios } from '@/stores/scenarios'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'

const route = useRoute()
const platform = usePlatform()
const apis = platform.isOnline ? useOnlineApis() : useApis()
const scenarios = useActiveScenarios()
const project = useProject()
const ui = useUi()
// 画布并入测试页（P1·13）：/test?edit=canvas 时画布导航项保持高亮
const page = computed(() => (route.name === 'test' && route.query.edit === 'canvas') ? 'canvas' : String(route.name ?? ''))

const editingId = ref<string | null>(null)
const renameDraft = ref('')
const renameInput = ref<HTMLInputElement[]>([])

function startRename(id: string, current: string): void {
  editingId.value = id
  renameDraft.value = current
  void nextTick(() => renameInput.value[0]?.focus())
}
function commitRename(id: string): void {
  if (editingId.value !== id) return
  editingId.value = null
  const sc = scenarios.byId(id)
  if (sc && renameDraft.value.trim() === sc.name) return
  scenarios.renameScenario(id, renameDraft.value)
}
function cancelRename(): void {
  editingId.value = null
}

/** 选择场景：设为当前场景、切到集合运行页签（TestView 监听 pickedTick 切到场景模式） */
function pickScenario(id: string): void {
  scenarios.pickScenario(id)
  project.view = 0
  const sc = scenarios.byId(id)
  if (sc) ui.toast(`已选择场景 · ${sc.name}（${sc.steps.length} 步）`)
}

/** 删除场景（二次确认） */
function removeScenario(id: string): void {
  const sc = scenarios.byId(id)
  if (!sc) return
  ui.openModal({
    title: '删除场景',
    component: ConfirmDialog,
    props: {
      message: `确定删除场景「${sc.name}」吗？该操作不可撤销。`,
      details: [`包含 ${sc.steps.length} 个步骤`],
      confirmText: '删除',
      danger: true,
      onConfirm: () => scenarios.removeScenario(id),
    },
  })
}

/* —— 场景拖动排序 —— */
const dragSc = ref<number | null>(null)
function onScDragStart(i: number, e: DragEvent): void {
  dragSc.value = i
  e.dataTransfer?.setData('text/plain', 'sc:' + i)
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move'
}
function onScDrop(i: number, e: DragEvent): void {
  e.preventDefault()
  if (dragSc.value === null) return
  scenarios.reorderScenarios(dragSc.value, i)
  dragSc.value = null
}

/* —— 步骤拖动排序 —— */
const dragStep = ref<{ sc: string; i: number } | null>(null)
function onStepDragStart(scId: string, i: number, e: DragEvent): void {
  dragStep.value = { sc: scId, i }
  e.dataTransfer?.setData('text/plain', `step:${i}`)
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move'
}
function onStepDrop(scId: string, to: number, e: DragEvent): void {
  e.preventDefault()
  const d = dragStep.value
  dragStep.value = null
  if (!d || d.sc !== scId) return
  scenarios.reorderSteps(scId, d.i, to)
}

function onAddStep(scId: string): void {
  const first = apis.items[0]
  scenarios.addStep(scId, first?.id, '')
  ui.toast('已添加步骤，请选择关联接口')
}
function onStepApi(scId: string, i: number, e: Event): void {
  scenarios.updateStep(scId, i, { apiId: (e.target as HTMLSelectElement).value })
}
function onStepLabel(scId: string, i: number, e: Event): void {
  scenarios.updateStep(scId, i, { script: (e.target as HTMLInputElement).value })
}
function onStepEnabled(scId: string, i: number, e: Event): void {
  scenarios.updateStep(scId, i, { enabled: (e.target as HTMLInputElement).checked })
}
function apiNameOf(id: string): string {
  const x = apis.items.find((a) => a.id === id)
  return x ? x.name : '（关联接口已删除）'
}
function onInterval(scId: string, e: Event): void {
  scenarios.updateScenario(scId, { intervalMs: Number((e.target as HTMLInputElement).value) })
}
function onStopOnError(scId: string, e: Event): void {
  scenarios.updateScenario(scId, { stopOnError: (e.target as HTMLInputElement).checked })
}
</script>

<template>
  <div class="projectTitle">
    <span><AppIcon name="flask-conical" :size="20" /></span>
    <div>
      <h2>测试场景</h2>
      <div class="sub">{{ platform.currentProject?.displayName || apis.collection.name }} · {{ scenarios.scenarios.length }} 个场景</div>
    </div>
    <i class="grow"></i>
    <button
      type="button"
      class="icon"
      title="新建场景"
      aria-label="新建场景"
      @click="scenarios.addScenario()"
    >
      <AppIcon name="plus" :size="15" />
    </button>
  </div>
  <div class="projectList">
    <div
      v-for="(s, si) in scenarios.scenarios"
      :key="s.id"
      class="scRow"
      :class="{ dragging: dragSc === si }"
      draggable="true"
      @dragstart="onScDragStart(si, $event)"
      @dragover.prevent
      @drop="onScDrop(si, $event)"
      @dragend="dragSc = null"
    >
      <input
        v-if="editingId === s.id"
        ref="renameInput"
        v-model="renameDraft"
        class="renameBox"
        :aria-label="'重命名场景 ' + s.name"
        @click.stop
        @keydown.enter.prevent="commitRename(s.id)"
        @keydown.esc.prevent="cancelRename"
        @blur="commitRename(s.id)"
      />
      <button
        v-else
        type="button"
        class="projectLinkBtn"
        :class="{ chosen: (page === 'test' || page === 'canvas') && scenarios.activeId === s.id }"
        :title="`${s.name} · ${s.steps.length} 步（点击载入场景运行）`"
        @click="pickScenario(s.id)"
        @dblclick.stop="startRename(s.id, s.name)"
      >
        <AppIcon name="workflow" :size="16" /><span class="cut">{{ s.name }}</span>
        <em>{{ s.steps.length }}</em>
        <template v-if="(page === 'test' || page === 'canvas') && scenarios.activeId === s.id">
          <AppIcon name="chevron-right" :size="14" />
        </template>
      </button>
      <span class="scActs" @click.stop>
        <button type="button" class="icon" title="重命名" @click="startRename(s.id, s.name)">
          <AppIcon name="pencil" :size="12" />
        </button>
        <button
          type="button"
          class="icon"
          title="复制场景"
          @click="scenarios.duplicateScenario(s.id)"
        >
          <AppIcon name="copy" :size="12" />
        </button>
        <button type="button" class="icon" title="删除场景" @click="removeScenario(s.id)">
          <AppIcon name="trash-2" :size="12" />
        </button>
      </span>
    </div>
    <div v-if="!scenarios.scenarios.length" class="mute" style="padding: 8px 12px; font-size: 12px">
      还没有测试场景，点击右上角 + 新建
    </div>
  </div>

  <!-- 当前场景编排 -->
  <div v-if="scenarios.active" class="scEditor">
    <div class="scEditorHead">
      <strong class="cut">{{ scenarios.active.name }}</strong>
      <label class="scOpt">
        间隔(ms)
        <input
          type="number"
          min="0"
          max="600000"
          class="field"
          style="width: 74px"
          :value="scenarios.active.intervalMs"
          @change="onInterval(scenarios.active.id, $event)"
        />
      </label>
    </div>
    <label class="scOpt" style="margin-top: 4px">
      <input
        type="checkbox"
        :checked="scenarios.active.stopOnError"
        @change="onStopOnError(scenarios.active.id, $event)"
      />遇错停止
    </label>
    <div class="scStepsHead">
      <span>步骤（拖动排序，可重复同一接口）</span>
      <button type="button" class="icon" title="添加步骤" @click="onAddStep(scenarios.active.id)">
        <AppIcon name="plus" :size="13" />
      </button>
    </div>
    <div
      v-for="(st, sti) in scenarios.active.steps"
      :key="st.id"
      class="scStep"
      draggable="true"
      @dragstart="onStepDragStart(scenarios.active.id, sti, $event)"
      @dragover.prevent
      @drop="onStepDrop(scenarios.active.id, sti, $event)"
      @dragend="dragStep = null"
    >
      <div class="row" style="gap: 4px">
        <span class="grip" title="拖动排序">⋮⋮</span>
        <span class="mute">{{ sti + 1 }}.</span>
        <input
          type="checkbox"
          :checked="st.enabled !== false"
          title="启用步骤"
          @change="onStepEnabled(scenarios.active.id, sti, $event)"
        />
        <span class="grow"></span>
        <button
          type="button"
          class="icon"
          title="删除步骤"
          @click="scenarios.removeStep(scenarios.active.id, sti)"
        >
          <AppIcon name="trash-2" :size="12" />
        </button>
      </div>
      <select
        class="field"
        style="font-size: 12px; padding: 3px 6px"
        :value="st.apiId"
        :aria-label="'步骤 ' + (sti + 1) + ' 关联接口'"
        @change="onStepApi(scenarios.active.id, sti, $event)"
      >
        <option v-if="!apis.items.some((a) => a.id === st.apiId)" :value="st.apiId">
          {{ apiNameOf(st.apiId) }}
        </option>
        <option v-for="a in apis.items" :key="a.id ?? a.name" :value="a.id">
          {{ a.m }} · {{ a.name }}
        </option>
      </select>
      <input
        class="field"
        style="font-size: 12px; padding: 3px 6px; margin-top: 3px"
        placeholder="步骤备注（报告中区分同接口多次调用）"
        :value="st.script"
        @input="onStepLabel(scenarios.active.id, sti, $event)"
      />
    </div>
    <div v-if="!scenarios.active.steps.length" class="mute" style="font-size: 12px; padding: 4px 0">
      暂无步骤，点击「+」添加
    </div>
  </div>
</template>

<style scoped>
.scRow {
  display: flex;
  align-items: center;
  gap: 2px;
  padding-right: 4px;
  border-radius: 6px;
}
.scRow:hover {
  background: var(--hover, rgba(127, 127, 127, 0.08));
}
.scRow .projectLinkBtn {
  flex: 1;
  min-width: 0;
}
.scRow .scActs {
  display: none;
  align-items: center;
  gap: 1px;
}
.scRow:focus-within .scActs,
.scRow:hover .scActs {
  display: inline-flex;
}
.scRow.dragging {
  opacity: 0.45;
}
.renameBox {
  flex: 1;
  min-width: 0;
  height: 26px;
  padding: 2px 6px;
  font-size: 12px;
  border: 1px solid var(--edge);
  border-radius: 5px;
  background: var(--bg);
}
.scEditor {
  padding: 8px 12px 14px;
  border-top: 1px solid var(--edge);
  font-size: 12px;
}
.scEditorHead {
  display: flex;
  align-items: center;
  gap: 8px;
  justify-content: space-between;
}
.scOpt {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--mute);
}
.scStepsHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  font-size: 12px;
  color: var(--mute);
}
.scStep {
  padding: 5px 0;
  border-bottom: 1px solid var(--edge);
}
.grip {
  cursor: grab;
  color: var(--mute);
  font-size: 11px;
  user-select: none;
}
</style>
