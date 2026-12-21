<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { FlowTrace } from './flowTrace'
import AppIcon from '@/components/icons/AppIcon.vue'
const props = defineProps<{
  traces: FlowTrace[]
  running: boolean
  paused: string
  picked: string
  summary: string
  completed: number
}>()
const emit = defineEmits<{ choose: [id: string]; resume: [single: boolean]; history: [] }>()
const open = ref(false),
  tab = ref('日志'),
  chosen = ref('')
const tabs = ['日志', '请求', '响应', '变量', '断言']
watch(
  () => props.running,
  (r) => {
    if (r) {
      open.value = true
      chosen.value = ''
      tab.value = '日志'
    }
  },
)
watch(
  () => props.paused,
  (id) => {
    if (id) open.value = true
  },
)
watch(
  () => props.picked,
  (id) => {
    if (!props.traces.some((t) => t.row.key === chosen.value && t.id === id)) chosen.value = ''
  },
)
const current = computed(
  () =>
    props.traces.find((t) => t.row.key === chosen.value) ??
    [...props.traces].reverse().find((t) => t.id === props.picked) ??
    props.traces.at(-1),
)
function select(t: FlowTrace) {
  emit('choose', t.id)
  chosen.value = t.row.key
}
</script>
<template>
  <section class="dock" aria-label="调试控制台">
    <div class="dockbar">
      <button class="wb-ghost" :aria-expanded="open" @click="open = !open">
        <AppIcon :name="open ? 'chevron-down' : 'chevron-right'" />调试控制台
      </button>
      <template v-if="paused"
        ><strong>断点暂停</strong
        ><button class="wb-btn wb-primary" @click="emit('resume', false)">继续</button
        ><button class="wb-btn" @click="emit('resume', true)">单步</button></template
      >
      <span v-else class="muted trunc">{{
        running ? '运行中 · 已完成 ' + completed + ' 项' : summary || '等待运行'
      }}</span>
      <button class="wb-ghost more" @click="emit('history')">完整报告</button>
    </div>
    <div v-if="open" class="split">
      <div class="loglist">
        <p v-if="completed > traces.length">显示最近 {{ traces.length }} 项</p>
        <button
          v-for="t in traces"
          :key="t.row.key"
          :class="{ active: t === current }"
          @click="select(t)"
        >
          <i :class="t.row.outcome"></i
          ><span class="trunc">{{ t.row.stepLabel || t.row.name }}</span
          ><small>{{ t.label }} · {{ t.row.elapsed }} ms</small>
        </button>
        <p v-if="!traces.length">尚无执行记录</p>
      </div>
      <section class="detail">
        <div class="wb-tabs">
          <button
            v-for="name in tabs"
            :key="name"
            :class="{ active: name === tab }"
            @click="tab = name"
          >
            {{ name }}
          </button>
        </div>
        <div class="insight" v-if="current" :key="current.row.key">
          <p>
            {{ current.row.method }} · {{ current.row.stepLabel || current.row.name }}　迭代
            {{ current.row.iteration + 1 }}
            <span v-if="current.row.dataRow != null">数据行 {{ current.row.dataRow + 1 }}</span>
          </p>
          <template v-if="tab === '日志'">
            <p>
              {{ current.label }}　{{ current.row.status || '' }} {{ current.row.statusText }}　{{
                current.row.elapsed
              }}
              ms
            </p>
            <p class="danger">{{ current.row.error || current.row.scriptError }}</p>
            <p v-for="(line, i) in current.row.logs" :key="i">{{ line }}</p>
          </template>
          <template v-else-if="tab === '断言'">
            <p v-for="(a, i) in current.row.assertions" :key="i" :class="{ danger: !a.pass }">
              {{ a.pass ? '通过' : '失败' }}　{{ a.name }}　{{ a.detail }}
            </p>
            <p v-if="!current.row.assertions.length">无断言结果</p>
          </template>
          <template v-else-if="tab === '变量'">
            <p v-for="(line, i) in current.variables" :key="i">{{ line }}</p>
            <p v-if="!current.variables.length">无映射输入或运行变量</p>
          </template>
          <template v-else>
            <p v-if="tab === '请求'">{{ current.row.notSent ? '未发送' : current.row.url }}</p>
            <p v-else>{{ current.row.status || '—' }} {{ current.row.statusText }}</p>
            <p class="muted">仅显示 JSON 字段路径，值已隐藏</p>
            <code v-for="path in tab === '请求' ? current.request : current.response" :key="path">{{
              path
            }}</code>
          </template>
        </div>
      </section>
    </div>
  </section>
</template>
<style scoped>
.dock {
  background: var(--bg);
  border-top: 1px solid var(--line);
  font-size: 12px;
}
.dockbar,
.loglist button {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 14px;
  height: 40px;
}
.dockbar strong {
  color: var(--accent);
  white-space: nowrap;
}
.dockbar button {
  flex: none;
  font-size: 12px;
}
.dockbar .more {
  margin-left: auto;
}
.split {
  height: clamp(130px, 25vh, 300px);
  display: grid;
  grid-template-columns: clamp(230px, 28vw, 420px) minmax(0, 1fr);
  border-top: 1px solid var(--line);
}
.loglist,
.insight {
  overflow: auto;
  min-height: 0;
  padding: 6px 12px;
}
.loglist {
  border-right: 1px solid var(--line);
}
.loglist button {
  width: 100%;
  height: 32px;
  border-radius: 6px;
  text-align: left;
}
.loglist button:hover,
.loglist button.active {
  background: var(--soft);
  color: var(--accent);
}
.loglist small {
  margin-left: auto;
  white-space: nowrap;
}
.loglist i {
  flex: none;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--muted);
}
.loglist i.passed {
  background: #0ba67a;
}
.loglist i.error,
.loglist i.failed {
  background: var(--red);
}
.loglist i.simulated {
  background: var(--accent);
}
.detail {
  min-height: 0;
  display: flex;
  flex-direction: column;
  padding: 0 12px;
}
.detail .wb-tabs {
  display: flex;
  gap: 16px;
  min-height: 34px;
  overflow: auto;
  margin: 0;
}
.detail .wb-tabs button {
  flex: none;
  font-size: 12px;
}
.insight {
  line-height: 1.8;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  padding-left: 0;
}
.insight code {
  display: block;
}
@media (max-width: 700px) {
  .split {
    grid-template-columns: 34% minmax(0, 1fr);
  }
  .loglist {
    padding: 4px;
  }
  .loglist button {
    padding: 4px;
  }
  .loglist small,
  .dockbar .more {
    display: none;
  }
  .dockbar {
    padding: 0 4px;
    gap: 4px;
  }
}
</style>
