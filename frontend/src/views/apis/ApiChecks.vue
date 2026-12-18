<script setup lang="ts">
import { computed, ref, onBeforeUnmount } from 'vue'
import { useEditorApis } from '@/composables/useOnlineWorkbench'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { execModeLabel } from '@/stores/apis'
import { makeDocumentation } from '@/utils/apiDocumentation'
import {
  caseVars,
  generateSample,
  readChecks,
  type Checks,
  type EndpointCase,
} from '@/utils/endpointChecks'
import { uuidV4 } from '@/utils/onlineEdit'
import type { ApiItem } from '@/mocks/apis'

const props = defineProps<{ item: ApiItem; tab: 'cases' | 'mock' }>()
const emit = defineEmits<{ debug: [] }>()
const ui = useUi()
const session = useSession()
const apis = useEditorApis()
const key = apis.checksKey(props.item)
const data = ref(readChecks(key))
const samples = computed(() =>
  makeDocumentation(props.item).sections.filter((s) => s.title.startsWith('响应 ')),
)
const mock = ref(data.value.mock ? { ...data.value.mock } : { status: 200, body: '{}' })
function generate(i: number) {
  const section = samples.value[i]
  if (!section) return
  mock.value = {
    status: Number(section.title.match(/\b\d{3}\b/)?.[0]) || 200,
    body: generateSample(section.fields),
  }
}
if (!data.value.mock) generate(0)
function persist(next: Checks) {
  try {
    localStorage.setItem(key, JSON.stringify(next))
    data.value = next
    return true
  } catch {
    ui.toast('本机存储空间不足，无法保存')
    return false
  }
}
function saveMock(test = false) {
  try {
    const { status, body } = mock.value
    if (!Number.isInteger(status) || status < 100 || status > 599)
      return ui.toast('请输入有效的 HTTP 状态码')
    const formatted = JSON.stringify(JSON.parse(body), null, 2)
    if (formatted.length > 256000) return ui.toast('请将模拟响应精简到 25 万字以内')
    if (!persist({ ...data.value, mock: { status, body: formatted } })) return
    mock.value.body = formatted
    if (test) {
      apis.setExecMode('sim')
      emit('debug')
    } else ui.toast('已保存，选择模拟执行时使用此响应')
  } catch {
    ui.toast('请检查响应内容是否是有效的 JSON')
  }
}
const groups = ['正向', '负向', '边界值', '安全性', '其他']
const filter = ref('全部')
const term = ref('')
const list = computed(() =>
  data.value.cases.filter(
    (c) =>
      (filter.value === '全部' || filter.value === c.group) &&
      c.name.toLowerCase().includes(term.value.trim().toLowerCase()),
  ),
)
const editing = ref<EndpointCase>()
const busy = ref('')
const results = ref<Record<string, { pass: boolean; label: string }>>({})
let abort: AbortController | undefined
onBeforeUnmount(() => abort?.abort())
function startEdit(c?: EndpointCase) {
  editing.value = c
    ? { ...c }
    : {
        id: uuidV4(),
        name: '',
        status: data.value.mock?.status ?? 200,
        group: filter.value === '全部' ? '正向' : filter.value,
        contains: '',
        variables: '',
      }
}
function saveCase() {
  const c = editing.value
  if (!c || !c.name.trim()) return ui.toast('请输入用例名称')
  if (!Number.isInteger(c.status) || c.status < 100 || c.status > 599)
    return ui.toast('请输入有效的 HTTP 状态码')
  try {
    caseVars(c.variables)
  } catch {
    return ui.toast('变量需填写 JSON 对象，值支持文本、数字和布尔值')
  }
  const cases = data.value.cases.slice()
  const i = cases.findIndex((a) => a.id === c.id)
  cases[i < 0 ? cases.length : i] = { ...c, name: c.name.trim() }
  if (persist({ ...data.value, cases })) {
    delete results.value[c.id]
    editing.value = undefined
    filter.value = '全部'
    term.value = ''
  }
}
function removeCase(c: EndpointCase) {
  if (window.confirm('删除用例「' + c.name + '」？'))
    persist({ ...data.value, cases: data.value.cases.filter((a) => a.id !== c.id) })
}
async function run(cases: EndpointCase[]) {
  if (!cases.length || busy.value || apis.sending || !session.can('run')) return
  const mode = apis.execMode
  const idx = apis.current
  const env = apis.envRow[0]
  if (
    mode !== 'sim' &&
    !window.confirm(
      '将在「' +
        env +
        '」通过' +
        execModeLabel(mode) +
        '执行 ' +
        cases.length +
        ' 次 ' +
        props.item.m +
        ' 请求，继续吗？',
    )
  )
    return
  const controller = new AbortController()
  abort = controller
  try {
    for (const c of cases) {
      if (
        controller.signal.aborted ||
        apis.current !== idx ||
        apis.item() !== props.item ||
        mode !== apis.execMode ||
        apis.envRow[0] !== env ||
        !session.can('run')
      )
        break
      busy.value = c.id
      const { result, assertions, scriptError } = await apis.runOnce(idx, {
        mode,
        sharedRun: caseVars(c.variables),
        signal: controller.signal,
      })
      const reason = controller.signal.aborted
        ? '已停止'
        : result.error
          ? '请求失败'
          : scriptError
            ? '脚本失败'
            : result.status !== c.status
              ? '状态码不符'
              : c.contains && !result.body?.includes(c.contains)
                ? '未找到预期内容'
                : assertions.some((a) => !a.pass)
                  ? '断言失败'
                  : ''
      results.value[c.id] = {
        pass: !reason,
        label: [
          reason || '通过',
          result.status,
          mode === 'sim' ? '模拟' : Math.round(result.timing.total) + ' ms',
        ]
          .filter(Boolean)
          .join(' · '),
      }
    }
  } catch {
    ui.toast('用例运行中断，请检查请求配置')
  } finally {
    busy.value = ''
    abort = undefined
  }
}
</script>
<template>
  <div class="checks">
    <h1>
      {{ tab === 'cases' ? '测试用例' : 'Mock 响应' }} <small>{{ item.name }}</small>
    </h1>
    <template v-if="tab === 'mock'">
      <p v-if="apis.execKind !== 'http'">
        自定义 JSON 响应适用于 HTTP 接口。此协议可在调试页查看支持的执行方式。
      </p>
      <template v-else>
        <p>仅在「模拟执行」时使用下面的响应，调试和测试用例均不会连接业务服务器。</p>
        <div class="toolbar">
          <label
            >状态码
            <input
              v-model.number="mock.status"
              class="field"
              type="number"
              min="100"
              max="599"
              style="width: 90px"
          /></label>
          <select
            v-if="samples.length"
            class="field"
            aria-label="根据文档生成"
            value=""
            @change="
              generate(Number(($event.target as HTMLSelectElement).value))
              ;($event.target as HTMLSelectElement).value = ''
            "
          >
            <option value="" disabled>从文档生成响应</option>
            <option v-for="(s, i) in samples" :key="i" :value="i">{{ s.title }}</option>
          </select>
          <select
            v-if="item.examples?.length"
            class="field"
            aria-label="使用响应示例"
            value=""
            @change="
              (e) => {
                const t = e.target as HTMLSelectElement
                const ex = item.examples?.[Number(t.value)]
                if (ex) mock = { status: ex.status, body: ex.body }
                t.value = ''
              }
            "
          >
            <option value="" disabled>使用调试示例</option>
            <option v-for="(ex, i) in item.examples" :key="ex.id" :value="i">{{ ex.name }}</option>
          </select>
          <span class="grow"></span>
          <button class="btn" @click="saveMock()">保存 Mock</button>
          <button class="btn primary" :disabled="apis.sending" @click="saveMock(true)">
            保存并去模拟调试
          </button>
        </div>
        <textarea
          v-model="mock.body"
          class="field json"
          aria-label="Mock 响应内容"
          spellcheck="false"
        />
        <div class="toolbar">
          <small>以 JSON 格式保存在本机，请勿填入真实凭证。</small>
          <button
            v-if="data.mock"
            class="link"
            @click="persist({ cases: data.cases }) && ui.toast('已恢复默认模拟响应')"
          >
            恢复默认模拟响应
          </button>
        </div>
      </template>
    </template>
    <template v-else>
      <div class="toolbar">
        <span
          >{{ apis.envRow[0] }} ·
          {{
            apis.execMode === 'sim' && data.mock ? '自定义 Mock' : execModeLabel(apis.execMode)
          }}</span
        >
        <button class="link" @click="emit('debug')">调整调试配置</button><span class="grow"></span>
        <button class="btn" :disabled="!!busy" @click="startEdit()">＋ 添加用例</button>
        <button v-if="busy" class="btn" @click="abort?.abort()">停止运行</button>
        <button
          v-else
          class="btn primary"
          :disabled="!list.length || apis.sending || !session.can('run')"
          @click="run(list)"
        >
          运行全部 ({{ list.length }})
        </button>
      </div>
      <form v-if="editing" @submit.prevent="saveCase">
        <label
          >用例名称<input
            v-model="editing.name"
            class="field"
            required
            placeholder="如 查询有效订单"
            maxlength="100"
        /></label>
        <label
          >分组<select v-model="editing.group" class="field">
            <option v-for="g in groups" :key="g">{{ g }}</option>
          </select></label
        >
        <label
          >预期状态码<input
            v-model.number="editing.status"
            class="field"
            required
            type="number"
            min="100"
            max="599"
        /></label>
        <label
          >响应应包含<input v-model="editing.contains" class="field" placeholder="可选，输入文本"
        /></label>
        <label class="wide"
          >用例变量 · 覆盖请求中同名变量<input
            v-model="editing.variables"
            class="field"
            placeholder='例如 {"id": 1001}'
        /></label>
        <div class="toolbar wide">
          <button class="btn primary">保存用例</button
          ><button class="btn" type="button" @click="editing = undefined">取消</button>
        </div>
      </form>
      <div class="toolbar">
        <button
          v-for="g in ['全部', ...groups]"
          :key="g"
          class="group"
          :class="{ active: filter === g }"
          @click="filter = g"
        >
          {{ g }}
        </button>
        <span class="grow"></span
        ><input class="field" v-model="term" aria-label="搜索用例" placeholder="搜索用例" />
      </div>
      <div class="tableWrap">
        <table>
          <thead>
            <tr>
              <th>用例名称</th>
              <th>分组</th>
              <th>预期状态码</th>
              <th>运行结果</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="c in list" :key="c.id">
              <td>{{ c.name }}</td>
              <td>{{ c.group }}</td>
              <td>{{ c.status }}</td>
              <td :class="results[c.id]?.pass ? 'good' : results[c.id] ? 'bad' : ''">
                {{ busy === c.id ? '运行中…' : results[c.id]?.label || '未运行' }}
              </td>
              <td>
                <button
                  class="link"
                  :disabled="!!busy || !session.can('run') || apis.sending"
                  @click="run([c])"
                >
                  运行
                </button>
                <button class="link" :disabled="!!busy" @click="startEdit(c)">编辑</button>
                <button class="link" :disabled="!!busy" @click="removeCase(c)">删除</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="!list.length" class="empty">
        {{ data.cases.length ? '没有匹配的用例' : '还没有用例。添加用例来检查状态码和返回内容。' }}
      </div>
      <p>用例保存在本机，使用当前调试请求、环境和断言。请用变量代替真实凭证。</p>
    </template>
  </div>
</template>
<style scoped>
.checks {
  padding: 24px var(--pad);
  flex: 1;
  overflow: auto;
  color: var(--text);
}
h1 {
  font-size: 20px;
  line-height: 30px;
  color: var(--ink);
  margin: 0 0 12px;
}
small,
p {
  font-size: 13px;
  color: var(--muted);
  font-weight: 400;
}
p {
  margin: 14px 0;
}
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin: 18px 0;
}
.toolbar .field {
  width: auto;
  max-width: 100%;
}
.json {
  width: 100%;
  height: clamp(210px, 40vh, 560px);
  font:
    14px/1.65 Consolas,
    monospace;
  padding: 16px;
}
.group {
  padding: 6px 11px;
  border-radius: 6px;
  color: var(--text);
}
.group.active {
  background: var(--light);
  color: var(--accent);
}
form {
  background: var(--soft);
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: 12px;
  padding: 16px;
  border-radius: 9px;
}
form .field {
  margin-top: 6px;
}
.wide {
  grid-column: 1/-1;
  margin: 0;
}
.tableWrap {
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 8px;
}
table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
  white-space: nowrap;
}
th {
  background: var(--soft);
  color: var(--muted);
  font-weight: 500;
}
th,
td {
  padding: 12px;
}
td {
  border-top: 1px solid var(--line);
}
td .link {
  margin-right: 12px;
}
.good {
  color: var(--green, #138361);
}
.bad {
  color: var(--red, #c73d48);
}
</style>
