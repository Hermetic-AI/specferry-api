<!--
  StepResultTable（P0·03/04/05/09）：自动化测试「一张表既是步骤也是结果」
  - rows 为空且未运行：按计划步骤渲染待运行行（序号 / 方法 / 名称；断言列占位 tag，计划步骤无断言数据）
  - 有 rows：按 RunRow 渲染结果行（状态图标 / 方法 / 名称+URL / 标签 / 状态·耗时 / 断言通过数 / 行尾重跑）
  - 失败 / 错误行内直接展示 r.error（保证「目标主机变化」等文案在页面可见）
  - 顶部工具行：筛选 chips（全部 / 问题 / 通过）+ 排序（执行顺序 / 问题优先 / 耗时从高到低）
  - running 时底部显示「已完成 X / Y」进度行
-->
<template>
  <div class="stepResults">
    <!-- 工具行：结果筛选 chips + 排序下拉（仅已有结果时显示） -->
    <div v-if="rows.length" class="spread resultTools">
      <div class="row" style="flex-wrap: wrap; gap: 6px">
        <button
          type="button"
          class="btn small"
          :class="{ primary: filter === 'all' }"
          @click="filter = 'all'"
        >
          全部 {{ counts.total }}
        </button>
        <button
          type="button"
          class="btn small"
          :class="{ primary: filter === 'issues' }"
          @click="filter = 'issues'"
        >
          问题 {{ counts.issues }}
        </button>
        <button
          type="button"
          class="btn small"
          :class="{ primary: filter === 'passed' }"
          @click="filter = 'passed'"
        >
          通过 {{ counts.passed }}
        </button>
      </div>
      <select v-if="!stepGroups" v-model="sortKey" class="field compactField" aria-label="结果排序">
        <option value="order">执行顺序</option>
        <option value="issues">问题优先</option>
        <option value="elapsed">耗时从高到低</option>
      </select>
      <span v-else class="sub">套件按成员分组展示</span>
    </div>

    <!-- 未运行：按计划步骤渲染待运行行 -->
    <div v-if="!rows.length && !running" class="tablebox pendingBox">
      <div v-if="!steps.length" class="notice">请先在上方接口目录勾选要运行的接口</div>
      <table v-else>
        <thead>
          <tr>
            <th class="wNo">#</th>
            <th class="wMethod">方法</th>
            <th>名称</th>
            <th class="wAssert">断言</th>
          </tr>
        </thead>
        <tbody>
          <template v-for="(s, si) in steps" :key="s.key">
            <tr v-if="groupOfStep(s) && groupOfStep(s) !== groupOfStep(steps[si - 1])" class="groupHead">
              <td colspan="4">{{ groupOfStep(s) }} · 待运行</td>
            </tr>
            <tr>
              <td class="mute">{{ s.stepNo }}</td>
              <td><span class="method" :class="s.method">{{ s.method }}</span></td>
              <td>{{ s.name }}</td>
              <td><span class="tag">待运行</span></td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>

    <!-- 结果表：每行一个 RunRow（含数据行 / 迭代展开） -->
    <div v-else-if="rows.length" class="tablebox">
      <table>
        <thead>
          <tr>
            <th class="wState">状态</th>
            <th class="wMethod">方法</th>
            <th>名称</th>
            <th class="wResult">结果</th>
            <th class="wAssert">断言</th>
            <th class="wOps"></th>
          </tr>
        </thead>
        <tbody>
          <template v-for="(r, ri) in viewRows" :key="r.key">
            <tr v-if="groupOfRow(r) && groupOfRow(r) !== groupOfRow(viewRows[ri - 1])" class="groupHead">
              <td colspan="6">
                {{ groupOfRow(r) }}
                <span class="groupStat">{{ groupStat(groupOfRow(r)) }}</span>
              </td>
            </tr>
            <tr :class="rowClass(r)">
            <td class="cellState">
              <AppIcon v-if="iconOf(r)" :name="iconOf(r)" :size="16" :class="iconClass(r)" />
              <span v-else class="dot" aria-hidden="true" />
            </td>
            <td><span class="method" :class="r.method">{{ r.method }}</span></td>
            <td class="cellName">
              <button
                v-if="r.idx >= 0"
                type="button"
                class="link"
                title="打开接口定义"
                @click="emit('open-row', r)"
              >
                {{ r.name }}
              </button>
              <span v-else class="mute">{{ r.name }}</span>
              <div class="tagLine">
                <span v-if="r.simulated" class="tag">模拟执行</span>
                <span v-if="r.dataRow !== undefined" class="tag">数据行 {{ r.dataRow + 1 }}</span>
                <span v-if="r.attempt > 1" class="tag">重试 {{ r.attempt }}</span>
              </div>
              <code v-if="r.url" class="mono urlLine">{{ r.url }}</code>
              <div v-if="isIssue(r) && r.error" class="rowErr">{{ r.error }}</div>
            </td>
            <td class="cellResult">
              <span class="tag">{{ r.modeLabel }} / {{ r.executor }}</span>
              <span class="mute statLine">
                {{ r.status ? r.status + ' ' + r.statusText : r.statusText }} · {{ r.elapsed }} ms
              </span>
            </td>
            <td class="cellAssert">
              <span class="tag" :class="{ assertFail: assertFailCount(r) > 0 }">
                {{ assertPassCount(r) }}/{{ r.assertions.length }}
              </span>
            </td>
            <td class="cellOps">
              <button
                v-if="r.dataRowId"
                type="button"
                class="link"
                title="只重跑该数据行（按稳定 dataRowId）"
                @click="emit('rerun-row', r)"
              >
                重跑该行
              </button>
              <button v-else type="button" class="link" @click="emit('rerun-step', r)">
                重跑此步
              </button>
            </td>
            </tr>
          </template>
        </tbody>
      </table>
      <div v-if="!viewRows.length" class="notice">当前筛选条件下没有结果行</div>
    </div>

    <!-- running：底部进度行 -->
    <div v-if="running" class="progressRow">
      <span class="mute">已完成 {{ rows.length }} / {{ runningTotal }}</span>
      <div class="bar">
        <div class="barFill" :style="{ width: progressPct + '%' }" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { PlanStep } from './runPlan'
import type { RunRow } from '@/utils/runContext'

const props = defineProps<{
  /** 计划步骤（未运行时渲染待运行行） */
  steps: PlanStep[]
  /** 本次运行结果行；空数组 = 尚未运行 */
  rows: RunRow[]
  running: boolean
  /** 本次计划总请求数（进度分母） */
  runningTotal: number
  /** 套件分组（P1·19）：stepId → 成员名；提供时按成员插入分组头并固定执行顺序 */
  stepGroups?: Record<string, string>
}>()

const emit = defineEmits<{
  (e: 'open-row', row: RunRow): void
  (e: 'rerun-row', row: RunRow): void
  (e: 'rerun-step', row: RunRow): void
}>()

type FilterKey = 'all' | 'issues' | 'passed'
type SortKey = 'order' | 'issues' | 'elapsed'

const filter = ref<FilterKey>('all')
const sortKey = ref<SortKey>('order')

/** 失败 / 错误视为「问题」 */
function isIssue(r: RunRow): boolean {
  return r.outcome === 'failed' || r.outcome === 'error'
}

/** 步骤所属的套件成员名（未提供 stepGroups 时返回空 → 不分组） */
function groupOfStep(s: PlanStep | undefined): string {
  return (s && props.stepGroups?.[s.key]) || ''
}
function groupOfRow(r: RunRow | undefined): string {
  return (r && r.stepId && props.stepGroups?.[r.stepId]) || ''
}

/** 分组头上的汇总：问题数 / 已完成（运行中显示进度，结束后显示问题或全部通过） */
function groupStat(group: string): string {
  const list = props.rows.filter((r) => groupOfRow(r) === group)
  const issues = list.filter(isIssue).length
  if (props.running) return issues ? `问题 ${issues}` : `已执行 ${list.length}`
  if (issues) return `问题 ${issues}`
  if (list.some((r) => r.outcome === 'simulated')) return '模拟通过'
  return list.length ? '全部通过' : '未执行'
}

const counts = computed(() => {
  let issues = 0
  let passed = 0
  for (const r of props.rows) {
    if (isIssue(r)) issues += 1
    else if (r.outcome === 'passed') passed += 1
  }
  return { total: props.rows.length, issues, passed }
})

/** 筛选 + 排序（问题优先 / 耗时排序都按原顺序稳定排列；套件分组时固定执行顺序） */
const viewRows = computed<RunRow[]>(() => {
  let list = props.rows
  if (filter.value === 'issues') list = list.filter(isIssue)
  else if (filter.value === 'passed') list = list.filter((r) => r.outcome === 'passed')
  const tagged = list.map((r, i) => ({ r, i }))
  if (props.stepGroups) return tagged.map((x) => x.r)
  if (sortKey.value === 'issues') {
    tagged.sort((a, b) => (isIssue(b.r) ? 1 : 0) - (isIssue(a.r) ? 1 : 0) || a.i - b.i)
  } else if (sortKey.value === 'elapsed') {
    tagged.sort((a, b) => b.r.elapsed - a.r.elapsed || a.i - b.i)
  }
  return tagged.map((x) => x.r)
})

/** 状态图标名称；其他状态（skipped / cancelled / notRun）返回空 → 渲染灰点 */
function iconOf(r: RunRow): string {
  if (r.outcome === 'passed') return 'circle-check'
  if (r.outcome === 'failed' || r.outcome === 'error') return 'x'
  if (r.outcome === 'simulated') return 'radio'
  return ''
}

function iconClass(r: RunRow): string {
  if (r.outcome === 'passed') return 'icPass'
  if (r.outcome === 'failed') return 'icFail'
  if (r.outcome === 'error') return 'icError'
  return 'icSim'
}

function rowClass(r: RunRow): string {
  if (r.outcome === 'passed') return 'rowPassed'
  if (r.outcome === 'failed' || r.outcome === 'error') return 'rowFailed'
  if (r.outcome === 'simulated') return 'rowSim'
  return ''
}

function assertPassCount(r: RunRow): number {
  return r.assertions.filter((a) => a.pass).length
}

function assertFailCount(r: RunRow): number {
  return r.assertions.length - assertPassCount(r)
}

const progressPct = computed(() => {
  if (props.runningTotal <= 0) return 0
  return Math.min(100, Math.round((props.rows.length / props.runningTotal) * 100))
})
</script>

<style scoped>
.resultTools {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
}
.pendingBox {
  margin-bottom: 8px;
}

/* 结果行语义色：失败行红、通过行绿、模拟行蓝（行首 3px 左边框） */
tbody tr.rowPassed td:first-child {
  box-shadow: inset 3px 0 0 var(--green, #16a34a);
}
tbody tr.rowFailed td:first-child {
  box-shadow: inset 3px 0 0 var(--red, #d53754);
}
tbody tr.rowSim td:first-child {
  box-shadow: inset 3px 0 0 var(--blue, #1c6ea5);
}

.wState {
  width: 48px;
}
.wNo {
  width: 44px;
}
.wMethod {
  width: 76px;
}
.wResult {
  min-width: 230px;
}
.wAssert {
  width: 72px;
}
.wOps {
  width: 96px;
}

.cellState {
  text-align: center;
}
.icPass {
  color: var(--green, #16a34a);
}
.icFail {
  color: var(--red, #d53754);
}
.icError {
  color: var(--orange, #b66309);
}
.icSim {
  color: var(--blue, #1c6ea5);
}
.dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--muted);
}

.cellName {
  white-space: normal;
  min-width: 220px;
}
.tagLine {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 2px;
}
.urlLine {
  display: block;
  margin-top: 2px;
  font-size: 12px;
  color: var(--muted);
  white-space: normal;
  overflow-wrap: anywhere;
}
.rowErr {
  margin-top: 3px;
  font-size: 12px;
  color: var(--red, #d53754);
  white-space: normal;
  overflow-wrap: anywhere;
}

.cellResult {
  white-space: normal;
}
.cellResult .tag {
  margin-right: 4px;
}
.statLine {
  font-size: 12px;
  white-space: nowrap;
}

.cellAssert .assertFail {
  color: var(--red, #d53754);
}
.cellOps {
  text-align: right;
}

.progressRow {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
  font-size: 13px;
}
.bar {
  flex: 1;
  height: 6px;
  border-radius: 999px;
  background: var(--soft);
  border: 1px solid var(--line);
  overflow: hidden;
}
.barFill {
  height: 100%;
  background: var(--green, #16a34a);
  transition: width 0.2s ease;
}
/* 套件分组头（P1·19） */
.groupHead td {
  background: var(--soft);
  font-weight: 600;
  font-size: 12px;
  padding: 6px 10px;
}
.groupStat {
  margin-left: 8px;
  color: var(--muted);
  font-weight: 500;
}
</style>
