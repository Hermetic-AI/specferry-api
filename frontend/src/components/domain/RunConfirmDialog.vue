<script setup lang="ts">
/**
 * 集合 / 场景运行确认弹窗（F05）：运行前列出执行位置、变量环境、实际目标（按主机分组）、
 * 条数与写操作清单，用户确认后才发起请求；取消则零请求。同时提供「切到模拟执行再运行」入口。
 */
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import { groupTargets, resolveRequestTargets, type TargetGroup } from '@/utils/request-targets'

const props = defineProps<{
  /** 待运行接口：[下标, 方法, 名称] */
  list: [number, string, string][]
  /** 确认后回调（由 TestView 启动真实运行）；传出实际目标摘要供运行报告固化（P0·02） */
  onConfirm: (targetSummary?: string) => void
  /** 可选：由调用方在打开弹窗时快照的运行信息（缺省读当前状态） */
  envName?: string
  baseUrl?: string
  modeLabel?: string
  totalRequests?: number
  scenarioName?: string
  dataRows?: number
  iterations?: number
  /** 有限并发度（默认 1 = 顺序执行） */
  concurrency?: number
  /** 是否模拟执行（sim：零真实网络 / IPC，不记为真实通过） */
  simulated?: boolean
  /** 写操作是否已显式允许 */
  writeAllowed?: boolean
  assertPolicy?: string
  notes?: string[]
}>()

const apis = useApis()
const project = useProject()
const ui = useUi()

const execLabel = computed(
  () =>
    props.modeLabel ??
    ({ browser: '浏览器直连', proxy: '开发代理', sim: '模拟执行', agent: '本地 Agent' })[
      apis.execMode
    ],
)
const envName = computed(() => props.envName ?? project.envs[project.envIndex]?.name ?? '未选择')
const baseUrl = computed(() => props.baseUrl || project.envVar('baseUrl') || '（未配置 baseUrl）')
const writeRows = computed(() => props.list.filter(([, m]) => ['POST', 'PUT', 'PATCH', 'DELETE'].includes(m)))
const readRows = computed(() => props.list.length - writeRows.value.length)

/** 环境变量快照：baseUrl 以调用方打开弹窗时的快照优先，避免运行前切换环境造成偏差 */
const envVars = computed(() => {
  const list = (project.envs[project.envIndex ?? 0]?.vars ?? []).map((v) => ({
    key: v.key,
    value: v.value,
    enabled: v.enabled,
  }))
  const bv = (props.baseUrl || project.envVar('baseUrl') || '').trim()
  if (bv) {
    const row = { key: 'baseUrl', value: bv, enabled: true }
    const i = list.findIndex((v) => v.key === 'baseUrl')
    if (i >= 0) list[i] = row
    else list.push(row)
  }
  return list
})

/** 待运行请求的目标解析（已删除接口无 URL，无法解析，跳过；条数在提示中说明） */
const targets = computed(() =>
  resolveRequestTargets(
    props.list
      .map(([idx, method, name]) => {
        const x = idx >= 0 ? apis.items[idx] : undefined
        return { id: x?.id ?? '', name, method, url: x?.url ?? '' }
      })
      .filter((t) => t.url),
    envVars.value,
  ),
)

/** 环境基址主机（用于识别固定地址与环境不一致） */
const envBaseHost = computed(() => {
  try {
    return new URL(baseUrl.value).host
  } catch {
    return ''
  }
})

type GroupView = TargetGroup & { countLabel: string; fixedMismatch: boolean }

/** 按实际目标（协议+主机+端口）分组；fixed 且与环境基址主机不同时给出不一致提示 */
const groupViews = computed<GroupView[]>(() =>
  groupTargets(targets.value).map((g) => ({
    ...g,
    countLabel:
      `共 ${g.total} 个${g.methods.length === 1 ? ' ' + g.methods[0] : ''}` +
      `（${g.writes} 写 / ${g.reads} 读）` +
      (g.methods.length > 1 ? ` · ${g.methods.join(' / ')}` : ''),
    fixedMismatch: g.source === 'fixed' && !!envBaseHost.value && g.host !== envBaseHost.value,
  })),
)

/** 展开的分组（按 origin）；「查看请求清单」整体切换 */
const expanded = ref<Set<string>>(new Set())
const listOpen = ref(false)

function toggleGroup(origin: string): void {
  const next = new Set(expanded.value)
  if (next.has(origin)) next.delete(origin)
  else next.add(origin)
  expanded.value = next
}

function toggleList(): void {
  listOpen.value = !listOpen.value
  expanded.value = listOpen.value ? new Set(groupViews.value.map((g) => g.origin)) : new Set()
}

/**
 * 实际目标摘要（P0·02）：确认运行时随回调传出，固化进运行报告，
 * 使报告与确认框展示同一份"变量环境 + 脱敏后实际目标"口径。
 */
const targetSummary = computed(() => {
  const parts = groupViews.value.map(
    (g) => `实际目标 ${g.host} · ${g.countLabel} · ${g.source === 'fixed' ? '固定地址' : g.source === 'env' ? '来自环境变量' : '变量未解析'}`,
  )
  if (!parts.length) return ''
  return `变量环境 ${envName.value}；${parts.join('；')}`
})

function cancel(): void {
  ui.closeModal()
}

function confirm(): void {
  ui.closeModal()
  props.onConfirm(targetSummary.value)
}

/** 切到模拟执行后重新确认（写操作误发风险的兜底路径） */
function runInSim(): void {
  apis.setExecMode('sim')
  ui.toast('已切换到模拟执行，不会发出真实请求')
  ui.closeModal()
  props.onConfirm(targetSummary.value)
}
</script>

<template>
  <div class="runConfirm">
    <p class="sub">
      即将按顺序执行 {{ totalRequests ?? list.length }} 个请求{{ scenarioName ? `（场景「${scenarioName}」）` : '' }}，请确认以下信息：
    </p>
    <div class="tablebox">
      <table>
        <tbody>
          <tr><th>执行位置</th><td>{{ execLabel }}</td></tr>
          <tr><th>变量环境</th><td>{{ envName }} · <code class="mono">{{ baseUrl }}</code></td></tr>
          <tr>
            <th>实际目标</th>
            <td>
              <div v-for="g in groupViews" :key="g.origin" class="targetGroup">
                <button type="button" class="link" @click="toggleGroup(g.origin)">
                  {{ expanded.has(g.origin) ? '▾' : '▸' }} 实际目标
                  <code class="mono">{{ g.host }}</code> · {{ g.countLabel }}
                </button>
                <span v-if="g.fixedMismatch" class="targetWarn">该请求使用固定地址，未使用环境基址</span>
                <span v-else-if="g.source === 'unresolved'" class="targetWarn">运行时确定/变量未解析，运行前请复核</span>
                <div v-if="expanded.has(g.origin)" class="targetItems">
                  <div v-for="(t, ti) in g.items" :key="ti" class="targetItem">
                    <span class="method" :class="t.method">{{ t.method }}</span>
                    <span>{{ t.name }}</span>
                  </div>
                </div>
              </div>
              <span v-if="!groupViews.length" class="mute">（待运行请求均无可解析目标，如关联接口已删除）</span>
            </td>
          </tr>
          <tr><th>只读请求</th><td>{{ readRows }} 个</td></tr>
          <tr><th>写操作</th><td>
            <template v-if="writeRows.length">
              {{ writeRows.length }} 个：
              <span v-for="([, m, n], k) in writeRows" :key="k">
                <span class="method" :class="m">{{ m }}</span> {{ n }}<template v-if="k < writeRows.length - 1">、</template>
              </span>
            </template>
            <template v-else>无</template>
          </td></tr>
          <tr v-if="dataRows"><th>数据驱动</th><td>{{ dataRows }} 行数据 · 迭代 {{ iterations ?? 1 }} 次</td></tr>
          <tr v-else-if="(iterations ?? 1) > 1"><th>迭代次数</th><td>{{ iterations }} 次</td></tr>
          <tr v-if="(concurrency ?? 1) > 1"><th>有限并发</th><td>{{ concurrency }}（数据行 / 迭代之间并发，行内步骤顺序）</td></tr>
          <tr v-if="assertPolicy"><th>断言失败</th><td>{{ assertPolicy }}</td></tr>
        </tbody>
      </table>
    </div>
    <p v-for="(n, i) in notes ?? []" :key="i" class="sub" style="margin-bottom: 0">提示：{{ n }}</p>
    <p v-if="simulated" class="sub">
      当前为<strong>模拟执行</strong>：不会发起任何真实网络 / IPC 请求，结果标注为模拟通过，不记为真实通过。
    </p>
    <p v-else class="sub">
      真实执行会向目标环境发送请求{{ writeRows.length ? '，其中包含创建 / 更新 / 删除类写操作' : '' }}。
      <template v-if="writeRows.length && writeAllowed === false">
        当前未显式允许写操作，确认后将因校验不通过而不会执行。
      </template>
    </p>
    <div class="actions" style="justify-content: flex-end">
      <button type="button" class="btn" @click="cancel">取消</button>
      <button type="button" class="btn" @click="toggleList">
        {{ listOpen ? '收起请求清单' : '查看请求清单' }}
      </button>
      <button v-if="!simulated" type="button" class="btn" @click="runInSim">
        <AppIcon name="circle-play" :size="15" />改用模拟
      </button>
      <button type="button" class="btn primary" @click="confirm">
        <AppIcon name="play" :size="15" />运行 {{ totalRequests ?? list.length }} 个请求
      </button>
    </div>
  </div>
</template>

<style scoped>
.runConfirm table {
  width: 100%;
}
.runConfirm th {
  text-align: left;
  width: 90px;
  white-space: nowrap;
}
.runConfirm td {
  word-break: break-all;
}
.targetGroup {
  margin: 2px 0;
}
.targetWarn {
  display: inline-block;
  margin-left: 6px;
  color: var(--orange, #d97706);
  font-size: 12px;
}
.targetItems {
  margin: 2px 0 4px;
}
.targetItem {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 2px 0 2px 14px;
  font-size: 12px;
}
</style>
