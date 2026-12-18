<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useApis } from '@/stores/apis'
import { useProject, diffNoteLines, type NoteTemplate } from '@/stores/project'
import { useUi } from '@/stores/ui'

/**
 * 编辑接口说明弹窗（原型 action "editdoc"/"noted"）：
 * - 按接口稳定 ID 保存说明（project.saveNote），本地保留有限份历史版本
 * - 支持常用模板预览后插入（取消不覆盖编辑内容）
 * - 版本可查看与当前内容的差异、恢复任意版本（恢复前当前内容也记入版本）与删除
 */
const props = defineProps<{ apiIndex: number }>()

const apis = useApis()
const project = useProject()
const ui = useUi()

const apiId = computed(() => apis.items[props.apiIndex]?.id ?? '')

// 打开时以当前说明为初始值（原型 textarea 预填 desc()）
const text = ref(project.noteOf(apiId.value, props.apiIndex) || project.summary())
const textareaEl = ref<HTMLTextAreaElement | null>(null)

/* ---------------- 模板预览与插入 ---------------- */
const templateId = ref('')
const pendingTemplate = computed<NoteTemplate | null>(
  () => project.noteTemplates.find((t) => t.id === templateId.value) ?? null,
)

function onPickTemplate(e: Event): void {
  templateId.value = (e.target as HTMLSelectElement).value
}

function cancelTemplate(): void {
  templateId.value = ''
}

function insertTemplate(): void {
  const tpl = pendingTemplate.value
  if (!tpl) return
  const el = textareaEl.value
  if (el) {
    const start = el.selectionStart ?? text.value.length
    const end = el.selectionEnd ?? start
    const before = text.value.slice(0, start)
    const after = text.value.slice(end)
    const sepBefore = before && !before.endsWith('\n') ? '\n' : ''
    const sepAfter = after && !after.startsWith('\n') ? '\n' : ''
    text.value = before + sepBefore + tpl.text + sepAfter + after
    const pos = (before + sepBefore + tpl.text).length
    templateId.value = ''
    void nextTick(() => {
      el.focus()
      el.setSelectionRange(pos, pos)
    })
  } else {
    text.value = (text.value ? text.value.replace(/\s*$/, '\n\n') : '') + tpl.text
    templateId.value = ''
  }
  ui.toast('已插入模板：' + tpl.name)
}

/* ---------------- 版本历史 ---------------- */
const versions = computed(() => (apiId.value ? project.noteHistory(apiId.value) : []))
const currentSaved = computed(() => project.noteOf(apiId.value, props.apiIndex))
const compareIndex = ref<number | null>(null)
const compareVersion = computed(() =>
  compareIndex.value === null ? null : (versions.value[compareIndex.value] ?? null),
)
const diffLines = computed(() =>
  compareVersion.value ? diffNoteLines(currentSaved.value, compareVersion.value.text) : [],
)

function toggleCompare(i: number): void {
  compareIndex.value = compareIndex.value === i ? null : i
}

function onRestore(i: number): void {
  if (!apiId.value) return
  if (!project.guard('noted')) return
  project.restoreNoteVersion(apiId.value, i)
  text.value = project.noteOf(apiId.value, props.apiIndex)
  compareIndex.value = null
}

function onRemoveVersion(i: number): void {
  if (!apiId.value) return
  if (!project.guard('noted')) return
  project.removeNoteVersion(apiId.value, i)
  if (compareIndex.value === i) compareIndex.value = null
  else if (compareIndex.value !== null && compareIndex.value > i) compareIndex.value--
  ui.toast('已删除该版本记录')
}

function versionTime(v: { at: string }): string {
  return v.at || '未知时间'
}

function versionPreview(v: { text: string }): string {
  const one = v.text.replace(/\s+/g, ' ').trim()
  return one.length > 42 ? one.slice(0, 42) + '…' : one || '（空）'
}

/* ---------------- 保存 ---------------- */
function onSave(): void {
  if (!apiId.value) {
    ui.toast('当前接口缺少稳定 ID，无法保存说明')
    return
  }
  if (!project.guard('noted')) return
  project.saveNote(apiId.value, text.value)
  ui.toast('已保存接口说明')
  ui.closeModal()
}
</script>

<template>
  <div class="noteModal">
    <textarea ref="textareaEl" v-model="text" class="editor" rows="8"></textarea>

    <div class="row" style="gap: 6px; margin-top: 8px; flex-wrap: wrap">
      <span class="sub" style="margin: 0">常用模板</span>
      <select class="field" :value="templateId" aria-label="选择常用模板" @change="onPickTemplate">
        <option value="">选择模板预览…</option>
        <option v-for="t in project.noteTemplates" :key="t.id" :value="t.id">{{ t.name }}</option>
      </select>
    </div>
    <div v-if="pendingTemplate" class="panel templatePreview">
      <div class="spread">
        <strong>模板预览：{{ pendingTemplate.name }}</strong>
        <span class="row">
          <button type="button" class="link" @click="cancelTemplate">取消</button>
          <button type="button" class="btn small primary" @click="insertTemplate">插入到光标处</button>
        </span>
      </div>
      <pre class="templateText">{{ pendingTemplate.text }}</pre>
    </div>

    <div class="versions">
      <div class="spread">
        <strong>历史版本（{{ versions.length }}）</strong>
        <span class="mute">保存说明时自动记录；恢复前内容也会保留</span>
      </div>
      <div v-if="!versions.length" class="sub" style="margin: 6px 0">暂无版本记录，保存后生成第一版。</div>
      <div v-for="(v, vi) in versions" :key="vi" class="versionRow">
        <span class="mute">{{ versionTime(v) }}</span>
        <span class="grow">{{ versionPreview(v) }}</span>
        <button type="button" class="link" @click="toggleCompare(vi)">
          {{ compareIndex === vi ? '收起差异' : '对比当前' }}
        </button>
        <button type="button" class="link" @click="onRestore(vi)">恢复</button>
        <button type="button" class="link" @click="onRemoveVersion(vi)">删除</button>
      </div>
      <div v-if="compareVersion" class="diffBox">
        <div class="sub" style="margin: 0 0 4px">
          当前说明 → 版本（{{ versionTime(compareVersion) }}）
        </div>
        <div v-for="(l, li) in diffLines" :key="li" class="diffLine" :class="l.kind">
          <span class="diffSign">{{ l.kind === 'add' ? '+' : l.kind === 'del' ? '-' : ' ' }}</span>{{ l.text || ' ' }}
        </div>
      </div>
    </div>

    <div class="actions">
      <button class="btn" @click="ui.closeModal()">取消</button>
      <button class="btn primary" @click="onSave">保存</button>
    </div>
  </div>
</template>

<style scoped>
.templatePreview {
  margin-top: 8px;
  padding: 8px 10px;
}
.templateText {
  margin: 6px 0 0;
  white-space: pre-wrap;
  font: 12px/1.6 var(--mono);
  max-height: 140px;
  overflow: auto;
}
.versions {
  margin-top: 12px;
  border-top: 1px solid var(--edge);
  padding-top: 8px;
}
.versionRow {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  border-bottom: 1px dashed var(--edge);
  font-size: 12px;
}
.versionRow .grow {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.diffBox {
  margin-top: 8px;
  max-height: 180px;
  overflow: auto;
  border: 1px solid var(--edge);
  border-radius: 4px;
  padding: 6px 8px;
  font: 12px/1.55 var(--mono);
}
.diffLine {
  white-space: pre-wrap;
  word-break: break-all;
}
.diffLine.add {
  background: rgba(22, 163, 74, 0.14);
  color: var(--green, #16a34a);
}
.diffLine.del {
  background: rgba(220, 38, 38, 0.12);
  color: var(--red, #dc2626);
}
.diffSign {
  display: inline-block;
  width: 14px;
  user-select: none;
}
.btn.small {
  padding: 3px 8px;
  font-size: 12px;
}
</style>
