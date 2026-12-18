<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useApiNavigation } from '@/composables/useApiNavigation'
import type { ExecMode } from '@/exec'
import {
  execModeLabel,
  useApis,
  useOnlineApis,
  type AssertKind,
  type HistoryMeta,
  type HistoryRow,
  type HistorySnapshot,
} from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import { methodLabel } from '@/mocks/project'

/**
 * 请求历史页（原型 other() 的 history 分支）：
 * 仅保存发送时元数据快照（脱敏地址 / 名称 / 状态 / 环境名 / 执行方式，不保存请求正文与密钥）。
 * 支持按日期、关键字、状态、环境组合筛选与单条删除；原接口已删除时只读展示快照。
 */
const { openDetail, isOnline } = useApiNavigation()
const apis = isOnline.value ? useOnlineApis() : useApis()
const project = useProject()
const session = useSession()

interface HistoryViewRow {
  rowIndex: number
  apiIndex: number
  currentIndex: number
  time: string
  date: string
  ms: number
  env: string
  m: string
  name: string
  url: string
  status?: number
  statusLabel: string
  /* P0·02：断言口径分类（pass / assert-fail / unchecked / net-fail / sim）与旧记录标记 */
  kind: AssertKind
  legacy: boolean
  mode: string
  preFailed: boolean
  snap?: HistorySnapshot
  meta?: HistoryMeta
}

const STATUS_LABEL: Record<string, string> = {
  ok: '成功',
  fail: '失败',
  notSent: '未发送',
  unknown: '未知',
}

/* P0·02：状态徽标按断言分类上色（视图层样式类） */
const KIND_CLASS: Record<AssertKind, string> = {
  pass: 'kPass',
  'assert-fail': 'kAssertFail',
  unchecked: 'kUnchecked',
  'net-fail': 'kNetFail',
  sim: 'kSim',
}

/* P0·02：旧记录回退推断（无断言元数据时按快照归类到断言口径的近似项） */
function statusKindOf(snap?: HistorySnapshot): AssertKind {
  if (!snap) return 'unchecked'
  if (snap.preFailed) return 'unchecked'
  if (typeof snap.ok === 'boolean') return snap.ok ? 'pass' : 'assert-fail'
  if (typeof snap.status === 'number' && snap.status > 0)
    return snap.status >= 200 && snap.status < 400 ? 'pass' : 'assert-fail'
  return 'net-fail'
}

/** 找到快照对应的当前接口下标（改名 / 移动后按稳定 ID 匹配；已删除返回 -1） */
function currentIndexOf(r: HistoryRow): number {
  const snap = r[4]
  if (snap?.apiId) return apis.items.findIndex((a) => a.id === snap.apiId)
  return -1
}

const allRows = computed<HistoryViewRow[]>(() => {
  /* P0·02：历史筛选数据源（store computed；含 kind / summary / 断言计数 / legacy，旧记录从快照推断回退） */
  const infos = apis.historyFilterableRows
  return apis.historyList.map((r: HistoryRow, rowIndex) => {
    const snap = r[4]
    const meta = r[5]
    const currentIndex = currentIndexOf(r)
    const x = currentIndex >= 0 ? apis.items[currentIndex] : undefined
    const info = infos[rowIndex]
    const kind: AssertKind = info?.kind ?? statusKindOf(snap)
    const legacy = info?.legacy ?? true
    /* P0·02：行摘要双结论——新记录「200 · 断言 3/3 通过」；旧记录回退现有「200 · 成功」式文本 */
    const statusLabel: string = snap?.preFailed
      ? '前置失败，未发送'
      : info
        ? info.legacy
          ? info.summary
          : info.kind === 'net-fail' || info.statusCode === undefined
            ? info.summary
            : `${info.statusCode} · ${info.summary}`
        : (STATUS_LABEL[kind] ?? '未知')
    return {
      rowIndex,
      apiIndex: r[0],
      currentIndex,
      time: r[1],
      date: snap?.date ?? (snap?.at ? snap.at.slice(0, 10) : ''),
      ms: r[2],
      env: snap?.envName || '环境未知',
      m: snap?.method ?? x?.m ?? '',
      name: snap?.name ?? x?.name ?? (snap?.apiId ? '已删除接口' : '旧记录'),
      url: apis.maskRequestUrl(snap?.maskedUrl || snap?.url || '', currentIndex),
      status: snap?.status,
      statusLabel,
      kind,
      legacy,
      mode: execModeLabel((snap?.execMode ?? snap?.mode ?? '') as ExecMode),
      preFailed: !!snap?.preFailed,
      snap,
      meta,
    }
  })
})

/* ---------------- 组合筛选 ---------------- */
const fDate = ref('')
const fKeyword = ref('')
const fStatus = ref('')
const fEnv = ref('')

const dateOptions = computed(() => {
  const set = new Set<string>()
  for (const r of allRows.value) if (r.date) set.add(r.date)
  return [...set].sort().reverse()
})
const envOptions = computed(() => {
  const set = new Set<string>()
  for (const r of allRows.value) if (r.env) set.add(r.env)
  return [...set]
})

const rows = computed(() => {
  const kw = fKeyword.value.trim().toLowerCase()
  return allRows.value.filter((r) => {
    if (fDate.value && r.date !== fDate.value) return false
    if (fEnv.value && r.env !== fEnv.value) return false
    // P0·02：状态筛选按断言口径分类（pass / assert-fail / unchecked / net-fail / sim）
    if (fStatus.value && r.kind !== fStatus.value) return false
    if (kw) {
      const hay = (r.name + ' ' + r.url + ' ' + r.env + ' ' + r.m + ' ' + r.mode).toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

const hasFilter = computed(
  () => !!fDate.value || !!fKeyword.value || !!fStatus.value || !!fEnv.value,
)
function resetFilters(): void {
  fDate.value = ''
  fKeyword.value = ''
  fStatus.value = ''
  fEnv.value = ''
}

/** 当前只读查看的快照行（原接口已删或用户主动查看快照） */
const detail = ref<HistoryViewRow | null>(null)

/** 清空记录（原型 action "clear"；F03：真清空持久化历史，重进 / 刷新仍为空） */
function onClear(): void {
  if (!project.guard('clear')) return
  apis.clearHistory()
  detail.value = null
}

/** 打开原接口；接口已删除时不跳转到其他接口，改为只读展示发送时快照 */
function onOpen(r: HistoryViewRow): void {
  if (r.currentIndex < 0) {
    onShowDetail(r)
    return
  }
  openDetail(r.currentIndex, 'debug')
}

const snapshotPanel = ref<HTMLElement>()
function onShowDetail(r: HistoryViewRow): void {
  detail.value = detail.value?.rowIndex === r.rowIndex ? null : r
  if (detail.value) void nextTick(() => snapshotPanel.value?.focus())
}

function onRemoveRow(r: HistoryViewRow): void {
  apis.removeHistoryRow(r.rowIndex)
  if (detail.value?.rowIndex === r.rowIndex) detail.value = null
}
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>请求历史</h1>
        <p class="sub measured">
          保存在本机的请求记录（仅元数据，不含请求正文与密钥原值，地址已脱敏）。
          点击接口名称重新打开；原接口已删除时只读展示发送时快照。
        </p>
      </div>
      <div class="row">
        <button v-if="session.permitted('clear')" class="btn" title="清空记录" @click="onClear">
          <AppIcon name="trash-2" :size="16" />清空记录
        </button>
      </div>
    </div>

    <div class="row" style="flex-wrap: wrap; gap: 8px; margin-bottom: 10px">
      <input
        v-model="fKeyword"
        class="field"
        style="flex: 1 1 180px; min-width: 140px"
        placeholder="按名称 / 地址 / 环境 / 执行方式关键字筛选"
        aria-label="历史关键字筛选"
      />
      <select v-model="fDate" class="field" style="width: 140px" aria-label="按日期筛选">
        <option value="">全部日期</option>
        <option v-for="d in dateOptions" :key="d" :value="d">{{ d }}</option>
      </select>
      <!-- P0·02：状态筛选扩展为断言口径（成功 = 传输 ok 且断言通过；旧记录按快照推断归类） -->
      <select v-model="fStatus" class="field" style="width: 160px" aria-label="按状态筛选">
        <option value="">全部状态</option>
        <option value="pass">成功（传输 ok 且断言过）</option>
        <option value="assert-fail">断言失败</option>
        <option value="unchecked">未校验</option>
        <option value="net-fail">网络失败</option>
        <option value="sim">模拟执行</option>
      </select>
      <select v-model="fEnv" class="field" style="width: 140px" aria-label="按环境筛选">
        <option value="">全部环境</option>
        <option v-for="e in envOptions" :key="e" :value="e">{{ e }}</option>
      </select>
      <button v-if="hasFilter" class="btn" type="button" @click="resetFilters">清除筛选</button>
      <span class="mute">{{ rows.length }} / {{ allRows.length }} 条</span>
    </div>

    <STable cls="historyRows" :heads="['时间', '请求', '环境', '状态', '执行方式', '耗时', '操作']">
      <tr v-for="r in rows" :key="r.rowIndex + '|' + r.time">
        <td>
          {{ r.time }}
          <div v-if="r.date" class="mute">{{ r.date }}</div>
        </td>
        <td>
          <button
            class="link"
            :title="r.currentIndex >= 0 ? '重新打开该接口' : '点击只读查看发送时快照'"
            @click="onOpen(r)"
          >
            <!-- prettier-ignore -->
            <span v-if="r.m" class="method" :class="r.m">{{ methodLabel(r.m) }}</span><!-- --><span
              >{{ r.name }}</span
            >
          </button>
          <div v-if="r.url" class="mute mono cut" style="max-width: 280px" :title="r.url">
            {{ r.url }}
          </div>
          <span v-if="!r.snap?.apiId" class="tag">无法确认原目标</span>
          <span v-else-if="r.currentIndex < 0" class="tag">原接口已删除</span>
        </td>
        <td>{{ r.env }}</td>
        <td>
          <!-- P0·02：双结论摘要徽标（按断言分类上色；旧记录回退文本并悬浮说明） -->
          <span
            class="tag"
            :class="KIND_CLASS[r.kind]"
            :title="
              (r.legacy ? '旧记录：未记录断言明细，按发送快照推断 · ' : '') +
              (r.status ? 'HTTP ' + r.status : '')
            "
            >{{ r.snap ? r.statusLabel : '状态未知' }}</span
          >
        </td>
        <td>{{ r.mode || '执行方式未知' }}</td>
        <td>{{ r.ms }} ms</td>
        <td>
          <span class="row" style="gap: 4px">
            <button
              class="link"
              type="button"
              title="查看发送时快照（只读）"
              @click="onShowDetail(r)"
            >
              {{ detail?.rowIndex === r.rowIndex ? '收起' : '快照' }}
            </button>
            <button
              class="icon"
              type="button"
              title="删除这条记录"
              aria-label="删除这条记录"
              @click="onRemoveRow(r)"
            >
              <AppIcon name="trash-2" :size="13" />
            </button>
          </span>
        </td>
      </tr>
    </STable>
    <p v-if="!rows.length" class="sub" style="margin-top: 10px">
      {{ allRows.length ? '没有符合筛选条件的记录' : '暂无请求历史（发送请求后自动记录）' }}
    </p>

    <div v-if="detail" ref="snapshotPanel" tabindex="-1" class="panel" style="margin-top: 14px">
      <div class="spread">
        <h3>发送时快照（只读）</h3>
        <button class="link" type="button" @click="detail = null">关闭</button>
      </div>
      <p v-if="detail.currentIndex < 0" class="notice">
        {{
          detail.snap?.apiId ? '原接口已删除' : '旧记录，无法确认原目标'
        }}。仅显示发送时记录的信息。
      </p>
      <STable :heads="['字段', '值']">
        <tr>
          <td>接口名称</td>
          <td>{{ detail.name }}</td>
        </tr>
        <tr>
          <td>方法 / 协议</td>
          <td>{{ detail.m || '未知' }}</td>
        </tr>
        <tr>
          <td>请求地址（脱敏）</td>
          <td class="mono">{{ detail.url || '未记录' }}</td>
        </tr>
        <tr>
          <td>环境</td>
          <td>{{ detail.env }}</td>
        </tr>
        <tr>
          <td>状态</td>
          <td>{{ detail.snap ? detail.statusLabel : '未知' }}</td>
        </tr>
        <tr>
          <td>执行方式</td>
          <td>{{ detail.mode || '未记录' }}</td>
        </tr>
        <tr>
          <td>发送时间</td>
          <td>{{ detail.date ? detail.date + ' ' : '' }}{{ detail.time }}</td>
        </tr>
        <tr>
          <td>耗时</td>
          <td>{{ detail.ms }} ms</td>
        </tr>
        <tr v-if="detail.snap?.phase">
          <td>失败阶段</td>
          <td>{{ detail.snap.phase }}</td>
        </tr>
        <!-- P0·02：断言失败行展开详情（表达式 + 期望 + 实际，来自发送时断言元数据） -->
        <tr v-if="detail.meta?.failDetail?.length">
          <td>断言失败明细</td>
          <td>
            <div v-for="(f, fi) in detail.meta.failDetail" :key="fi" class="mono failDetailLine">
              {{ f }}
            </div>
          </td>
        </tr>
      </STable>
    </div>
  </article>
</template>

<style scoped>
.page :deep(.historyRows button) {
  min-height: 28px;
}
.page :deep(.historyRows button:focus-visible) {
  outline: 2px solid var(--accent);
}
@media (pointer: coarse) {
  .page :deep(.historyRows button) {
    min-height: 42px;
  }
}
@media (max-width: 760px) {
  .panel :deep(table) {
    min-width: 0;
    table-layout: fixed;
  }
  .panel :deep(td) {
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .panel :deep(td:first-child) {
    width: 35%;
  }
  .page :deep(table.historyRows),
  .page :deep(.historyRows tbody) {
    display: block;
    min-width: 0;
    width: 100%;
  }
  .page :deep(.historyRows thead) {
    display: none;
  }
  .page :deep(.historyRows tr) {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px 12px;
    padding: 12px;
    border-bottom: 1px solid var(--line);
  }
  .page :deep(.historyRows td) {
    padding: 0;
    height: auto;
    border: none;
    max-width: 100%;
    white-space: normal;
  }
  .page :deep(.historyRows td:nth-child(2)) {
    order: -2;
    width: 100%;
  }
  .page :deep(.historyRows td:nth-child(4)) {
    order: -1;
  }
  .page :deep(.historyRows td:last-child) {
    width: 100%;
  }
  .page :deep(.historyRows .row) {
    justify-content: space-between;
  }
  .page :deep(.historyRows button) {
    min-height: 42px;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .page :deep(.historyRows .icon) {
    min-width: 40px;
  }
  .page :deep(.historyRows .mono) {
    white-space: normal;
    overflow-wrap: anywhere;
  }
}

/* P0·02：历史状态徽标按断言分类上色（pass 绿 / assert-fail 橙 / unchecked 灰 / net-fail 红 / sim 紫） */
.kPass {
  color: var(--green, #16a34a);
}
.kAssertFail {
  color: var(--orange, #d97706);
}
.kUnchecked {
  color: var(--muted, #6b7280);
}
.kNetFail {
  color: var(--red, #dc2626);
}
.kSim {
  color: var(--purple, #8341c6);
}
.failDetailLine {
  margin-top: 2px;
  word-break: break-all;
}
</style>
