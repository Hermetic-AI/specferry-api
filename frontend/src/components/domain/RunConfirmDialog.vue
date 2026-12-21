<script setup lang="ts">
/**
 * 集合 / 场景运行确认弹窗（F05）：运行前列出执行位置、变量环境、实际目标（按主机分组）、
 * 条数与写操作清单，用户确认后才发起请求；取消则零请求。同时提供「切到模拟执行再运行」入口。
 */
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useUi } from '@/stores/ui'
import type { ExecMode } from '@/exec/types'
import type { TargetGroup } from '@/utils/request-targets'

const props = defineProps<{
  groups: TargetGroup[]
  projectName: string
  mode: ExecMode
  modeLabel: string
  onConfirm: (mode: ExecMode) => void
  envName: string
  baseUrl: string
  totalRequests: number
  scenarioName?: string
  dataRows: number
  iterations: number
  concurrency: number
  assertPolicy: string
  notes: string[]
}>()

const ui = useUi()
const writeRows = computed(() => props.groups.flatMap(g => g.items).filter(t => t.write))
const readRows = computed(() => props.totalRequests - writeRows.value.length)

/** 环境基址主机（用于识别固定地址与环境不一致） */
const envBaseHost = computed(() => {
  try {
    return new URL(props.baseUrl).host
  } catch {
    return ''
  }
})

type GroupView = TargetGroup & { countLabel: string; fixedMismatch: boolean }

/** 按实际目标（协议+主机+端口）分组；fixed 且与环境基址主机不同时给出不一致提示 */
const groupViews = computed<GroupView[]>(() =>
  props.groups.map((g) => ({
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

let settled = false
function finish(mode?: ExecMode): void {
  if (settled) return
  settled = true
  ui.closeModal()
  if (mode) props.onConfirm(mode)
}
</script>

<template>
  <div class="runConfirm">
    <p class="sub">
      即将执行 {{ totalRequests }} 个请求{{ scenarioName ? `（场景「${scenarioName}」）` : '' }}，请确认以下信息：
    </p>
    <div class="tablebox">
      <table>
        <tbody>
          <tr><th>项目</th><td>{{ projectName }}</td></tr>
          <tr><th>执行位置</th><td>{{ modeLabel }}</td></tr>
          <tr><th>变量环境</th><td>{{ envName }} · <code class="mono">{{ baseUrl }}</code></td></tr>
          <tr>
            <th>实际目标</th>
            <td>
              <div v-for="g in groupViews" :key="g.origin" class="targetGroup">
                <button type="button" class="link" @click="toggleGroup(g.origin)">
                  {{ expanded.has(g.origin) ? '▾' : '▸' }} 实际目标
                  <code class="mono">{{ g.origin }}</code> · {{ g.countLabel }}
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
              <span v-for="({ method: m, name: n }, k) in writeRows" :key="k">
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
    <p v-if="mode === 'sim'" class="sub">
      当前为<strong>模拟执行</strong>：不会发起任何真实网络 / IPC 请求，结果标注为模拟通过，不记为真实通过。
    </p>
    <p v-else class="sub">
      真实执行会向目标环境发送请求{{ writeRows.length ? '，其中包含创建 / 更新 / 删除类写操作' : '' }}。
    </p>
    <div class="actions" style="justify-content: flex-end">
      <button type="button" class="btn" @click="finish()">取消</button>
      <button type="button" class="btn" @click="toggleList">
        {{ listOpen ? '收起请求清单' : '查看请求清单' }}
      </button>
      <button v-if="mode !== 'sim'" type="button" class="btn" @click="finish('sim')">
        <AppIcon name="circle-play" :size="15" />改用模拟
      </button>
      <button type="button" class="btn primary" @click="finish(mode)">
        <AppIcon name="play" :size="15" />运行 {{ totalRequests }} 个请求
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
