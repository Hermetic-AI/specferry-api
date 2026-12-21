<script setup lang="ts">
/**
 * 流式帧查看器（SSE / WS / A2A）：
 * - 左侧帧列表实时追加（序号 / 到达时刻 / 事件名 / JSON 摘要），跟随最新可开关；
 * - 右侧帧详情同时展示：提取到的 SSE 字段与原文（event/data/id/retry）、data 内 JSON 结构（JsonViewer 折叠展示）；
 * - 非 SSE 协议（WS / A2A）同样保留消息帧列表，消息为 JSON 时自动结构化展示。
 */
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import type { StreamFrame } from '@/stores/apis'
import { compactPreview, parseJsonLoose } from '@/utils/json'

const props = defineProps<{
  frames: StreamFrame[]
  /** 是否 SSE 事件流（SSE 协议或 HTTP 响应自动识别） */
  sse?: boolean
  streaming?: boolean
  /** F14：预览被截断，显示完整下载入口（独立通道，不写入快照） */
  truncated?: boolean
  /** F14：完整下载状态 */
  downloadState?: { status: string; message?: string }
  downloadBlockReason?: string
}>()

const emit = defineEmits<{ download: [] }>()

interface FrameInfo {
  json: boolean
  value?: unknown
  typeLabel: string
  preview: string
}

const infoCache = new WeakMap<StreamFrame, FrameInfo>()

function typeLabelOf(value: unknown): string {
  if (Array.isArray(value)) return `JSON · 数组(${value.length})`
  if (value && typeof value === 'object')
    return `JSON · 对象(${Object.keys(value as Record<string, unknown>).length} 键)`
  if (value === null) return 'JSON · null'
  return 'JSON · ' + typeof value
}

function infoOf(f: StreamFrame): FrameInfo {
  const hit = infoCache.get(f)
  if (hit) return hit
  const parsed = parseJsonLoose(f.data)
  const info: FrameInfo = parsed.ok
    ? {
        json: true,
        value: parsed.value,
        typeLabel: typeLabelOf(parsed.value),
        preview: compactPreview(parsed.value),
      }
    : { json: false, typeLabel: '文本', preview: compactPreview(f.data) }
  infoCache.set(f, info)
  return info
}

const selectedSeq = ref<number | null>(null)
const follow = ref(true)
const listEl = ref<HTMLElement | null>(null)
const query = ref('')
const onlyJson = ref(false)

/** 帧列表筛选（事件名 / 序号 / 数据内容 / 摘要匹配；仅看可解析为 JSON 的帧） */
const filtered = computed<StreamFrame[]>(() => {
  const q = query.value.trim().toLowerCase()
  if (!q && !onlyJson.value) return props.frames
  return props.frames.filter((f) => {
    const info = infoOf(f)
    if (onlyJson.value && !info.json) return false
    if (!q) return true
    return (
      String(f.seq) === q ||
      (f.event || '').toLowerCase().includes(q) ||
      info.preview.toLowerCase().includes(q) ||
      f.data.toLowerCase().includes(q)
    )
  })
})

const lastSeq = computed(() => filtered.value[filtered.value.length - 1]?.seq ?? 0)
const selected = computed<StreamFrame | null>(() => {
  const list = props.frames
  if (!list.length) return null
  return list.find((f) => f.seq === selectedSeq.value) ?? list[list.length - 1] ?? null
})
const selInfo = computed<FrameInfo | null>(() => (selected.value ? infoOf(selected.value) : null))

interface SseLine {
  field?: string
  value?: string
  raw: string
}

/** SSE 原文按字段拆行（field / value 着色，未知字段原样展示） */
const detailLines = computed<SseLine[]>(() => {
  const f = selected.value
  if (!f) return []
  return f.raw.split('\n').map((line) => {
    if (!line) return { raw: line }
    if (line.startsWith(':')) return { field: ':', value: line.slice(1), raw: line }
    const ci = line.indexOf(':')
    if (ci <= 0) return { raw: line }
    const field = line.slice(0, ci)
    if (field !== 'event' && field !== 'data' && field !== 'id' && field !== 'retry')
      return { raw: line }
    let value = line.slice(ci + 1)
    if (value.startsWith(' ')) value = value.slice(1)
    return { field, value, raw: line }
  })
})

function pad(seq: number): string {
  return String(seq).padStart(3, '0')
}

function dirLabel(name: string): string {
  if (name === 'send') return '发送'
  if (name === 'recv') return '接收'
  if (name === 'close') return '关闭'
  return name || '消息'
}

function scrollToBottom(): void {
  void nextTick(() => {
    const el = listEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function selectFrame(f: StreamFrame): void {
  selectedSeq.value = f.seq
  follow.value = f.seq === lastSeq.value
}

function followLatest(): void {
  follow.value = true
  const list = filtered.value
  selectedSeq.value = list[list.length - 1]?.seq ?? null
  scrollToBottom()
}

watch(
  () => props.frames,
  (list) => {
    follow.value = true
    const visible = filtered.value
    selectedSeq.value =
      visible[visible.length - 1]?.seq ?? list[list.length - 1]?.seq ?? null
    scrollToBottom()
  },
  { immediate: true },
)

watch([lastSeq, query, onlyJson], () => {
  const list = filtered.value
  const target = list[list.length - 1]
  if (!target) return
  if (follow.value || !list.some((f) => f.seq === selectedSeq.value)) {
    selectedSeq.value = target.seq
    scrollToBottom()
  }
})

onMounted(() => {
  if (!selectedSeq.value && lastSeq.value) selectedSeq.value = lastSeq.value
  scrollToBottom()
})
</script>

<template>
  <div class="streamViewer">
    <div class="streamBar">
      <span class="liveDot" :class="{ on: streaming }"></span>
      <strong>{{ sse ? 'SSE 事件流' : '事件流' }}</strong>
      <span class="badge">
        {{ filtered.length === frames.length ? frames.length : filtered.length + '/' + frames.length }}
        帧
      </span>
      <span v-if="streaming" class="mute liveText">实时接收中…</span>
      <span v-else-if="frames.length" class="mute">已结束</span>
      <span class="grow"></span>
      <label class="frameSearch" title="按事件名 / 序号 / 内容搜索帧">
        <AppIcon name="search" :size="13" />
        <input
          v-model="query"
          type="search"
          placeholder="搜索帧…"
          aria-label="搜索事件帧"
          spellcheck="false"
        />
      </label>
      <button
        type="button"
        class="followBtn"
        :class="{ active: onlyJson }"
        :title="onlyJson ? '当前仅显示可解析为 JSON 的帧' : '只显示可解析为 JSON 的帧'"
        :aria-pressed="onlyJson"
        @click="onlyJson = !onlyJson"
      >
        <AppIcon name="braces" :size="13" />仅 JSON
      </button>
      <button
        type="button"
        class="followBtn"
        :class="{ active: follow }"
        :title="follow ? '正在自动选中并滚动到最新帧' : '点击恢复跟随最新帧'"
        @click="followLatest"
      >
        <AppIcon name="activity" :size="13" />跟随最新
      </button>
    </div>

    <div v-if="truncated" class="dlbar">
      <AppIcon name="download" :size="13" />
      <span>响应流已截断，下载响应预览只保存已收到的部分。{{ downloadBlockReason }}</span>
      <button
        type="button"
        class="dlbtn"
        :disabled="!!downloadBlockReason || downloadState?.status === 'running'"
        @click="emit('download')"
      >
        {{ downloadState?.status === 'running' ? '重新请求中…' : '重新请求完整内容' }}
      </button>
      <span v-if="downloadState?.message" class="dlmsg" :class="{ err: downloadState?.status === 'error' }">
        {{ downloadState.message }}
      </span>
    </div>

    <div class="streamSplit">
      <!-- 左侧：帧时间线（实时追加） -->
      <div ref="listEl" class="frameList" role="list" aria-label="事件帧列表">
        <button
          v-for="f in filtered"
          :key="f.seq"
          type="button"
          role="listitem"
          class="frameRow"
          :class="{ active: selected?.seq === f.seq }"
          :title="infoOf(f).preview"
          @click="selectFrame(f)"
        >
          <span class="seq">#{{ pad(f.seq) }}</span>
          <code class="ftime">{{ f.time }}</code>
          <span class="evTag">{{ sse ? f.event : dirLabel(f.event) }}</span>
          <span class="fprev">{{ infoOf(f).preview }}</span>
          <span v-if="infoOf(f).json" class="jsonTag">JSON</span>
        </button>
        <div v-if="!filtered.length" class="empty">
          {{
            frames.length
              ? '无匹配的帧（试试清空搜索或关闭「仅 JSON」）'
              : streaming
                ? '等待事件帧…'
                : '暂无事件帧'
          }}
        </div>
      </div>

      <!-- 右侧：选中帧详情 -->
      <div v-if="selected" class="frameDetail">
        <div class="detailHead">
          <span class="badge">#{{ pad(selected.seq) }}</span>
          <code class="ftime">{{ selected.time }}</code>
          <span v-if="selected.deltaMs !== undefined" class="mute">+{{ selected.deltaMs }} ms</span>
          <span class="grow"></span>
          <span class="evTag">{{ sse ? selected.event : dirLabel(selected.event) }}</span>
        </div>

        <div class="detailBody">
          <!-- SSE 提取字段（event / id / retry / data 长度） -->
          <div v-if="sse" class="sseMeta">
            <div class="metaItem">
              <span>event</span><code>{{ selected.event || 'message' }}</code>
            </div>
            <div class="metaItem">
              <span>id</span><code>{{ selected.id || '—' }}</code>
            </div>
            <div class="metaItem">
              <span>retry</span>
              <code>{{ selected.retryMs !== undefined ? selected.retryMs + ' ms' : '—' }}</code>
            </div>
            <div class="metaItem">
              <span>data</span><code>{{ selected.data.length }} 字符</code>
            </div>
          </div>

          <!-- SSE 原文格式 -->
          <div v-if="sse" class="block">
            <div class="blockTitle">SSE 格式</div>
            <div class="sseRaw" aria-label="SSE 原文">
              <div v-for="(l, i) in detailLines" :key="i" class="sseLine">
                <template v-if="l.field">
                  <span class="sseField">{{ l.field }}</span
                  ><span class="sseColon">:</span> <span class="sseVal">{{ l.value }}</span>
                </template>
                <template v-else>{{ l.raw }}</template>
              </div>
            </div>
          </div>

          <!-- 帧数据 JSON 结构 -->
          <div class="block">
            <div class="blockTitle">
              <span>{{ sse ? 'JSON 结构（data 解析）' : '消息内容' }}</span>
              <span v-if="selInfo?.json" class="typeTag">{{ selInfo.typeLabel }}</span>
            </div>
            <JsonViewer v-if="selInfo?.json" :value="selInfo?.value" />
            <pre v-else class="frameText">{{ selected.data }}</pre>
          </div>
        </div>
      </div>

      <div v-else class="frameDetail empty">
        {{ streaming ? '等待事件帧…' : '暂无可查看的事件帧' }}
      </div>
    </div>
  </div>
</template>

<style scoped>
.streamViewer {
  flex: 1;
  min-height: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.streamBar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 5px 10px;
  flex: none;
  font-size: 12px;
  background: var(--soft);
  border-bottom: 1px solid var(--line);
}
.frameSearch {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--bg);
  color: var(--muted);
}
.frameSearch:focus-within {
  border-color: var(--accent);
}
.frameSearch input {
  width: 120px;
  border: 0;
  outline: none;
  background: transparent;
  color: var(--text);
  font-size: 12px;
}
.liveDot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--faint);
  flex: none;
}
.liveDot.on {
  background: var(--green, #16a34a);
  animation: ssePulse 1.2s ease-in-out infinite;
}
@keyframes ssePulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.35;
  }
}
.liveText {
  color: var(--accent);
}
.followBtn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 5px;
  font-size: 12px;
  color: var(--muted);
  background: transparent;
}
.followBtn:hover {
  background: var(--hover);
}
.followBtn.active {
  color: var(--accent);
  background: var(--light);
}
.streamSplit {
  flex: 1;
  min-height: 0;
  display: flex;
  overflow: hidden;
}
.dlbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 10px;
  font-size: 12px;
  background: var(--soft);
  border-bottom: 1px solid var(--line);
  color: var(--muted);
  flex: none;
}
.dlbtn {
  padding: 2px 9px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--bg);
  color: var(--accent);
  font-size: 12px;
}
.dlbtn:disabled {
  opacity: 0.55;
}
.dlmsg.err {
  color: var(--red, #dc2626);
}
.frameList {
  width: 330px;
  min-width: 220px;
  flex: none;
  overflow: auto;
  border-right: 1px solid var(--line);
  padding: 2px 0;
}
.frameRow {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 7px 10px;
  text-align: left;
  border: 0;
  border-bottom: 1px solid var(--line);
  background: transparent;
  color: var(--text);
  font-size: 12px;
  cursor: pointer;
}
.frameRow:hover {
  background: var(--hover);
}
.frameRow.active {
  background: var(--light);
  color: var(--accent);
}
.seq {
  font: 11px var(--mono);
  color: var(--faint);
  flex: none;
}
.ftime {
  font: 11px var(--mono);
  color: var(--muted);
  white-space: nowrap;
  flex: none;
}
.evTag {
  font: 11px var(--mono);
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--hover);
  color: var(--purple, #8341c6);
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: none;
}
.frameRow.active .evTag {
  background: var(--bg);
}
.fprev {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--mono);
  font-size: 11px;
  color: var(--muted);
}
.jsonTag {
  flex: none;
  font-size: 10px;
  line-height: 1.5;
  padding: 0 4px;
  border-radius: 4px;
  color: var(--green, #16a34a);
  background: rgba(22, 163, 74, 0.12);
}
.frameDetail {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.frameDetail.empty {
  align-items: center;
  justify-content: center;
  color: var(--muted);
  font-size: 13px;
}
.detailHead {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--line);
  flex: none;
  font-size: 12px;
}
.detailBody {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 10px 12px 16px;
}
.sseMeta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 18px;
  margin-bottom: 10px;
  font-size: 12px;
}
.metaItem {
  display: flex;
  align-items: baseline;
  gap: 6px;
}
.metaItem > span {
  color: var(--muted);
}
.metaItem code {
  font-family: var(--mono);
  color: var(--ink);
  word-break: break-all;
}
.block {
  margin-bottom: 14px;
}
.blockTitle {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--muted);
}
.typeTag {
  font-size: 10px;
  font-weight: 400;
  padding: 1px 5px;
  border-radius: 4px;
  color: var(--accent);
  background: var(--light);
}
.sseRaw {
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--soft);
  font: 12px/1.65 var(--mono);
  color: var(--text);
  max-height: 220px;
  overflow: auto;
}
.sseLine {
  white-space: pre-wrap;
  word-break: break-all;
}
.sseField {
  color: var(--accent);
}
.sseColon {
  color: var(--faint);
}
.sseVal {
  color: var(--string);
}
.frameText {
  margin: 0;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--soft);
  font: 12px/1.65 var(--mono);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 240px;
  overflow: auto;
}
.detailBody :deep(.code) {
  padding: 0 0 4px;
  font-size: 12.5px;
}
@media (max-width: 760px) {
  .streamSplit {
    flex-direction: column;
  }
  .frameList {
    width: 100%;
    max-height: 34%;
    border-right: 0;
    border-bottom: 1px solid var(--line);
  }
}
</style>
