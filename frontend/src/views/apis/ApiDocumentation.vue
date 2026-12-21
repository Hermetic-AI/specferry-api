<script setup lang="ts">
import { useDefinitionDrafts } from '@/stores/definitionDrafts'
import { computed, ref, watch, nextTick } from 'vue'
import { renderDescription } from '@/utils/docMarkdown'
import DescriptionEditor from '@/components/domain/DescriptionEditor.vue'
import DocReader from '@/components/domain/DocReader.vue'
import { onlineActions, writing } from '@/composables/onlineActions'
import { useEditorApis } from '@/composables/useOnlineWorkbench'
import { httpMethods, type ApiItem } from '@/mocks/apis'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import {
  fieldKeys,
  makeDocumentation,
  syncFieldDescriptions,
  paramNames,
} from '@/utils/apiDocumentation'
import {
  applyLocalDocumentation,
  appendExample,
  withExamples,
  draftFrom,
  isParameter,
  matchPath,
  newParameter,
  prepareDraft,
  scalarTypes,
  type DocumentationDraft,
} from '@/utils/documentationEdit'
import AppIcon from '@/components/icons/AppIcon.vue'

const props = defineProps<{ item: ApiItem; editing?: boolean; readonly?: boolean }>()
const emit = defineEmits<{ saved: []; edit: [] }>()
const uploading = ref(false)
async function editNote(sectionIndex = -1, fieldIndex = 0) {
  const section = doc.value.sections[sectionIndex]
  const field = section?.fields[fieldIndex]
  emit('edit')
  await nextTick()
  let input: HTMLElement | null | undefined
  if (section && field) {
    if (isParameter(section)) {
      const i = draft.value?.parameters.findIndex(
        (p) => paramNames[p.where] === section.title && p.name === field.name,
      )
      input = document.querySelectorAll<HTMLElement>(
        '.apiDocumentation .parameterGrid input[placeholder="填写说明"]',
      )[i ?? -1]
    } else {
      const i = doc.value.sections.slice(0, sectionIndex).filter((s) => !isParameter(s)).length
      input = document.getElementById('note-' + i + '-' + fieldIndex)
    }
  }
  ;(input ?? document.getElementById('api-description'))?.focus()
}
const editor = useEditorApis()
const source = useDataSource()
const platform = usePlatform()
const session = useSession()
const ui = useUi()
const team = computed(() => source.mode.value === 'online')
const canEdit = computed(
  () =>
    !props.readonly &&
    (team.value
      ? platform.can('contract.write') && platform.can('manual.write')
      : session.can('design')),
)
const editable = computed(() => props.editing && canEdit.value)
const doc = computed(() => makeDocumentation(props.item))
const draft = ref<DocumentationDraft>()
const sample = ref('')
const target = ref('response')
const code = ref('200')
const addBox = ref<HTMLDetailsElement>()
const content = computed(() =>
  editable.value && draft.value
    ? {
        ...doc.value,
        sections: withExamples(
          doc.value.sections.filter((s) => !isParameter(s)),
          draft.value,
        ),
      }
    : doc.value,
)
const notes = ref<string[][]>([])
const drafts = useDefinitionDrafts()
const key = drafts.key(props.item.id)
const base = ref('')
const digest = ref<string>()
const saveError = ref('')
const currentDigest = computed(() => team.value && props.item.id
  ? source.findOnlineById(props.item.id)?.digest : undefined)
const conflict = computed(() => team.value && digest.value !== currentDigest.value)
function state() {
  if (!draft.value) return
  return { draft: draft.value, notes: notes.value, sample: sample.value, target: target.value, code: code.value }
}
function load(reset = false) {
  if (reset) drafts.entries.delete(key)
  const saved = drafts.entries.get(key)
  sample.value = saved?.state.sample ?? ''
  target.value = saved?.state.target ?? 'response'
  code.value = saved?.state.code ?? '200'
  saveError.value = saved?.error ?? ''
  draft.value = editable.value ? saved?.state.draft ?? draftFrom(props.item, doc.value) : undefined
  if (!saved && draft.value && httpMethods.includes(draft.value.method)) matchPath(draft.value)
  notes.value = saved?.state.notes ?? content.value.sections.map(section => section.fields.map(f => f.description))
  base.value = saved?.base ?? JSON.stringify(state() ?? null)
  digest.value = saved ? saved.digest : currentDigest.value
}
watch(editable, () => load(), {immediate:true})
watch([state, saveError, digest], () => {
  const value = state()
  if (!value || !props.item.id || key !== drafts.key(props.item.id)) return
  if (base.value === JSON.stringify(value) && !saveError.value) drafts.entries.delete(key)
  else drafts.entries.set(key, { id: props.item.id, scope: drafts.scope, state:value,
    base:base.value, digest:digest.value, error:saveError.value })
}, {deep:true})
watch(currentDigest, () => {
  if (!writing.value && !drafts.entries.has(key)) load()
})
async function refresh() {
  await source.refreshOnline()
  saveError.value = source.onlineError.value || (conflict.value ? '项目定义已经变化，请核对后再保存。' : '已重新读取，可以重试保存。')
}
function acceptVersion() {
  digest.value = currentDigest.value
  saveError.value = '已选择以当前版本为基础。请检查草稿，确认后再保存。'
}

function addSample() {
  if (!draft.value) return
  if (target.value === 'request' && ['GET', 'HEAD'].includes(draft.value.method))
    return ui.toast('当前方法不发送请求体')
  const byTitle = new Map(content.value.sections.map((s, i) => [s.title, notes.value[i]]))
  const error = appendExample(
    draft.value,
    doc.value,
    target.value === 'request' ? 'request' : code.value,
    sample.value,
  )
  if (error) return ui.toast(error)
  notes.value = content.value.sections.map(
    (s) => byTitle.get(s.title) ?? s.fields.map((f) => f.description),
  )
  sample.value = ''
  if (addBox.value) addBox.value.open = false
  ui.toast('已生成字段，可在下方填写说明后保存文档')
}

async function save() {
  if (
    uploading.value ||
    !editable.value ||
    !draft.value ||
    editor.item() !== props.item ||
    writing.value
  )
    return
  if (sample.value.trim()) return ui.toast('请先生成字段，或清空示例后再保存')
  const item = props.item
  const changes = draft.value
  const error = prepareDraft(changes)
  if (error) {
    saveError.value = error
    return
  }
  for (const [i, section] of content.value.sections.entries()) {
    const keys = fieldKeys(section)
    section.fields.forEach((field, j) => {
      const next = notes.value[i]?.[j]
      if (next !== undefined && next !== field.description)
        changes.fieldDescriptions[keys[j]!] = next.trim()
    })
  }
  if (team.value) {
    if (!item.id || conflict.value) return
    const submitted = JSON.stringify(state())
    if (!(await onlineActions().saveDocumentation(item.id, changes))) {
      saveError.value = (ui.message || '未能确认保存结果') + '。草稿仍在当前窗口，请重新读取后核对。'
      return
    }
    if (submitted !== JSON.stringify(state())) {
      saveError.value = '保存期间有新的输入，请核对后再次保存。'
      return
    }
    drafts.entries.delete(key)
    if (editor.item().id !== item.id || drafts.key(item.id) !== key) return
  } else {
    const previousMethod = item.m
    applyLocalDocumentation(item, changes, doc.value)
    syncFieldDescriptions(item)
    if (previousMethod !== item.m) editor.setMethod(item.m)
    editor.edit()
    editor.save()
    drafts.entries.delete(key)
  }
  draft.value = undefined
  emit('saved')
}
</script>
<template>
  <div class="apiDocumentation">
    <div v-if="editable" class="saveBar">
      <span>{{ team ? '团队定义 · 不提交调试值和凭据' : '编辑接口 · 本机' }}</span>
      <button v-if="drafts.entries.has(key)" class="link" :disabled="writing" @click="load(true)">丢弃草稿</button>
      <button
        type="button"
        class="btn primary"
        data-save-document
        :disabled="writing || uploading || conflict"
        @click="save"
      >
        {{ writing ? '保存中…' : '保存文档' }}
      </button>
    </div>
    <div v-else-if="editing" class="saveBar">当前账号没有文档编辑权限</div>
    <div v-if="editable && (saveError || conflict)" class="notice" role="alert">
      {{ saveError }}
      <button v-if="team" class="link" :disabled="writing" @click="refresh">重新读取项目</button>
      <template v-if="conflict && currentDigest">
        <p>团队版本已更新。草稿中的定义会覆盖同名字段，请先对照最新内容。</p>
        <details><summary>查看团队当前定义</summary><DocReader :doc="doc" /></details>
        <button class="link" @click="acceptVersion">已核对，保留草稿继续编辑</button>
      </template>
    </div>
    <DocReader :doc="content" :key="item.id">
      <template v-if="draft" #heading>
        <label
          >接口名称<input v-model="draft.name" placeholder="填写接口名称" aria-label="接口名称"
        /></label>
        <div v-if="httpMethods.includes(draft.method)" class="requestLine">
          <select v-model="draft.method" aria-label="请求方法">
            <option v-for="method in httpMethods" :key="method">{{ method }}</option>
          </select>
          <input
            v-model="draft.path"
            aria-label="接口路径"
            placeholder="/orders/{id}"
            @input="matchPath(draft)"
          />
        </div>
        <p v-else>{{ doc.method }} {{ doc.path }}</p>
      </template>
      <template v-if="draft" #description>
        <DescriptionEditor v-model="draft.description" v-model:busy="uploading" />
        <div class="parameters">
          <h2>请求参数与请求头</h2>
          <button type="button" class="plain" @click="draft.parameters.push(newParameter())">
            <AppIcon name="plus" />添加参数
          </button>
        </div>
        <div v-if="draft.parameters.length" class="parameterGrid">
          <div class="paramRow legend">
            <span>参数名</span><span>位置</span><span>类型</span><span>必填</span><span>说明</span>
          </div>
          <div v-for="(p, index) in draft.parameters" :key="index" class="paramRow">
            <input
              v-model="p.name"
              aria-label="参数名"
              :readonly="p.where === 'path'"
              placeholder="参数名"
            />
            <select v-model="p.where" aria-label="参数位置" :disabled="p.where === 'path'">
              <option v-if="p.where === 'path'" value="path">Path</option>
              <option value="query">Query</option>
              <option value="header">Header</option>
              <option value="cookie">Cookie</option>
            </select>
            <select
              v-model="p.type"
              aria-label="参数类型"
              :disabled="!scalarTypes.includes(p.type)"
            >
              <option v-if="!scalarTypes.includes(p.type)">{{ p.type }}</option>
              <option v-for="t in scalarTypes" :key="t">{{ t }}</option>
            </select>
            <input
              type="checkbox"
              v-model="p.required"
              :disabled="p.where === 'path'"
              :aria-label="p.name + ' 必填'"
            />
            <input
              v-model="p.description"
              :aria-label="p.name + ' 的说明'"
              placeholder="填写说明"
            />
            <button
              v-if="p.where !== 'path'"
              type="button"
              :aria-label="'删除参数 ' + p.name"
              @click="draft.parameters.splice(index, 1)"
            >
              <AppIcon name="trash-2" />
            </button>
          </div>
        </div>
        <p class="help">在路径中使用 {id} 自动添加路径参数。请求头的值可在调试页填写。</p>
        <details v-if="httpMethods.includes(draft.method)" class="fromSample" ref="addBox" :open="!!sample">
          <summary>从 JSON 示例添加字段</summary>
          <div class="requestLine">
            <select v-model="target" aria-label="示例用途">
              <option value="response">返回响应</option>
              <option v-if="!['GET', 'HEAD'].includes(draft.method)" value="request">请求体</option>
            </select>
            <input
              v-if="target === 'response'"
              v-model="code"
              aria-label="响应状态码"
              maxlength="3"
              style="width: 85px"
            />
          </div>
          <textarea
            v-model="sample"
            aria-label="字段示例"
            rows="4"
            placeholder='例如 {"data":[{"cityName":"杭州"}]}'
          />
          <div class="parameters">
            <p class="help">只提取字段和类型，数组取第一项。示例值不会保存。</p>
            <button type="button" class="btn" :disabled="!sample.trim()" @click="addSample">
              生成字段
            </button>
          </div>
        </details>
      </template>
      <template v-else-if="!editable && canEdit" #description>
        <div v-if="doc.description" class="docProse" v-html="renderDescription(doc.description)" />
        <button type="button" class="plain editDescription" @click="editNote()">
          <AppIcon name="pencil" :size="13" />{{
            doc.description ? '编辑接口说明' : '添加接口说明'
          }}
        </button>
      </template>
      <template v-if="canEdit" #field="{ sectionIndex, fieldIndex, field }">
        <input
          v-if="editable && notes[sectionIndex]"
          :id="'note-' + sectionIndex + '-' + fieldIndex"
          v-model="notes[sectionIndex]![fieldIndex]"
          :aria-label="field.name + ' 的说明'"
          placeholder="填写说明"
        />
        <button
          v-else-if="!isParameter(doc.sections[sectionIndex]!) || !field.depth"
          type="button"
          class="editNote"
          :aria-label="'编辑 ' + field.name + ' 的说明'"
          @click="editNote(sectionIndex, fieldIndex)"
        >
          {{ field.description || '—' }}<AppIcon name="pencil" :size="12" />
        </button>
        <span v-else>{{ field.description || '—' }}</span>
      </template>
    </DocReader>
  </div>
</template>
<style scoped>
.editDescription {
  margin-top: 10px;
  font-size: 13px;
}
.editNote {
  display: block;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  font: inherit;
  color: inherit;
  width: 100%;
  padding: 2px 0;
}
.editNote .ic {
  margin-left: 6px;
  opacity: 0;
}
.editNote:hover,
.editNote:focus-visible {
  color: var(--accent);
}
.editNote:hover .ic,
.editNote:focus-visible .ic {
  opacity: 1;
}

.fromSample {
  margin: 16px 0;
  padding: 12px 14px;
  background: var(--soft);
  border-radius: 8px;
}
.fromSample summary {
  cursor: pointer;
  color: var(--accent);
}
.fromSample textarea {
  margin-top: 10px;
  font-family: var(--mono);
}
.apiDocumentation {
  overflow: auto;
  flex: 1;
  min-height: 0;
  min-width: 0;
  padding: 0 var(--pad) 40px;
  background: var(--bg);
}
.apiDocumentation :deep(.docReader) {
  padding-top: 20px;
}
.saveBar {
  position: sticky;
  top: 0;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 0;
  background: var(--bg);
  border-bottom: 1px solid var(--line);
  color: var(--muted);
  font-size: 13px;
}
label {
  display: block;
  margin-top: 16px;
  font-weight: 600;
  color: var(--ink);
}
label:first-child {
  margin-top: 0;
}
label input {
  margin-top: 6px;
}
.requestLine,
.parameters {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
}
.requestLine select {
  width: 110px;
  color: var(--accent);
  font-weight: 600;
}
.requestLine input {
  font-family: var(--mono);
}
.parameters {
  justify-content: space-between;
  margin-bottom: 6px;
}
.parameters h2 {
  font-size: 15px;
}
.parameters button {
  color: var(--accent);
}
.help {
  color: var(--muted);
  margin-top: 6px;
  font-size: 12px;
}
.parameterGrid {
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 6px;
}
.paramRow {
  display: grid;
  align-items: center;
  grid-template-columns: 1fr 92px 102px 42px 1.4fr 24px;
  gap: 6px;
  padding: 6px 9px;
  min-width: 540px;
}
.paramRow + .paramRow {
  border-top: 1px solid var(--line);
}
.paramRow input[type='checkbox'] {
  width: 15px;
  height: 15px;
  accent-color: var(--accent);
  justify-self: center;
  margin: 0;
}
.paramRow button {
  color: var(--muted);
}
.paramRow button:hover {
  color: var(--red);
}
.legend {
  font-size: 12px;
  background: var(--soft);
  color: var(--muted);
}
.legend span:nth-child(4) {
  text-align: center;
}
.paramRow :disabled,
.paramRow input:read-only:not([type='checkbox']) {
  background: var(--soft);
  color: var(--muted);
}
select,
textarea,
input {
  width: 100%;
  background: var(--bg);
  color: var(--text);
  font-size: 13px;
  font-weight: 400;
  border: 1px solid var(--edge);
  border-radius: 5px;
  padding: 4px 7px;
}
textarea {
  display: block;
  resize: vertical;
  margin-top: 6px;
  min-height: 68px;
  padding: 8px 10px;
}
textarea:focus,
select:focus,
input:focus {
  border-color: var(--accent);
}
</style>
