<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { onlineActions, writing } from '@/composables/onlineActions'
import { uuidV4, nextOrderKey } from '@/utils/onlineEdit'
import type { ChangeItem } from '@/api/types'
import { modelChanges, dependencies } from './references'
import FieldEditor from './FieldEditor.vue'
import WorkbenchDialog from '@/components/layout/WorkbenchDialog.vue'
import { inferSchema } from './schema'
const props = defineProps<{ model?: OnlineObjectVM }>()
const ds = useDataSource()
const mode = ref(''),
  name = ref(''),
  body = ref(''),
  error = ref(''),
  index = ref(-1),
  bind = ref(false)
const slots = computed(() => {
  const list: { api: OnlineObjectVM; label: string; path: string[]; schema: unknown }[] = []
  for (const api of ds.onlineObjects.value.filter((x) => x.kind === 'operation')) {
    const c = api.raw.contract as Record<string, unknown>
    if (!c) continue
    for (const path of [
      ['requestBody'],
      ...Object.keys(c.responses ?? {}).map((k) => ['responses', k]),
    ]) {
      const section = path.reduce<unknown>((v, k) => (v as Record<string, unknown>)?.[k], c) as {
        content?: Record<string, { schema?: unknown }>
      }
      for (const [mime, m] of Object.entries(section?.content ?? {})) {
        if (m && mime.includes('json'))
          list.push({
            api,
            label: [api.method, api.path, path[1] ?? '请求', mime].join(' · '),
            path: [...path, 'content', mime],
            schema: m.schema,
          })
      }
    }
  }
  return list
})
const affected = computed(() =>
  ds.onlineObjects.value.filter(
    (o) =>
      props.model &&
      o.id !== props.model.id &&
      ['schema', 'operation'].includes(o.kind) &&
      dependencies(o.raw[o.kind === 'schema' ? 'schema' : 'contract']).has(props.model.name),
  ),
)
const rename = ref<string | null>(null)
watch([ds.onlineContextKey, () => props.model?.id], () => {
  rename.value = null
})
function startRename() {
  mode.value = ''
  rename.value = props.model?.name ?? null
}
async function changeName(remove = false) {
  const model = props.model
  if (!model) return
  const actions = onlineActions()
  try {
    const next = remove ? undefined : rename.value?.trim()
    if (!remove && !next) return
    const changes = modelChanges(ds.onlineObjects.value, model, next)
    const text = remove
      ? '删除模型 ' + model.name + '？'
      : '将 ' +
        model.name +
        ' 改为 ' +
        next +
        '，同步更新 ' +
        affected.value.length +
        ' 个引用对象。\n' +
        affected.value.map((o) => o.name).join('\n')
    if (
      window.confirm(text) &&
      (await actions.submit(changes, remove ? '已删除模型' : '已更新模型与引用'))
    ) {
      mode.value = ''
      rename.value = null
    }
  } catch (e) {
    window.alert(String(e))
  }
}
let actions = onlineActions()
watch([ds.onlineContextKey, () => props.model?.id], () => (mode.value = ''))
function start(m: string) {
  actions = onlineActions()
  rename.value = null
  mode.value = m
  error.value = ''
  index.value = -1
  bind.value = m === '引用模型'
  name.value = ['编辑模型', '引用模型'].includes(m) ? (props.model?.name ?? '') : ''
  if (m === '复制模型') name.value = (props.model?.name ?? '') + 'Copy'
  body.value =
    m === '编辑模型' || m === '复制模型'
      ? JSON.stringify(props.model?.raw.schema, null, 2)
      : m === '新建模型'
        ? '{\n  "type": "object",\n  "properties": {}\n}'
        : ''
}
function choose() {
  if (mode.value === '从接口提取')
    body.value = JSON.stringify(slots.value[index.value]?.schema, null, 2) ?? ''
}
function convert() {
  try {
    body.value = JSON.stringify(inferSchema(JSON.parse(body.value)), null, 2)
    mode.value = '新建模型'
    error.value = ''
  } catch {
    error.value = '请检查 JSON 格式'
  }
}
async function save() {
  try {
    const n = name.value.trim(),
      edit = mode.value === '编辑模型',
      link = mode.value === '引用模型'
    if (!/^[\w.-]+$/.test(n)) throw Error('模型名仅支持英文、数字、下划线、点和短横线')
    const id = edit || link ? props.model!.id : uuidV4()
    if (ds.onlineObjects.value.some((o) => o.kind === 'schema' && o.name === n && o.id !== id))
      throw Error('名称重复')
    const changes: ChangeItem[] = []
    if (!link) {
      const schema = JSON.parse(body.value)
      if (!schema || typeof schema !== 'object' || Array.isArray(schema))
        throw Error('请输入 Schema 对象')
      changes.push({
        op: 'upsert',
        object: {
          ...(edit
            ? props.model!.raw
            : { irVersion: 1, parentId: null, id, kind: 'schema', orderKey: nextOrderKey() }),
          name: n,
          schema,
        },
        ifDigest: edit ? props.model!.digest : undefined,
      })
    }
    if (bind.value) {
      const s = slots.value[index.value]
      if (!s) throw Error('请选择接口位置')
      if (!window.confirm('将替换以下位置的完整 Schema，是否继续？\n' + s.label)) return
      const object = JSON.parse(JSON.stringify(s.api.raw))
      s.path.reduce((v, k) => v[k], object.contract).schema = { $ref: '#/components/schemas/' + n }
      changes.push({ op: 'upsert', object, ifDigest: s.api.digest })
    }
    if (await actions.submit(changes, '模型已保存')) {
      mode.value = ''
      ds.selectedModel.value = id
    }
  } catch (e) {
    error.value = String(e)
  }
}
function open(tool: string) {
  if (tool === '重命名') startRename()
  else if (tool === '删除模型') {
    if (!affected.value.length) void changeName(true)
  } else start(tool)
}
defineExpose({ open, affected })
</script>
<template>
  <WorkbenchDialog
    v-if="mode || rename !== null"
    :title="mode || '重命名模型'"
    @close="() => { mode = ''; rename = null }"
  >
    <form v-if="rename !== null && model" @submit.prevent="changeName()">
      <div class="row">
        <input
          v-model="rename"
          aria-label="模型新名称"
          class="field"
          style="max-width: 260px"
        /><button
          class="btn primary"
          :disabled="writing || !rename.trim() || rename === model.name"
        >
          确认改名</button
        ><button type="button" class="btn" @click="rename = null">取消</button>
      </div>
    </form>
    <form v-if="mode" @submit.prevent="save">
      <label for="model-name">模型名称</label>
      <input
        class="field"
        id="model-name"
        v-model="name"
        placeholder="模型名，如 TravelApplication"
        :disabled="['编辑模型', '引用模型'].includes(mode)"
      />
      <select
        class="field"
        v-if="['从接口提取', '引用模型'].includes(mode)"
        v-model="index"
        @change="choose"
      >
        <option :value="-1">
          {{ slots.length ? '选择请求或响应位置' : '没有可选的 JSON 请求或响应' }}
        </option>
        <option v-for="(s, i) in slots" :key="i" :value="i">{{ s.label }}</option>
      </select>
      <FieldEditor v-if="mode !== '粘贴 JSON' && mode !== '引用模型'" v-model="body" />
      <textarea
        v-if="mode !== '引用模型'"
        class="field"
        rows="10"
        v-model="body"
        aria-label="模型内容"
        :placeholder="
          mode === '粘贴 JSON' ? '粘贴示例，生成结构后请自行确认必填字段' : 'JSON Schema'
        "
      />
      <label v-if="mode === '从接口提取'"
        ><input type="checkbox" v-model="bind" />同时将原结构替换为模型引用</label
      >
      <p v-if="error">{{ error }}</p>
      <div class="row">
        <button v-if="mode === '粘贴 JSON'" type="button" class="btn primary" @click="convert">
          生成字段结构</button
        ><button v-else class="btn primary" :disabled="writing">保存</button
        ><button type="button" class="btn" @click="mode = ''">取消</button>
      </div>
    </form>

    <p v-if="rename !== null && affected.length">将同步更新 {{ affected.length }} 个引用对象</p>
  </WorkbenchDialog>
</template>
<style scoped>
form {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
}
.row {
  flex-wrap: wrap;
}
textarea {
  font: 13px/1.6 monospace;
  overflow: auto;
  max-height: 360px;
}
</style>
