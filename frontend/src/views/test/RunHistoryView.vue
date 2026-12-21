<!--
  RunHistoryView（P1·11/12）：自动化测试 · 运行历史（本机 · 最近 50 次）
  - 挂载 / scopeKey 变化时经 stores/runHistory 加载；空态说明记录规则
  - 头部：导出 CSV（Blob + a.download）与清除本机记录（window.confirm）
  - 趋势区（≥2 条）：自绘 SVG —— 通过率折线（0-100%，simulated 计入通过）+ 总耗时柱 + 有问题的点标红
  - 列表：结果徽标 / 通过率 / 耗时 / 展开行明细（问题行排前）
  - 对比：勾选恰好 2 条 → 新增问题 / 持续失败 / 已修复 / 仍通过（按 stepId+dataRowId+iteration 匹配）
-->
<template>
  <div class="runHistory">
    <!-- 头部：标题 + 操作 -->
    <div class="spread headRow">
      <h3 class="headTitle">运行历史（本机 · 最近 50 次）</h3>
      <div class="row" style="gap: 8px">
        <span v-if="tip" class="sub tipText">{{ tip }}</span>
        <button
          type="button"
          class="btn small"
          :disabled="!entries.length"
          @click="exportCsv"
        >
          导出 CSV
        </button>
        <button
          type="button"
          class="btn small"
          :disabled="!entries.length"
          @click="clearAll"
        >
          清除本机记录
        </button>
      </div>
    </div>

    <!-- 加载中 / 空态 -->
    <div v-if="loading" class="mute loadingTip">加载中…</div>
    <div v-else-if="!entries.length" class="panel emptyBox">
      <p class="mute">
        本机还没有保存的运行历史。运行一次测试集后会自动记录最近 50 次（不含响应正文与密钥）。
      </p>
    </div>

    <template v-else>
      <!-- 趋势区：通过率折线 + 总耗时柱（≥2 条才显示） -->
      <div v-if="trend" class="panel trendPanel">
        <div class="spread">
          <h3>趋势</h3>
          <span class="sub">折线 = 通过率（%） · 柱 = 总耗时 · 红点 = 有问题的运行</span>
        </div>
        <svg
          class="trendSvg"
          :viewBox="`0 0 ${TREND_W} ${TREND_H}`"
          role="img"
          aria-label="通过率与耗时趋势"
        >
          <!-- 网格与 y 轴刻度（0 / 50 / 100%） -->
          <g>
            <line
              v-for="g in gridLines"
              :key="'g' + g.v"
              :x1="T_PAD.l"
              :y1="g.y"
              :x2="TREND_W - T_PAD.r"
              :y2="g.y"
              class="gridLine"
            />
            <text
              v-for="g in gridLines"
              :key="'t' + g.v"
              :x="T_PAD.l - 6"
              :y="g.y + 3"
              class="axisText"
              text-anchor="end"
            >
              {{ g.v }}%
            </text>
          </g>
          <!-- 总耗时柱 -->
          <rect
            v-for="(p, i) in trend.pts"
            :key="'b' + i"
            :x="p.x - BAR_W / 2"
            :y="p.barTop"
            :width="BAR_W"
            :height="p.barH"
            rx="2"
            class="trendBar"
          />
          <!-- 通过率折线 -->
          <polyline :points="linePoints" class="rateLine" />
          <!-- 数据点：有问题次数 > 0 标红 -->
          <circle
            v-for="(p, i) in trend.pts"
            :key="'p' + i"
            :cx="p.x"
            :cy="p.y"
            r="3.5"
            :class="p.issues > 0 ? 'ptBad' : 'ptOk'"
          >
            <title>
              {{ formatChartTime(p.at) }} · 通过率 {{ p.rate }}% · 耗时
              {{ formatDuration(p.entry.durationMs) }}
              <template v-if="p.issues > 0"> · 问题 {{ p.issues }}</template>
            </title>
          </circle>
          <!-- x 轴时间标签（最多约 6 个） -->
          <text
            v-for="(t, i) in trend.xTicks"
            :key="'x' + i"
            :x="t.x"
            :y="TREND_H - 8"
            class="axisText"
            text-anchor="middle"
          >
            {{ t.label }}
          </text>
        </svg>
      </div>

      <!-- 运行列表 -->
      <div class="tablebox listTable">
        <table>
          <thead>
            <tr>
              <th class="wTime">时间</th>
              <th>计划</th>
              <th>环境</th>
              <th class="wMode">执行方式</th>
              <th class="wBadge">结果</th>
              <th class="wRate">通过率</th>
              <th class="wDur">耗时</th>
              <th class="wOps">对比 / 明细</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="e in entries" :key="e.id">
              <tr>
                <td class="mute wTime">{{ formatTime(e.at) }}</td>
                <td class="cellPlan">
                  {{ e.planName }}
                  <span class="tag">{{ e.kind === 'scenario' ? '场景' : '集合' }}</span>
                  <span v-if="e.stopped" class="tag tagStop">已停止</span>
                </td>
                <td>{{ e.envName || '—' }}</td>
                <td class="wMode">{{ e.modeLabel }}</td>
                <td class="wBadge">
                  <span class="tag" :class="badgeClass(e)">{{ badgeText(e) }}</span>
                </td>
                <td class="wRate">{{ passRate(e) }}%</td>
                <td class="wDur">{{ formatDuration(e.durationMs) }}</td>
                <td class="wOps">
                  <label class="row" style="gap: 4px">
                    <input
                      v-model="picked"
                      type="checkbox"
                      :value="e.id"
                      :disabled="picked.length >= 2 && !picked.includes(e.id)"
                      title="勾选两条运行进行对比"
                    />
                  </label>
                  <button type="button" class="link" @click="toggleExpand(e.id)">
                    {{ expanded.includes(e.id) ? '收起' : '展开' }}
                  </button>
                </td>
              </tr>
              <!-- 展开行：该次运行的明细（问题行排前） -->
              <tr v-if="expanded.includes(e.id)" class="detailRow">
                <td colspan="8">
                  <div class="tablebox detailInner">
                    <table>
                      <thead>
                        <tr>
                          <th class="wMethod">方法</th>
                          <th>接口</th>
                          <th class="wOutcome">结果</th>
                          <th class="wStatus">状态码</th>
                          <th class="wMs">耗时</th>
                          <th class="wAssert">断言</th>
                          <th>错误信息</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="(r, i) in detailRows(e)" :key="i">
                          <td><span class="method" :class="r.method">{{ r.method }}</span></td>
                          <td class="cellName">
                            {{ r.name }}
                            <span class="nameTags">
                              <span v-if="r.dataRow !== undefined" class="tag">
                                数据行 {{ r.dataRow + 1 }}
                              </span>
                              <span v-if="r.attempt > 1" class="tag">重试 {{ r.attempt }}</span>
                              <span v-if="r.iteration > 1" class="tag">迭代 {{ r.iteration }}</span>
                            </span>
                          </td>
                          <td class="wOutcome">
                            <span class="tag" :class="outcomeClass(r.outcome)">
                              {{ OUTCOME_LABEL[r.outcome] }}
                            </span>
                          </td>
                          <td class="wStatus">{{ r.status || '—' }}</td>
                          <td class="wMs">{{ r.elapsed }} ms</td>
                          <td class="wAssert">{{ r.assertPass }}/{{ r.assertTotal }}</td>
                          <td :class="r.error ? 'cellErr' : 'mute'">{{ r.error || '—' }}</td>
                        </tr>
                      </tbody>
                    </table>
                    <div v-if="!e.rows.length" class="notice">该次运行没有明细行</div>
                  </div>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>

      <!-- 对比面板：选中恰好 2 条时出现 -->
      <div v-if="comparePair" class="panel comparePanel">
        <div class="spread">
          <h3>对比</h3>
          <span class="sub">
            上次 {{ formatTime(comparePair.base.at) }} → 本次
            {{ formatTime(comparePair.curr.at) }}
          </span>
        </div>
        <template v-if="compareGroups.length">
          <div v-for="g in compareGroups" :key="g.key" class="compareGroup">
            <h4 class="groupTitle" :class="g.tone">{{ g.title }}（{{ g.items.length }}）</h4>
            <div class="tablebox">
              <table>
                <thead>
                  <tr>
                    <th>接口</th>
                    <th class="wSide">上次</th>
                    <th class="wSide">本次</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="it in g.items" :key="it.key">
                    <td>
                      {{ it.name }}
                      <span class="nameTags">
                        <span v-if="it.after.dataRow !== undefined" class="tag">
                          数据行 {{ it.after.dataRow + 1 }}
                        </span>
                        <span v-if="it.after.iteration > 1" class="tag">
                          迭代 {{ it.after.iteration }}
                        </span>
                      </span>
                    </td>
                    <td class="wSide">
                      <span class="tag" :class="outcomeClass(it.before.outcome)">
                        {{ OUTCOME_LABEL[it.before.outcome] }}
                      </span>
                    </td>
                    <td class="wSide">
                      <span class="tag" :class="outcomeClass(it.after.outcome)">
                        {{ OUTCOME_LABEL[it.after.outcome] }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </template>
        <p v-else class="mute">两次运行的结果没有变化</p>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { clearRunHistory, listRunHistory } from '@/stores/runHistory'
import type { RunHistoryEntry, RunHistoryRow } from '@/stores/runHistory'

const props = defineProps<{
  /** 作用域（项目/集合），变化时重新加载 */
  scopeKey: string
}>()

// —— 状态 ——
const entries = ref<RunHistoryEntry[]>([])
const loading = ref(false)
/** 勾选参与对比的报告 id（恰好 2 个时出现对比面板） */
const picked = ref<string[]>([])
/** 展开明细的报告 id */
const expanded = ref<string[]>([])
const tip = ref('')
let tipTimer: ReturnType<typeof setTimeout> | undefined

async function load(): Promise<void> {
  loading.value = true
  try {
    // listRunHistory 自身不抛异常（内部已静默降级）
    entries.value = await listRunHistory(props.scopeKey)
  } finally {
    loading.value = false
  }
}

watch(
  () => props.scopeKey,
  () => {
    picked.value = []
    expanded.value = []
    load()
  },
  { immediate: true },
)

function showTip(text: string): void {
  tip.value = text
  if (tipTimer) clearTimeout(tipTimer)
  tipTimer = setTimeout(() => (tip.value = ''), 2500)
}
onBeforeUnmount(() => {
  if (tipTimer) clearTimeout(tipTimer)
})

// —— 格式化 ——
const p2 = (n: number): string => String(n).padStart(2, '0')

/** 时间显示：当天 HH:mm；年内其他 MM-DD HH:mm；去年及以前 YYYY-MM-DD */
function formatTime(at: string): string {
  const d = new Date(at)
  if (Number.isNaN(d.getTime())) return at
  const now = new Date()
  const hm = `${p2(d.getHours())}:${p2(d.getMinutes())}`
  if (
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  ) {
    return hm
  }
  if (d.getFullYear() === now.getFullYear()) {
    return `${p2(d.getMonth() + 1)}-${p2(d.getDate())} ${hm}`
  }
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
}

/** 趋势图 x 轴固定 MM-DD HH:mm */
function formatChartTime(at: string): string {
  const d = new Date(at)
  if (Number.isNaN(d.getTime())) return at
  return `${p2(d.getMonth() + 1)}-${p2(d.getDate())} ${p2(d.getHours())}:${p2(d.getMinutes())}`
}

/** CSV 用完整本地时间 */
function formatFull(at: string): string {
  const d = new Date(at)
  if (Number.isNaN(d.getTime())) return at
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())} ${p2(d.getHours())}:${p2(d.getMinutes())}`
}

function formatDuration(ms: number): string {
  if (!ms || ms <= 0) return '0 ms'
  if (ms < 1000) return `${Math.round(ms)} ms`
  if (ms < 60000) return `${(ms / 1000).toFixed(1)} s`
  return `${Math.floor(ms / 60000)}m ${Math.round((ms % 60000) / 1000)}s`
}

// —— 结果徽标 / 通过率 ——
const OUTCOME_LABEL: Record<RunHistoryRow['outcome'], string> = {
  passed: '通过',
  failed: '失败',
  error: '错误',
  skipped: '跳过',
  cancelled: '取消',
  notRun: '未执行',
  simulated: '模拟',
}

function outcomeClass(outcome: RunHistoryRow['outcome']): string {
  if (outcome === 'passed') return 'ocPassed'
  if (outcome === 'failed') return 'ocFailed'
  if (outcome === 'error') return 'ocError'
  if (outcome === 'simulated') return 'ocSimulated'
  return 'ocNeutral'
}

function badgeText(e: RunHistoryEntry): string {
  const c = e.counts
  const issues = c.failed + c.errors
  if (issues > 0) return `问题 ${issues}`
  if (c.executed === 0) return `未执行 ${c.total}`
  if (c.simulated > 0) return '模拟通过'
  return '全部通过'
}

function badgeClass(e: RunHistoryEntry): string {
  const c = e.counts
  if (c.failed + c.errors > 0) return 'badgeBad'
  if (c.executed === 0) return 'badgeNA'
  if (c.simulated > 0) return 'badgeSim'
  return 'badgePass'
}

/** 通过率：simulated 计入通过；分母优先 executed，全未执行时退回 total */
function passRate(e: RunHistoryEntry): number {
  const c = e.counts
  const denom = c.executed > 0 ? c.executed : c.total
  if (!denom) return 0
  return Math.round(((c.passed + c.simulated) / denom) * 100)
}

/** 展开明细：失败 / 错误行排前，其余保持原顺序 */
function detailRows(e: RunHistoryEntry): RunHistoryRow[] {
  const rank = (r: RunHistoryRow): number => (r.outcome === 'failed' || r.outcome === 'error' ? 0 : 1)
  return e.rows
    .map((r, i) => ({ r, i }))
    .sort((a, b) => rank(a.r) - rank(b.r) || a.i - b.i)
    .map((x) => x.r)
}

function toggleExpand(id: string): void {
  expanded.value = expanded.value.includes(id)
    ? expanded.value.filter((x) => x !== id)
    : [...expanded.value, id]
}

// —— 趋势（自绘 SVG，viewBox + width:100% 随容器自适应） ——
const TREND_W = 760
const TREND_H = 208
const T_PAD = { l: 44, r: 14, t: 12, b: 30 }
const TREND_PLOT_W = TREND_W - T_PAD.l - T_PAD.r
const TREND_PLOT_H = TREND_H - T_PAD.t - T_PAD.b
const BAR_W = 10
/** y 轴网格：0 / 50 / 100% */
const gridLines = [0, 50, 100].map((v) => ({ v, y: T_PAD.t + (1 - v / 100) * TREND_PLOT_H }))

interface TrendPoint {
  x: number
  y: number
  at: string
  rate: number
  issues: number
  barTop: number
  barH: number
  entry: RunHistoryEntry
}

const trend = computed<{ pts: TrendPoint[]; xTicks: { x: number; label: string }[] } | null>(() => {
  if (entries.value.length < 2) return null
  const list = [...entries.value].sort(
    (a, b) => (Date.parse(a.at) || 0) - (Date.parse(b.at) || 0),
  )
  const maxDur = Math.max(1, ...list.map((e) => e.durationMs || 0))
  const pts: TrendPoint[] = list.map((e, i) => {
    const x = T_PAD.l + (i / (list.length - 1)) * TREND_PLOT_W
    const rate = passRate(e)
    const y = T_PAD.t + (1 - rate / 100) * TREND_PLOT_H
    const barH = Math.max(2, ((e.durationMs || 0) / maxDur) * TREND_PLOT_H)
    return {
      x,
      y,
      at: e.at,
      rate,
      issues: e.counts.failed + e.counts.errors,
      barTop: T_PAD.t + TREND_PLOT_H - barH,
      barH,
      entry: e,
    }
  })
  // x 轴标签最多约 6 个，均匀抽样（末位必含）
  const step = Math.ceil(list.length / 6)
  const xTicks = pts
    .map((p) => ({ x: p.x, label: formatChartTime(p.at) }))
    .filter((_, i) => i % step === 0 || i === pts.length - 1)
  return { pts, xTicks }
})

const linePoints = computed(() =>
  trend.value ? trend.value.pts.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ') : '',
)

// —— 导出 CSV ——
function csvEscape(value: string | number): string {
  const s = String(value)
  return /[",\n\r]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s
}

function exportCsv(): void {
  const header = ['时间', '计划', '环境', '方式', '通过', '失败', '错误', '未执行', '耗时']
  const lines = [header.map(csvEscape).join(',')]
  for (const e of entries.value) {
    lines.push(
      [
        formatFull(e.at),
        e.planName,
        e.envName,
        e.modeLabel,
        e.counts.passed,
        e.counts.failed,
        e.counts.errors,
        e.counts.notRun,
        e.durationMs,
      ]
        .map(csvEscape)
        .join(','),
    )
  }
  // BOM 便于 Excel 识别中文
  const blob = new Blob(['\uFEFF' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `specferry-history-${new Date().getFullYear()}-${p2(new Date().getMonth() + 1)}-${p2(new Date().getDate())}.csv`
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

// —— 清除 ——
async function clearAll(): Promise<void> {
  if (!window.confirm('确定清除本机保存的运行历史吗？该操作不可恢复。')) return
  await clearRunHistory(props.scopeKey)
  picked.value = []
  expanded.value = []
  await load()
  showTip('已清除本机记录')
}

// —— 对比 ——
/** 匹配键：stepId+dataRowId+iteration；缺失的 stepId 用 apiId+iteration+dataRowId 兜底 */
function rowKey(r: RunHistoryRow): string {
  return `${r.stepId || r.apiId}|${r.dataRowId ?? ''}|${r.iteration}`
}

interface CompareItem {
  key: string
  name: string
  before: RunHistoryRow
  after: RunHistoryRow
}
interface CompareGroup {
  key: string
  title: string
  tone: string
  items: CompareItem[]
}

const comparePair = computed<{ base: RunHistoryEntry; curr: RunHistoryEntry } | null>(() => {
  if (picked.value.length !== 2) return null
  const [a, b] = picked.value.map((id) => entries.value.find((e) => e.id === id))
  if (!a || !b) return null
  // 按完成时间分先后：旧 = 上次（基线），新 = 本次
  const ta = Date.parse(a.at) || 0
  const tb = Date.parse(b.at) || 0
  return ta <= tb ? { base: a, curr: b } : { base: b, curr: a }
})

const compareGroups = computed<CompareGroup[]>(() => {
  const pair = comparePair.value
  if (!pair) return []
  const before = new Map(pair.base.rows.map((r) => [rowKey(r), r]))
  const added: CompareItem[] = []
  const failed: CompareItem[] = []
  const fixed: CompareItem[] = []
  const still: CompareItem[] = []
  for (const after of pair.curr.rows) {
    const prev = before.get(rowKey(after))
    if (!prev) continue
    const item: CompareItem = { key: rowKey(after), name: after.name, before: prev, after }
    const pBad = prev.outcome === 'failed' || prev.outcome === 'error'
    const cBad = after.outcome === 'failed' || after.outcome === 'error'
    if (!pBad && cBad) added.push(item)
    else if (pBad && cBad) failed.push(item)
    else if (pBad && !cBad) fixed.push(item)
    else if (!pBad && !cBad) still.push(item)
  }
  const groups: CompareGroup[] = []
  if (added.length)
    groups.push({ key: 'added', title: '新增问题（上次通过 → 本次失败/错误）', tone: 'gBad', items: added })
  if (failed.length)
    groups.push({ key: 'failed', title: '持续失败（两次都失败/错误）', tone: 'gWarn', items: failed })
  if (fixed.length)
    groups.push({ key: 'fixed', title: '已修复（上次失败/错误 → 本次通过）', tone: 'gGood', items: fixed })
  if (still.length)
    groups.push({ key: 'still', title: '仍通过（两次都通过）', tone: 'gMute', items: still })
  return groups
})
</script>

<style scoped>
.runHistory {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.headRow h3 {
  margin: 0;
  font-size: 15px;
}
.tipText {
  color: var(--green, #16a34a);
}
.loadingTip {
  font-size: 13px;
}
.emptyBox p {
  margin: 4px 0;
}

/* 趋势 SVG：随容器宽度自适应 */
.trendSvg {
  display: block;
  width: 100%;
  height: auto;
  margin-top: 6px;
}
.gridLine {
  stroke: var(--line);
  stroke-width: 1;
}
.axisText {
  font-size: 10px;
  fill: var(--muted);
}
.trendBar {
  fill: var(--light, #e7edff);
}
.rateLine {
  fill: none;
  stroke: var(--accent);
  stroke-width: 2;
  stroke-linejoin: round;
  stroke-linecap: round;
}
.ptOk {
  fill: var(--accent);
}
.ptBad {
  fill: var(--red);
  stroke: var(--bg);
  stroke-width: 1;
}

/* 列表 */
.wTime {
  width: 104px;
  white-space: nowrap;
}
.wMode {
  width: 110px;
}
.wBadge {
  width: 96px;
}
.wRate {
  width: 64px;
}
.wDur {
  width: 84px;
  white-space: nowrap;
}
.wOps {
  width: 132px;
  white-space: nowrap;
  text-align: right;
}
.cellPlan {
  min-width: 160px;
}
.tagStop {
  color: var(--amber, #b66309);
}

/* 结果徽标 / 结果 tag 语义色 */
.badgePass,
.ocPassed {
  color: var(--green, #16a34a);
}
.badgeBad,
.ocFailed {
  color: var(--red);
}
.badgeNA,
.ocError {
  color: var(--amber, #b66309);
}
.badgeSim,
.ocSimulated {
  color: var(--blue, #1c6ea5);
}
.ocNeutral {
  color: var(--muted);
}

/* 展开明细 */
.detailRow td {
  background: var(--soft);
}
.detailInner {
  margin: 4px 6px;
}
.wMethod {
  width: 76px;
}
.wOutcome {
  width: 76px;
}
.wStatus {
  width: 64px;
}
.wMs {
  width: 84px;
  white-space: nowrap;
}
.wAssert {
  width: 64px;
}
.cellName {
  min-width: 200px;
}
.nameTags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 2px;
}
.cellErr {
  color: var(--red);
  font-size: 12px;
  white-space: normal;
  overflow-wrap: anywhere;
}

/* 对比面板 */
.comparePanel .groupTitle {
  margin: 10px 0 6px;
  font-size: 13px;
}
.comparePanel .tablebox {
  margin-bottom: 8px;
}
.gBad {
  color: var(--red);
}
.gWarn {
  color: var(--amber, #b66309);
}
.gGood {
  color: var(--green, #16a34a);
}
.gMute {
  color: var(--muted);
}
.wSide {
  width: 96px;
  white-space: nowrap;
}
</style>
