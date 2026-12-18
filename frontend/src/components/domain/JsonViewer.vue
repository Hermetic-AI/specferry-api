<script setup lang="ts">
/**
 * JSON 折叠 + 语法高亮查看器（原型 syntax() L482-518 + 折叠点击 L1337-1353）
 * 每行一段；行尾为 { 或 [ 时渲染折叠箭头；折叠时隐藏到缩进回归为止（含闭合行）。
 * 统一结构化展示入口：任意字符串会先尝试按 JSON 解析（含二次编码的 JSON 字符串），
 * 解析失败回退为纯文本展示；响应体 / SSE 帧 / Agent Card / 导出预览等共用。
 *
 * 增强：
 * - 键值筛选（仅显示命中行）与上一个 / 下一个命中
 * - 点击行选中 JSONPath，可编辑路径并复制
 * - `assertable` 时可按所选路径生成可执行断言规则（区分数字 / 字符串 / null / 字段缺失）
 */
import { computed, nextTick, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { parseJsonLoose } from '@/utils/json'
import {
  formatJsonPath,
  getByJsonPath,
  parseJsonPath,
  type JsonPathSegment,
} from '@/vars/jsonpath'

const props = withDefaults(
  defineProps<{
    value: unknown
    /** 是否允许从选中 JSON 路径生成断言规则 */
    assertable?: boolean
  }>(),
  { assertable: false },
)

const emit = defineEmits<{
  (
    e: 'assert',
    rule: {
      type: 'jsonPath'
      expr: string
      op: 'eq' | 'exists' | 'notExists'
      expected: string
      note: string
    },
  ): void
}>()

interface Token {
  text: string
  cls?: 'key' | 'str' | 'bool' | 'num'
}
interface Row {
  fold: boolean
  indent: number
  tokens: Token[]
  raw: string
  segs: JsonPathSegment[] | null
}

const TOKEN_RE = /("(?:\\.|[^"\\])*":?|true|false|null|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)/g

/** 视图数据源：结构化 JSON 或纯文本 */
const view = computed<{ kind: 'json'; value: unknown } | { kind: 'text'; text: string }>(() => {
  const v = props.value
  if (typeof v === 'string') {
    const parsed = parseJsonLoose(v)
    return parsed.ok ? { kind: 'json', value: parsed.value } : { kind: 'text', text: v }
  }
  if (v === undefined) return { kind: 'text', text: '' }
  return { kind: 'json', value: v }
})

const isText = computed(() => view.value.kind === 'text')
const plainText = computed(() => (view.value.kind === 'text' ? view.value.text : ''))

const rows = computed<Row[]>(() => {
  const current = view.value
  if (current.kind !== 'json') return []
  let pretty: string
  try {
    pretty = JSON.stringify(current.value, null, 2) ?? String(current.value)
  } catch {
    pretty = String(current.value)
  }
  const lines = pretty.split('\n')
  const out: Row[] = []
  const stack: { segs: JsonPathSegment[]; kind: 'object' | 'array'; nextIndex: number }[] = []
  for (const line of lines) {
    const trimmed = line.trim()
    const indent = (line.match(/^ */) ?? [''])[0].length
    let segs: JsonPathSegment[] | null = null
    if (trimmed.startsWith('}') || trimmed.startsWith(']')) {
      const closed = stack.pop()
      segs = closed ? closed.segs : null
      out.push({
        fold: false,
        indent,
        tokens: tokenize(line),
        raw: line,
        segs,
      })
      continue
    }
    const parent = stack.length ? stack[stack.length - 1]! : null
    const parentSegs = parent ? parent.segs : []
    let valuePart = trimmed
    if (parent && parent.kind === 'array') {
      segs = [...parentSegs, parent.nextIndex]
      parent.nextIndex++
    } else {
      const m = trimmed.match(/^"((?:\\.|[^"\\])*)":(.*)$/)
      if (m) {
        let key = m[1] ?? ''
        try {
          key = JSON.parse('"' + key + '"') as string
        } catch {
          /* keep raw */
        }
        segs = [...parentSegs, key]
        valuePart = (m[2] ?? '').trim()
      } else if (!parent) {
        segs = []
        valuePart = trimmed
      }
    }
    if (valuePart === '{') stack.push({ segs: segs ?? [], kind: 'object', nextIndex: 0 })
    else if (valuePart === '[') stack.push({ segs: segs ?? [], kind: 'array', nextIndex: 0 })
    out.push({
      fold: trimmed.endsWith('{') || trimmed.endsWith('['),
      indent,
      tokens: tokenize(line),
      raw: line,
      segs,
    })
  }
  return out
})

function tokenize(line: string): Token[] {
  return line.split(TOKEN_RE).map((v, j): Token => {
    if (!(j % 2)) return { text: v }
    return {
      text: v,
      cls: v.startsWith('"')
        ? v.endsWith(':')
          ? 'key'
          : 'str'
        : /^[tfn]/.test(v)
          ? 'bool'
          : 'num',
    }
  })
}

/** 折叠的行号集合 */
const collapsed = ref(new Set<number>())
const query = ref('')
const matchPos = ref(0)
const selectedRow = ref<number | null>(null)
const pathInput = ref('')
const feedback = ref('')
const rootEl = ref<HTMLElement | null>(null)
let feedbackTimer: ReturnType<typeof setTimeout> | undefined

function say(msg: string): void {
  feedback.value = msg
  if (feedbackTimer) clearTimeout(feedbackTimer)
  feedbackTimer = setTimeout(() => {
    feedback.value = ''
  }, 2600)
}

// 响应内容变化（重新发送/切换接口/切换帧）时重置折叠、筛选与选中状态
watch(
  () => props.value,
  () => {
    collapsed.value = new Set()
    query.value = ''
    matchPos.value = 0
    selectedRow.value = null
    pathInput.value = ''
    feedback.value = ''
  },
)

function toggleFold(i: number): void {
  if (collapsed.value.has(i)) collapsed.value.delete(i)
  else collapsed.value.add(i)
}

/** 可见性：与原型一致——被折叠祖先遮蔽的行（含其闭合行）隐藏 */
const visible = computed<boolean[]>(() => {
  const flags: boolean[] = []
  let until = -1
  rows.value.forEach((r, i) => {
    const show = i > until
    flags.push(show)
    if (show && collapsed.value.has(i)) {
      const depth = r.indent
      until = rows.value.findIndex((l, j) => j > i && l.indent <= depth)
    }
  })
  return flags
})

/** 键值筛选命中行 */
const matchIndices = computed<number[]>(() => {
  const q = query.value.trim().toLowerCase()
  if (!q) return []
  const out: number[] = []
  rows.value.forEach((r, i) => {
    if (r.raw.toLowerCase().includes(q)) out.push(i)
  })
  return out
})

const displayRows = computed<{ i: number; r: Row }[]>(() => {
  if (query.value.trim()) return matchIndices.value.map((i) => ({ i, r: rows.value[i]! }))
  const out: { i: number; r: Row }[] = []
  rows.value.forEach((r, i) => {
    if (visible.value[i]) out.push({ i, r })
  })
  return out
})

const currentMatchRow = computed<number | null>(() => {
  const list = matchIndices.value
  if (!list.length) return null
  return list[Math.min(Math.max(matchPos.value, 0), list.length - 1)] ?? null
})

watch(query, () => {
  matchPos.value = 0
  void scrollToCurrentMatch()
})

function stepMatch(dir: 1 | -1): void {
  const list = matchIndices.value
  if (!list.length) return
  matchPos.value = (Math.max(0, matchPos.value) + dir + list.length) % list.length
  void scrollToCurrentMatch()
}

async function scrollToCurrentMatch(): Promise<void> {
  const idx = currentMatchRow.value
  if (idx === null) return
  await nextTick()
  const el = rootEl.value?.querySelector(`[data-json-row="${idx}"]`)
  if (el && typeof (el as HTMLElement).scrollIntoView === 'function')
    (el as HTMLElement).scrollIntoView({ block: 'nearest' })
}

interface HitPart {
  text: string
  hit: boolean
}

function splitHit(text: string): HitPart[] {
  const q = query.value.trim()
  if (!q) return [{ text, hit: false }]
  const lower = text.toLowerCase()
  const needle = q.toLowerCase()
  const out: HitPart[] = []
  let from = 0
  for (;;) {
    const at = lower.indexOf(needle, from)
    if (at < 0) {
      if (from < text.length) out.push({ text: text.slice(from), hit: false })
      break
    }
    if (at > from) out.push({ text: text.slice(from, at), hit: false })
    out.push({ text: text.slice(at, at + q.length), hit: true })
    from = at + q.length
  }
  return out.length ? out : [{ text, hit: false }]
}

/** 点击行：选中对应 JSONPath */
function selectRow(i: number): void {
  const segs = rows.value[i]?.segs
  if (!segs) return
  selectedRow.value = i
  pathInput.value = formatJsonPath(segs)
}

async function copyPath(): Promise<void> {
  const raw = pathInput.value.trim()
  if (!raw) {
    say('请先点击一行 JSON 或输入路径')
    return
  }
  if (parseJsonPath(raw) === null) {
    say('暂不支持该路径（仅支持 $.a.b / items[0].price / [\'key\']）')
    return
  }
  try {
    await navigator.clipboard.writeText(raw)
    say('已复制路径：' + raw)
  } catch {
    say('复制失败，请手动复制输入框中的路径')
  }
}

/** 生成断言：区分数字 / 字符串 / boolean / null / 缺失 / 容器 */
function generateAssert(): void {
  if (view.value.kind !== 'json') return
  const raw = pathInput.value.trim()
  if (!raw) {
    say('请先点击一行 JSON 或输入路径')
    return
  }
  const segs = parseJsonPath(raw)
  if (segs === null) {
    say('暂不支持该路径（仅支持 $.a.b / items[0].price / [\'key\']）')
    return
  }
  const normalized = raw.startsWith('$') || raw.startsWith('[') ? raw : '$.' + raw
  const val = getByJsonPath(view.value.value, raw)
  if (val === undefined) {
    emit('assert', {
      type: 'jsonPath',
      expr: normalized,
      op: 'notExists',
      expected: '',
      note: `JSON ${normalized} 不存在`,
    })
  } else if (val === null) {
    emit('assert', {
      type: 'jsonPath',
      expr: normalized,
      op: 'eq',
      expected: '',
      note: `JSON ${normalized} 为 null`,
    })
  } else if (typeof val === 'number' || typeof val === 'string' || typeof val === 'boolean') {
    const expected = String(val)
    emit('assert', {
      type: 'jsonPath',
      expr: normalized,
      op: 'eq',
      expected,
      note: `JSON ${normalized} = ${expected}`,
    })
  } else {
    emit('assert', {
      type: 'jsonPath',
      expr: normalized,
      op: 'exists',
      expected: '',
      note: `JSON ${normalized} 存在`,
    })
  }
  say('已生成断言：' + normalized)
}
</script>

<template>
  <div v-if="isText" class="jsonPlain">{{ plainText }}</div>
  <div v-else ref="rootEl" class="jsonRoot">
    <div class="jsonBar">
      <input v-model="query" class="field jsonFilter" placeholder="筛选键 / 值…" aria-label="筛选 JSON 键值" />
      <template v-if="query.trim()">
        <span class="mute jsonCount">{{ matchIndices.length ? matchPos + 1 : 0 }}/{{ matchIndices.length }}</span>
        <button type="button" class="link" :disabled="!matchIndices.length" @click="stepMatch(-1)">上一个</button>
        <button type="button" class="link" :disabled="!matchIndices.length" @click="stepMatch(1)">下一个</button>
      </template>
      <span class="grow"></span>
      <input
        v-model="pathInput"
        class="field jsonPath"
        placeholder="点击行或输入路径，如 $.items[0].price"
        aria-label="JSON 路径"
      />
      <button type="button" class="link" @click="copyPath">复制路径</button>
      <button v-if="assertable" type="button" class="link" @click="generateAssert">生成断言</button>
    </div>
    <div v-if="feedback" class="jsonFeedback">{{ feedback }}</div>
    <div v-if="query.trim() && !matchIndices.length" class="jsonEmpty">没有匹配的行</div>
    <div class="code">
      <div
        v-for="{ i, r } in displayRows"
        :key="i"
        :data-json-row="i"
        class="jsonRow"
        :class="{
          selected: selectedRow === i,
          current: !!query.trim() && currentMatchRow === i,
          matched: !!query.trim(),
        }"
        @click="selectRow(i)"
      >
        <span
          v-if="r.fold && !query.trim()"
          class="fold"
          :class="{ shut: collapsed.has(i) }"
          title="折叠 / 展开"
          role="button"
          tabindex="-1"
          @click.stop="toggleFold(i)"
          ><AppIcon name="chevron-down" :size="13" /></span
        ><span v-else class="foldPad"></span
        ><span class="jsonLine"
          ><template v-for="(t, j) in r.tokens" :key="j"
            ><span :class="t.cls"
              ><template v-for="(seg, si) in splitHit(t.text)" :key="si"
                ><mark v-if="seg.hit">{{ seg.text }}</mark
                ><template v-else>{{ seg.text }}</template></template
              ></span
            ></template
          ></span
        >
      </div>
    </div>
  </div>
</template>

<style scoped>
.jsonPlain {
  padding: 12px 14px;
  font: 13px/1.7 var(--mono);
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
}
.jsonBar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 4px 6px;
  border-bottom: 1px solid var(--edge);
  font-size: 12px;
}
.jsonFilter {
  width: 150px;
  padding: 2px 6px;
  font-size: 12px;
}
.jsonPath {
  width: 210px;
  padding: 2px 6px;
  font-size: 12px;
  font-family: var(--mono);
}
.jsonCount {
  white-space: nowrap;
}
.jsonFeedback {
  padding: 3px 8px;
  font-size: 12px;
  color: var(--text);
  background: rgba(59, 130, 246, 0.1);
}
.jsonEmpty {
  padding: 8px 12px;
  font-size: 12px;
  color: var(--mute, #888);
}
.jsonRow {
  cursor: pointer;
  border-left: 2px solid transparent;
}
.jsonRow:hover {
  background: rgba(127, 127, 127, 0.08);
}
.jsonRow.selected {
  border-left-color: var(--accent, #3b82f6);
  background: rgba(59, 130, 246, 0.1);
}
.jsonRow.matched {
  background: rgba(250, 204, 21, 0.08);
}
.jsonRow.current {
  background: rgba(250, 204, 21, 0.28);
}
.jsonLine {
  white-space: pre;
}
.foldPad {
  display: inline-block;
  width: 18px;
}
mark {
  background: rgba(250, 204, 21, 0.65);
  color: inherit;
  padding: 0;
  border-radius: 2px;
}
</style>
