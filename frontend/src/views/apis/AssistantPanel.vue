<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { http, isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import AppIcon from '@/components/icons/AppIcon.vue'
import { openProjectRequest } from '@/composables/openProjectRequest'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'

interface Source {
  id: string
  digest: string
  kind: 'schema' | 'operation'
  title: string
  method: string
  path: string
  folder: string
}
interface AssistantContext {
  rev: number
  mode: 'agent' | 'search'
  examples: string[]
}
interface Answer {
  rev: number
  mode: AssistantContext['mode']
  answer: string
  sources: Source[]
  actions: string[]
  suggestions?: string[]
}
const ds = useDataSource()
const platform = usePlatform()
const router = useRouter()
const dialog = ref<HTMLDialogElement>()
const input = ref<HTMLTextAreaElement>()
const history = ref<HTMLElement>()
const draft = ref('')
const selected = ref('')
const focus = computed(() => ds.findOnlineById(selected.value))
const turns = ref<Array<{ question: string; result: Answer }>>([])
const pending = ref('')
const error = ref('')
const context = ref<AssistantContext>()
const checking = ref(false)
const search = computed(() => context.value?.mode === 'search')
const examples = computed(() => {
  if (search.value) return context.value?.examples ?? []
  return focus.value
    ? [
        '介绍一下这个接口，给出调用示例',
        '请求里哪些参数必填？',
        '返回值引用了哪些模型？',
        '团队场景里参数从哪里来？',
      ]
    : ['查询订单详情用哪个接口？', '哪些接口用到了 orderId？']
})
let request: AbortController | undefined

function stop() {
  request?.abort()
  request = undefined
  checking.value = false
  if (pending.value) draft.value = pending.value
  pending.value = ''
}
function reset() {
  stop()
  draft.value = ''
  turns.value = []
  error.value = ''
}
function fail(e: unknown) {
  if (isApiError(e) && [401, 403, 404, 409, 422].includes(e.status)) {
    reset()
    context.value = undefined
  }
  error.value =
    isApiError(e) && e.status === 404
      ? '当前服务端还未安装接口助手。'
      : isApiError(e)
        ? e.errors?.[0]?.message || e.message
        : '接口助手暂不可用，请稍后重试。'
}
function endpoint(projectId: string, lineId: string) {
  return `/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/assistant`
}
function activeSnapshot() {
  const snapshot = ds.onlineSnapshot.value
  if (
    ds.mode.value === 'online' &&
    snapshot &&
    snapshot.projectId === platform.projectId &&
    snapshot.lineId === platform.lineId &&
    platform.can('contract.read')
  )
    return snapshot
}
async function open(id = '') {
  stop()
  const previousMode = context.value?.mode
  if (id !== selected.value) reset()
  selected.value = id
  error.value = ''
  context.value = undefined
  dialog.value?.showModal()
  const snapshot = activeSnapshot()
  if (!snapshot) {
    error.value = '当前范围已变化，请刷新后重试。'
    return
  }
  const { projectId, lineId, rev } = snapshot
  const params = new URLSearchParams({ rev: String(rev) })
  if (id) params.set('objectId', id)
  const current = new AbortController()
  request = current
  checking.value = true
  try {
    const result = await http.get<AssistantContext>(
      endpoint(projectId, lineId) + '/context?' + params,
      { signal: current.signal, timeoutMs: 15000 },
    )
    if (current !== request) return
    if (!activeSnapshot() || result.rev !== rev || !['agent', 'search'].includes(result.mode)) {
      reset()
      error.value = '当前范围已变化，请刷新后重试。'
      return
    }
    if (previousMode && previousMode !== result.mode) reset()
    context.value = result
  } catch (e) {
    if (current === request) fail(e)
  } finally {
    if (current === request) {
      request = undefined
      checking.value = false
      void nextTick(() => input.value?.focus())
    }
  }
}
defineExpose({ open })
function suggest(example: string) {
  draft.value = example
  input.value?.focus()
}
function sourceLabel(source: Source, sources: Source[]) {
  const ambiguous = sources.some(
    (other) =>
      other.id !== source.id &&
      other.kind === source.kind &&
      other.title === source.title &&
      other.method === source.method &&
      other.path === source.path &&
      other.folder === source.folder,
  )
  return [source.folder, source.path, ambiguous ? source.id : ''].filter(Boolean).join(' · ')
}
watch(
  [
    ds.onlineContextKey,
    ds.onlineRev,
    ds.onlineRootHash,
    () => platform.can('contract.read'),
    () => platform.user?.userId,
    () => platform.projectId,
    () => platform.lineId,
  ],
  () => {
    reset()
    context.value = undefined
    selected.value = ''
    dialog.value?.close()
  },
  { flush: 'sync' },
)
onBeforeUnmount(stop)

function scroll() {
  void nextTick(() => {
    if (history.value) history.value.scrollTop = history.value.scrollHeight
  })
}
async function send() {
  const question = draft.value.trim()
  const snapshot = activeSnapshot()
  if (request || !question || !snapshot || !context.value) return
  const { projectId, lineId, rev } = snapshot
  const current = new AbortController()
  request = current
  pending.value = question
  draft.value = error.value = ''
  scroll()
  try {
    const result = await http.post<Answer>(
      endpoint(projectId, lineId) + '/ask',
      {
        question,
        rev,
        mode: context.value.mode,
        objectId: selected.value || undefined,
        previous: search.value ? [] : turns.value.slice(-3).map((t) => t.question),
      },
      { signal: current.signal, timeoutMs: 50000 },
    )
    if (current !== request) return
    if (result.rev !== rev || !activeSnapshot()) {
      reset()
      context.value = undefined
      error.value = '当前范围已变化，请刷新后重试。'
      return
    }
    turns.value = [...turns.value.slice(-9), { question, result }]
  } catch (e) {
    if (current !== request) return
    draft.value = question
    fail(e)
  } finally {
    if (request === current) {
      request = undefined
      pending.value = ''
      scroll()
      void nextTick(() => input.value?.focus())
    }
  }
}
async function visit(source: Source) {
  if (request) return
  const snapshot = activeSnapshot()
  const obj = ds.findOnlineById(source.id)
  if (
    !snapshot ||
    !obj ||
    obj.kind !== source.kind ||
    !obj.digest ||
    obj.digest !== source.digest
  ) {
    error.value = '来源已变化，请刷新项目后重新提问。'
    return
  }
  const current = new AbortController()
  request = current
  checking.value = true
  error.value = ''
  try {
    const lines = await platformApi.listLines(snapshot.projectId, current.signal)
    if (current !== request) return
    const line = lines.find((item) => item.lineId === snapshot.lineId)
    if (!activeSnapshot() || line?.rev !== snapshot.rev || line.rootHash !== snapshot.rootHash) {
      reset()
      context.value = undefined
      error.value = '来源已变化，请刷新项目后重新提问。'
      return
    }
    if (source.kind === 'schema') {
      ds.selectedModel.value = source.id
      void router.push({ path: '/models', query: { id: source.id } })
    } else if (!openProjectRequest(router, source.id, 'doc')) {
      error.value = '当前工作台无法打开该接口。'
      return
    }
    dialog.value?.close()
  } catch (e) {
    if (current === request) fail(e)
  } finally {
    if (current === request) {
      request = undefined
      checking.value = false
    }
  }
}
function keydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.isComposing && !event.shiftKey) {
    event.preventDefault()
    void send()
  }
}
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="assistant" aria-label="接口助手" @close="stop">
      <header>
        <AppIcon name="bot" :size="21" />
        <strong>接口助手</strong>
        <button class="clear" :disabled="checking || !context" @click="reset">新对话</button>
        <button class="icon" aria-label="关闭助手" @click="dialog?.close()">
          <AppIcon name="x" />
        </button>
      </header>
      <div class="scope">
        <span class="cut"
          >{{ platform.currentProject?.displayName }} / {{ platform.currentLine?.name }}</span
        >
        <span>r{{ ds.onlineRev.value }}</span>
      </div>
      <div v-if="context" class="assistant-mode">
        {{ search ? '文档检索 · 关键词' : '模型问答' }}
      </div>
      <button v-if="context && focus" class="focused" title="取消接口限定" @click="open()">
        <b>{{ focus.method }}</b><span class="cut">{{ focus.name }}</span
        ><AppIcon name="x" :size="14" />
      </button>
      <main v-if="!context" aria-live="polite">
        <span v-if="checking">正在核对分支版本和检索方式…</span>
        <button v-else class="btn" @click="open(selected)">重新加载</button>
      </main>
      <main v-else ref="history" aria-live="polite">
        <section v-if="!turns.length && !pending" class="intro">
          <template v-if="search">
            <h2>{{ focus ? '在这个接口中查找' : '检索接口和数据模型' }}</h2>
            <p>
              当前项目未启用模型。请输入名称、路径或字段名，多个关键词需同时匹配。只查找当前分支已保存的定义。
            </p>
            <small v-if="examples.length">试试这些关键词</small>
            <small v-else>当前范围暂无可用的关键词示例。</small>
          </template>
          <template v-else>
            <h2>{{ focus ? '想了解这个接口的哪些细节？' : '想找哪个接口？' }}</h2>
            <p>按名称、路径或字段查找当前分支的 HTTP 接口和数据模型。只读已保存的定义。</p>
          </template>
          <button v-for="example in examples" :key="example" @click="suggest(example)">
            {{ example }}<AppIcon name="arrow-up-right" :size="15" />
          </button>
        </section>
        <article v-for="(turn, i) of turns" :key="i">
          <div class="question">{{ turn.question }}</div>
          <details v-if="turn.result.actions.length">
            <summary>检索记录 · {{ turn.result.actions.length }} 步</summary>
            <div v-for="(step, j) in turn.result.actions" :key="j">{{ step }}</div>
          </details>
          <div class="answer">{{ turn.result.answer }}</div>
          <div v-if="turn.result.suggestions?.length" class="refs">
            <small>试试这些关键词</small>
            <button
              v-for="term in turn.result.suggestions"
              :key="term"
              :disabled="!!pending || checking"
              @click="suggest(term)"
            >
              {{ term }}
            </button>
          </div>
          <div v-if="turn.result.sources.length" class="refs">
            <small
              >{{ turn.result.mode === 'agent' ? '已读原文' : '匹配文档' }} · r{{
                turn.result.rev
              }}</small
            >
            <button
              v-for="s of turn.result.sources"
              :key="s.id"
              :disabled="!!pending || checking"
              @click="visit(s)"
            >
              <b>{{ s.method || '模型' }}</b>
              <span
                >{{ s.title }}<small>{{ sourceLabel(s, turn.result.sources) }}</small></span
              >
              <AppIcon name="arrow-up-right" :size="15" />
            </button>
          </div>
        </article>
        <div v-if="pending" role="status">
          <div class="question">{{ pending }}</div>
          正在检索当前分支…
        </div>
        <div v-if="checking" role="status">正在核对来源和访问权限…</div>
      </main>
      <footer>
        <p v-if="error" role="alert">{{ error }}</p>
        <form @submit.prevent="send">
          <textarea
            ref="input"
            v-model="draft"
            :disabled="!!pending || !context || checking"
            rows="3"
            maxlength="1500"
            aria-label="接口问题"
            :placeholder="search ? '输入关键词，按 Enter 检索' : '输入问题，Shift + Enter 换行'"
            @keydown="keydown"
          />
          <button v-if="pending" type="button" class="btn" @click="stop">停止等待</button>
          <button
            v-else
            type="submit"
            class="btn primary"
            aria-label="发送问题"
            :disabled="!draft.trim() || !context || checking"
          >
            <AppIcon name="send" :size="16" />
          </button>
        </form>
        <small v-if="context">{{
          search
            ? '不会调用模型或执行接口。请勿输入凭据。'
            : '问题和相关文档会发送给模型，请勿输入凭据。'
        }}</small>
      </footer>
    </dialog>
  </Teleport>
</template>

<style scoped>
.assistant {
  position: fixed;
  inset: 0 0 0 auto;
  margin: 0;
  width: min(456px, 100vw);
  max-width: 100vw;
  height: 100dvh;
  max-height: 100dvh;
  padding: 0;
  border: 0;
  border-left: 1px solid var(--line);
  background: var(--bg);
  color: var(--text);
  font-size: 14px;
  box-shadow: -12px 0 50px #14243c17;
}
.assistant[open] {
  display: flex;
  flex-direction: column;
}
.assistant::backdrop {
  background: #0c1a3029;
}
header,
.scope,
.focused,
.refs button,
.intro button {
  display: flex;
  align-items: center;
  gap: 9px;
}
header {
  padding: 18px 20px 6px;
  color: var(--accent);
}
strong,
h2 {
  color: var(--ink);
  font-size: 16px;
}
.clear,
.refs button svg,
.intro button svg {
  margin-left: auto;
  flex-shrink: 0;
}
.clear,
small,
details,
.scope {
  font-size: 12px;
  color: var(--muted);
}
.scope {
  padding: 0 20px 16px;
  border-bottom: 1px solid var(--line);
}
.assistant-mode {
  padding: 14px 20px 0;
  font-weight: 600;
  color: var(--accent);
}
.focused {
  margin: 12px 20px 0;
  padding: 8px 12px;
  background: var(--light);
  border-radius: 7px;
  color: var(--accent);
  min-width: 0;
}
.focused svg {
  margin-left: auto;
}
main {
  overflow: auto;
  flex: 1;
  line-height: 1.7;
  overflow-wrap: anywhere;
  padding: 20px;
}
.intro {
  margin: 3vh 0 0;
}
h2 {
  font-size: 19px;
  margin-bottom: 6px;
}
.intro p {
  color: var(--muted);
  margin: 0 0 18px;
}
.intro button,
.refs button {
  width: 100%;
  text-align: left;
  border: 1px solid var(--line);
  padding: 10px 12px;
  border-radius: 9px;
  margin: 7px 0;
  background: var(--bg);
  overflow-wrap: anywhere;
}
.intro button:hover,
.refs button:hover {
  border-color: var(--accent);
  color: var(--accent);
}
article {
  margin-bottom: 24px;
}
.question,
.answer {
  white-space: pre-wrap;
}
.question {
  border-radius: 14px 14px 3px 14px;
  padding: 10px 14px;
  background: var(--light);
  color: var(--ink);
  margin: 0 0 14px auto;
  width: fit-content;
  max-width: 92%;
}
details {
  margin-bottom: 8px;
}
summary {
  cursor: pointer;
}
.refs {
  margin-top: 14px;
}
.refs button {
  font-size: 13px;
}
.refs b {
  font: 600 12px var(--mono);
  color: var(--accent);
  flex-shrink: 0;
}
small {
  display: block;
}
footer {
  padding: 12px 18px 16px;
}
footer p {
  color: var(--orange);
  margin: 0 0 9px;
}
form {
  border: 1px solid var(--line);
  border-radius: 12px;
  display: flex;
  align-items: flex-end;
  padding: 10px;
  margin-bottom: 9px;
  gap: 6px;
}
form:focus-within {
  border-color: var(--accent);
}
textarea {
  font: inherit;
  line-height: 1.5;
  resize: none;
  background: transparent;
  border: 0;
  outline: none;
  flex: 1;
  min-width: 0;
  color: inherit;
}
</style>
