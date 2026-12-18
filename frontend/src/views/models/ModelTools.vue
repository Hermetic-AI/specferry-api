<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { onlineActions, writing } from '@/composables/onlineActions'
import { uuidV4, nextOrderKey } from '@/utils/onlineEdit'
import type { ChangeItem } from '@/api/types'
import { modelChanges, dependencies } from './references'
import FieldEditor from './FieldEditor.vue'
import SourceScan from './SourceScan.vue'
import { inferSchema } from './schema'
const props = defineProps<{ model?: OnlineObjectVM }>()
const ds = useDataSource(),
  platform = usePlatform()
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
const references = computed(() =>
  slots.value.filter((x) =>
    JSON.stringify(x.schema)?.includes(JSON.stringify('#/components/schemas/' + props.model?.name)),
  ),
)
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
  body.value =
    m === '编辑模型'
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
</script>
<template>
  <section class="tools">
    <p v-if="!model">公共模型可以在多个接口之间复用。已有接口的内联结构可从下方提取。</p>
    <div v-if="platform.can('contract.write')" class="row">
      <button
        v-for="m in [
          '新建模型',
          '粘贴 JSON',
          '从接口提取',
          ...(model ? ['编辑模型', '引用模型'] : []),
        ]"
        :key="m"
        class="btn"
        :class="{ primary: m === '新建模型' }"
        @click="start(m)"
      >
        {{ m }}
      </button>
      <button v-if="model" class="btn" :disabled="writing" @click="startRename">重命名</button>
      <button
        v-if="model"
        class="btn"
        :disabled="writing || !!affected.length"
        :title="affected.length ? '请先解除引用' : ''"
        @click="changeName(true)"
      >
        删除模型
      </button>
      <RouterLink to="/formats?target=online">导入 OpenAPI</RouterLink>
      <RouterLink to="/test?canvas=1">接口流程画布</RouterLink>
    </div>
    <p v-else>当前项目仅可查看模型</p>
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
    <SourceScan v-if="platform.can('contract.write')" :key="ds.onlineContextKey.value" />
    <form v-if="mode" @submit.prevent="save">
      <strong>{{ mode }}</strong>
      <input
        class="field"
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
    <p v-if="affected.length">
      删除前需解除以下引用 · {{ affected.map((o) => o.name).join('、') }}
    </p>
    <details v-if="model">
      <summary>JSON Schema · 请求与响应引用 {{ references.length }} 处</summary>
      <p v-for="r in references" :key="r.label">{{ r.label }}</p>
      <pre>{{ JSON.stringify(model.raw.schema, null, 2) }}</pre>
    </details>
  </section>
</template>
<style scoped>
.tools,
form {
  display: grid;
  gap: 12px;
  margin: 16px 0;
  min-width: 0;
}
.row {
  flex-wrap: wrap;
}
textarea,
pre {
  font: 13px/1.6 monospace;
  overflow: auto;
  max-height: 360px;
}
summary {
  cursor: pointer;
}
</style>
