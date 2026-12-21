<script setup lang="ts">
import ModelTools from './ModelTools.vue'
import { useRoute, useRouter } from 'vue-router'
import { openProjectRequest, useOriginRequest } from '@/composables/openProjectRequest'
import { schemaIndex } from './projectBindings'
import { computed, onMounted, ref, watch, watchEffect } from 'vue'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { useApis } from '@/stores/apis'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { useModels } from '@/stores/models'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import { MODEL_DELIVERY_FIELD, methodLabel } from '@/mocks/project'
import { MODEL_FIELD_TYPES, type ModelSchema } from '@/mocks/models'
import { getByJsonPath, parseJsonPath } from '@/vars/jsonpath'
import { examplePayload } from '@/utils/examples'
import { usePlatform } from '@/stores/platform'
import { useWorkbench } from '@/composables/useWorkbench'
import WorkbenchDialog from '@/components/layout/WorkbenchDialog.vue'
import ModelVersions from './ModelVersions.vue'
import ModelStructure from './ModelStructure.vue'
import { writing } from '@/composables/onlineActions'
import { dependencies } from './references'
import { asObject, localSchema } from './modelPreview'
const { phone, narrow, openLibrary, searchInput, menu, toggle } = useWorkbench()
const platform = usePlatform()
const tools = ref<InstanceType<typeof ModelTools>>()
const dialog = ref('')
const q = ref(''),
  filter = ref(0),
  sorted = ref(false),
  tab = ref(0),
  preview = ref(!narrow.value)
watch(narrow, (v) => (preview.value = !v))
const expanded = ref(new Set<string>())
const { openLocal } = useApiNavigation()
const apis = useApis()
const models = useModels()
const project = useProject()
const session = useSession()
const ui = useUi()
const dataSource = useDataSource()
const route = useRoute()
const router = useRouter()
const origin = useOriginRequest()

const dsMode = computed(() => dataSource.mode.value)
const onlineMode = computed(() => dsMode.value === 'online')
const onlineModels = computed<OnlineObjectVM[]>(() =>
  onlineMode.value ? dataSource.onlineObjects.value.filter((o) => o.kind === 'schema') : [],
)
const activeOnlineModel = computed(
  () =>
    onlineModels.value.find((o) => o.id === dataSource.selectedModel.value) ??
    onlineModels.value[0],
)

function openOnlineSchema(obj: OnlineObjectVM): void {
  try {
    dataSource.openOnlineDiff('', obj.id)
  } catch (err) {
    ui.toast(err instanceof Error ? err.message : String(err))
  }
}

// 对应原型 changePage 的 view = 0
onMounted(() => {
  project.view = 0
})

const canWrite = computed(() =>
  onlineMode.value
    ? !!dataSource.onlineSnapshot.value &&
      platform.can('contract.write') &&
      !dataSource.onlineError.value
    : editable.value,
)
const editable = computed(() => !onlineMode.value && session.can('design'))

const editingField = ref<number | null>(null)
function addField() {
  editingField.value = active.value?.fields.length ?? null
  models.addField(activeIndex.value)
}
function removeField(index: number) {
  editingField.value = null
  models.removeField(activeIndex.value, index)
}
const activeIndex = computed(() => Math.max(0, Math.min(project.view, models.models.length - 1)))
const active = computed(() => models.models[activeIndex.value])
watch(activeIndex, () => {
  editingField.value = null
})

/** 扫描提案落地：applyScan 批准后 Order 追加 deliveryDate（幂等，走 store 动作） */
watchEffect(() => {
  if (!project.applied) return
  const oi = models.models.findIndex((m) => m.name === 'Order')
  if (oi >= 0) models.ensureScanField(oi, MODEL_DELIVERY_FIELD)
})

/* —— 模型引用反查（按稳定模型 ID，兼容旧名称引用） —— */
interface BoundRef {
  key: string
  apiId: string
  name: string
  method: string
  kind: 'request' | 'response'
  status?: string
}

const boundRows = computed<BoundRef[]>(() => {
  const cur = active.value
  if (!cur) return []
  const matches = (v?: string): boolean => !!v && (v === cur.id || v === cur.name)
  const out: BoundRef[] = []
  apis.items.forEach((a) => {
    const refs = a.modelRefs
    if (!refs) return
    const apiId = a.id ?? ''
    if (matches(refs.request))
      out.push({ key: `${apiId}:request`, apiId, name: a.name, method: a.m, kind: 'request' })
    for (const [status, mid] of Object.entries(refs.responses ?? {})) {
      if (matches(mid))
        out.push({
          key: `${apiId}:response:${status}`,
          apiId,
          name: a.name,
          method: a.m,
          kind: 'response',
          status,
        })
    }
  })
  return out
})

function openApiById(apiId: string): void {
  const idx = apis.items.findIndex((a) => a.id === apiId)
  if (idx < 0) {
    ui.toast('关联接口已删除')
    return
  }
  openLocal(idx, 'doc')
}

/* —— 样例校验：必填 / 对象 / 数组 —— */
interface SampleCheck {
  key: string
  apiId: string
  title: string
  noSample?: boolean
  missing: string[]
  mismatches: string[]
}

function validateSample(
  model: ModelSchema,
  sample: unknown,
): { missing: string[]; mismatches: string[] } {
  const missing: string[] = []
  const mismatches: string[] = []
  for (const f of model.fields) {
    const [name, type, , required] = f
    if (!name) continue
    const segs = parseJsonPath(name)
    if (segs === null) {
      mismatches.push(`${name}（不支持的字段路径）`)
      continue
    }
    const val = getByJsonPath(sample, name)
    if (val === undefined || val === null) {
      if (required) missing.push(name)
      continue
    }
    if (type === 'array' && !Array.isArray(val)) mismatches.push(`${name} 应为 array`)
    else if (type === 'object' && (typeof val !== 'object' || Array.isArray(val)))
      mismatches.push(`${name} 应为 object`)
    else if (type === 'number' && typeof val !== 'number') mismatches.push(`${name} 应为 number`)
    else if (type === 'string' && typeof val !== 'string') mismatches.push(`${name} 应为 string`)
    else if (type === 'boolean' && typeof val !== 'boolean') mismatches.push(`${name} 应为 boolean`)
  }
  return { missing, mismatches }
}

const sampleChecks = computed<SampleCheck[]>(() => {
  const cur = active.value
  if (!cur) return []
  const matches = (v?: string): boolean => !!v && (v === cur.id || v === cur.name)
  const out: SampleCheck[] = []
  apis.items.forEach((a) => {
    const refs = a.modelRefs
    if (!refs) return
    const apiId = a.id ?? ''
    const baseTitle = `${methodLabel(a.m)} ${a.name}`
    if (matches(refs.request)) {
      const body = typeof a.body === 'string' ? a.body.trim() : ''
      if (!body) {
        out.push({
          key: `${apiId}:req`,
          apiId,
          title: `${baseTitle} · 请求体`,
          noSample: true,
          missing: [],
          mismatches: [],
        })
      } else {
        try {
          const data = JSON.parse(body) as unknown
          const res = validateSample(cur, data)
          out.push({ key: `${apiId}:req`, apiId, title: `${baseTitle} · 请求体`, ...res })
        } catch {
          out.push({
            key: `${apiId}:req`,
            apiId,
            title: `${baseTitle} · 请求体`,
            missing: [],
            mismatches: ['请求体不是合法 JSON'],
          })
        }
      }
    }
    for (const [status, mid] of Object.entries(refs.responses ?? {})) {
      if (!matches(mid)) continue
      const examples = (a.examples ?? []).filter((e) => String(e.status) === status)
      if (!examples.length) {
        out.push({
          key: `${apiId}:res:${status}`,
          apiId,
          title: `${baseTitle} · 响应 ${status}`,
          noSample: true,
          missing: [],
          mismatches: [],
        })
        continue
      }
      examples.forEach((ex, ei) => {
        const payload = examplePayload(ex)
        if (payload === '' || payload === undefined) {
          out.push({
            key: `${apiId}:res:${status}:${ei}`,
            apiId,
            title: `${baseTitle} · 响应 ${status}（${ex.name}）`,
            noSample: true,
            missing: [],
            mismatches: [],
          })
          return
        }
        if (typeof payload !== 'object' || payload === null) {
          out.push({
            key: `${apiId}:res:${status}:${ei}`,
            apiId,
            title: `${baseTitle} · 响应 ${status}（${ex.name}）`,
            missing: [],
            mismatches: ['示例不是 JSON 对象或数组'],
          })
          return
        }
        const res = validateSample(cur, payload)
        out.push({
          key: `${apiId}:res:${status}:${ei}`,
          apiId,
          title: `${baseTitle} · 响应 ${status}（${ex.name}）`,
          ...res,
        })
      })
    }
  })
  return out
})

/* —— 模型管理 —— */
const newModelName = ref('')

function onAddModel(): void {
  const idx = models.addModel(newModelName.value)
  if (idx >= 0) {
    project.view = idx
    newModelName.value = ''
    dialog.value = ''
  }
}

function onRemoveModel(): void {
  const cur = active.value
  if (!cur) return
  if (models.models.length > 1) {
    models.removeModel(activeIndex.value)
    if (!models.models.some((m) => m.id === cur.id)) apis.clearModelReferences(cur.id, cur.name)
  } else {
    models.removeModel(activeIndex.value)
  }
  project.view = 0
}

function onRenameModel(e: Event): void {
  models.renameModel(activeIndex.value, (e.target as HTMLInputElement).value)
}

const list = computed(() => (onlineMode.value ? onlineModels.value : models.models))
const current = computed(() => (onlineMode.value ? activeOnlineModel.value : active.value))
const model = computed(() => current.value?.name ?? '')
const library = computed(() => new Map(
  [...schemaIndex(onlineModels.value)].map(([name, item]) => [name, item?.raw.schema]),
))
const schema = computed(() => {
  if (!onlineMode.value) return active.value ? localSchema(active.value) : {}
  const raw = activeOnlineModel.value?.raw
  if (!raw) return {}
  if (!Array.isArray(raw.fields) || asObject(raw.schema).properties) return raw.schema ?? {}
  const fields = raw.fields.map((f) =>
    Array.isArray(f) ? { name: f[0], type: f[1], description: f[2], required: f[3] } : asObject(f),
  )
  return {
    type: 'object',
    properties: Object.fromEntries(
      fields
        .filter((f) => f.name)
        .map((f) => [String(f.name), { type: f.type, description: f.description }]),
    ),
    required: fields.filter((f) => f.required).map((f) => f.name),
  }
})
const description = computed(() =>
  String(
    asObject(schema.value).description ||
      activeOnlineModel.value?.summary ||
      asObject(schema.value).title ||
      '',
  ),
)
const links = computed(() => {
  const map = new Map<string, { api: OnlineObjectVM; positions: string[] }[]>()
  if (onlineMode.value)
    for (const api of dataSource.onlineObjects.value) {
      if (api.kind !== 'operation') continue
      const contract = asObject(api.raw.contract)
      for (const name of dependencies(contract)) {
        const positions: string[] = []
        function collect(section: unknown, label: string) {
          const mimeTypes = Object.entries(asObject(asObject(section).content))
            .filter(([, media]) => dependencies(media).has(name))
            .map(([mime]) => mime)
          if (mimeTypes.length) positions.push(label + ' · ' + mimeTypes.join('、'))
          else if (dependencies(section).has(name)) positions.push(label)
        }
        collect(contract.requestBody, '请求体')
        for (const [code, response] of Object.entries(asObject(contract.responses)))
          collect(response, '响应 ' + code)
        if (dependencies(contract.parameters).has(name)) positions.push('参数')
        if (!map.has(name)) map.set(name, [])
        map.get(name)!.push({ api, positions })
      }
    }
  return map
})
const localRefs = computed(
  () =>
    new Set(
      apis.items.flatMap((a) => [
        a.modelRefs?.request,
        ...Object.values(a.modelRefs?.responses ?? {}),
      ]),
    ),
)
const related = computed(() => links.value.get(model.value) ?? [])
const folders = computed(
  () =>
    new Map(
      dataSource.onlineObjects.value.filter((o) => o.kind === 'folder').map((o) => [o.id, o.name]),
    ),
)
function groupOf(item: ModelSchema | OnlineObjectVM) {
  if ('raw' in item) {
    const owner = links.value.get(item.name)?.[0]?.api
    const folder =
      item.folder ||
      folders.value.get(String(item.raw.parentId)) ||
      item.tags[0] ||
      owner?.folder ||
      folders.value.get(String(owner?.raw.parentId)) ||
      owner?.tags[0]
    if (folder) return folder
    if (/Request(Dto)?$/i.test(item.name)) return '请求模型'
    if (/Response(Dto)?$|View$/i.test(item.name)) return '响应模型'
  }
  return '公共模型'
}
const currentGroup = computed(() => (current.value ? groupOf(current.value) : ''))
const visibleModels = computed(() => {
  const groups = new Map<string, { id: string; name: string }[]>()
  for (const item of list.value) {
    const used = onlineMode.value
      ? links.value.has(item.name)
      : localRefs.value.has(item.id) || localRefs.value.has(item.name)
    if (filter.value && (filter.value === 1) !== used) continue
    const group = groupOf(item)
    if (!(item.name + ' ' + group).toLowerCase().includes(q.value.toLowerCase())) continue
    if (!groups.has(group)) groups.set(group, [])
    groups.get(group)!.push(item)
  }
  return Array.from(groups, ([name, items]) => ({
    name,
    items: sorted.value ? items.sort((a, b) => a.name.localeCompare(b.name)) : items,
  }))
})
watch(
  currentGroup,
  (group) => {
    if (group) expanded.value.add(group)
  },
  { immediate: true },
)
watch(
  () => current.value?.id,
  () => {
    tab.value = 0
    openLibrary.value = false
  },
)
const anyOpen = computed(() => visibleModels.value.some((g) => expanded.value.has(g.name)))
function foldAll() {
  expanded.value = new Set(anyOpen.value ? [] : visibleModels.value.map((g) => g.name))
}
function selectModel(id: string) {
  if (onlineMode.value) dataSource.selectedModel.value = id
  else project.view = models.models.findIndex((m) => m.id === id)
  openLibrary.value = false
}
watch([() => route.query.id, dataSource.onlineSnapshot], ([id, snapshot]) => {
  if (typeof id !== 'string' || !snapshot || !onlineMode.value) return
  if (onlineModels.value.some(model => model.id === id)) selectModel(id)
  else ui.toast('该模型不在当前分支中')
  void router.replace({ path: '/models', query: { ...route.query, id: undefined } })
}, { immediate: true })
watch([tools, origin], ([panel, target]) => {
  if (!panel || !target || !route.query.tool) return
  if (route.query.tool === 'sample') panel.open('粘贴 JSON')
  if (route.query.tool === 'create') panel.open('新建模型')
  void router.replace({ path: '/models', query: { ...route.query, tool: undefined } })
}, { flush: 'post' })
function openRelated(id: string) {
  if (!openProjectRequest(router, id, 'doc')) ui.toast('当前接口暂不可打开')
}
function action(tool: string) {
  if (!canWrite.value) return
  if (onlineMode.value) tools.value?.open(tool)
  else if (tool === '删除模型') {
    if (window.confirm('确认删除 ' + model.value + ' 并解除关联接口的引用？')) onRemoveModel()
  } else dialog.value = tool
}
async function copy(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    ui.toast(label + ' 已复制')
  } catch {
    ui.toast('复制失败，请检查剪贴板权限')
  }
}
</script>
<template>
  <div class="sf-workbench">
    <section class="models">
      <aside class="wb-side" v-if="!phone || openLibrary">
        <div class="sideTitle spread">
          <div class="wb-title">
            <h2>模型库</h2>
            <span class="wb-count">{{ list.length }}</span>
          </div>
          <div class="wb-actions" style="gap: 5px">
            <div class="popanchor" v-if="onlineMode && canWrite">
              <button
                class="wb-icon"
                title="导入模型"
                aria-label="导入模型"
                @click.stop="toggle('import')"
              >
                <AppIcon name="upload" :size="17" />
              </button>
              <div v-if="menu === 'import'" class="wb-menu importMenu">
                <button @click="action('粘贴 JSON')"><AppIcon name="braces" />粘贴 JSON</button>
                <button @click="action('从接口提取')"><AppIcon name="link" />从接口提取</button>
                <button @click="$router.push('/formats?target=online')">
                  <AppIcon name="upload" />导入 OpenAPI
                </button>
                <button @click="$router.push('/formats?target=online&source=code&from=models')">
                  <AppIcon name="code" />Java / Python 源码
                </button>
              </div>
            </div>
            <button
              class="wb-icon wb-primary"
              title="新建模型"
              aria-label="新建模型"
              v-if="canWrite"
              @click="action('新建模型')"
            >
              <AppIcon name="plus" :size="19" />
            </button>
            <button class="wb-icon miniOnly" title="关闭目录" @click="openLibrary = false">
              <AppIcon name="x" />
            </button>
          </div>
        </div>
        <div class="wb-find wb-row">
          <label class="wb-search"
            ><AppIcon name="search" /><input
              type="text"
              ref="searchInput"
              aria-label="搜索模型"
              placeholder="搜索模型"
              v-model.trim="q"
            /><button v-if="q" class="wb-icon" title="清空" @click="q = ''">
              <AppIcon name="x" /></button
            ><kbd v-else>/</kbd></label
          >
          <div class="popanchor">
            <button
              class="wb-icon"
              title="筛选模型"
              @click.stop="toggle('filter')"
              :class="{ blue: filter !== 0 }"
            >
              <AppIcon name="list-filter" :size="18" />
            </button>
            <div v-if="menu === 'filter'" class="wb-menu">
              <button
                v-for="(label, i) in ['全部模型', '已引用', '未引用']"
                @click="filter = i"
                :key="label"
              >
                {{ label }}<AppIcon v-if="filter === i" name="check" />
              </button>
            </div>
          </div>
        </div>
        <div class="wb-tree">
          <div v-for="g in visibleModels" :key="g.name">
            <button
              class="wb-folder"
              @click="expanded.has(g.name) ? expanded.delete(g.name) : expanded.add(g.name)"
              :aria-expanded="!!q || expanded.has(g.name)"
            >
              <AppIcon
                :name="expanded.has(g.name) || q ? 'chevron-down' : 'chevron-right'"
                :size="14"
              /><AppIcon
                :name="expanded.has(g.name) || q ? 'folder-open' : 'folder'"
                :size="16"
              /><span class="trunc" :title="g.name">{{ g.name }}</span
              ><small>{{ g.items.length }}</small>
            </button>
            <div v-if="expanded.has(g.name) || q" class="wb-children">
              <button
                v-for="item in g.items"
                :key="item.id"
                class="wb-item"
                :aria-current="current?.id === item.id"
                :class="{ selected: current?.id === item.id }"
                @click="selectModel(item.id)"
                :title="item.name"
              >
                <AppIcon name="cube" :size="16" /><span class="trunc">{{ item.name }}</span>
              </button>
            </div>
          </div>
          <p v-if="list.length && !visibleModels.length" class="wb-empty">
            没有匹配的模型<br /><button
              class="wb-ghost blue"
              @click="
                () => {
                  q = ''
                  filter = 0
                }
              "
            >
              清除筛选
            </button>
          </p>
        </div>
        <div class="sidefoot spread">
          <button class="wb-ghost" @click="foldAll">
            <AppIcon :name="anyOpen ? 'fold-vertical' : 'unfold-vertical'" />{{
              anyOpen ? '折叠全部' : '展开全部'
            }}</button
          ><button class="wb-ghost" title="切换排序" @click="sorted = !sorted">
            <AppIcon name="list" />{{ sorted ? '按名称' : '默认排序' }}
          </button>
        </div>
      </aside>
      <section class="mainmodel" @click="openLibrary = false">
        <div class="headmodel">
          <button v-if="origin" class="wb-btn" @click="openProjectRequest(router, origin.id)">返回原接口</button>
          <div class="wb-crumb">
            <button
              class="wb-icon miniOnly"
              @click.stop="openLibrary = !openLibrary"
              title="模型目录"
            >
              <AppIcon name="panel-left" /></button
            >数据模型<AppIcon name="chevron-right" :size="13" /><span
              class="trunc"
              :title="currentGroup"
              >{{ currentGroup || '模型库' }}</span
            >
            <div class="modelstatus">
              <AppIcon name="clock-3" :size="14" /><small>{{
                onlineMode
                  ? (platform.currentLine?.name || '协作线') + ' · r' + (dataSource.onlineSnapshot.value?.rev ?? '—')
                  : editable
                    ? '本机自动保存'
                    : '只读'
              }}</small>
            </div>
            <button
              class="wb-icon refreshModel"
              v-if="onlineMode"
              title="刷新模型"
              :disabled="dataSource.onlineLoading.value"
              @click="dataSource.refreshOnline()"
            >
              <AppIcon name="refresh-cw" />
            </button>
          </div>
          <p v-if="onlineMode && dataSource.onlineError.value" role="alert" class="danger">
            {{ dataSource.onlineError.value }}
          </p>
          <div class="headrow spread" v-if="current">
            <div class="titlegroup">
              <div class="bigcube"><AppIcon name="gem" /></div>
              <div class="grow">
                <div class="wb-row">
                  <h1>{{ model }}</h1>
                  <button class="wb-icon" title="复制模型名" @click="copy(model, '模型名')">
                    <AppIcon name="copy" />
                  </button>
                </div>
                <p>
                  {{
                    description ||
                    (onlineMode
                      ? 'JSON Schema · ' + (activeOnlineModel?.schemaType || 'schema')
                      : '本地模型')
                  }}
                </p>
              </div>
            </div>
            <div class="wb-actions">
              <button
                class="wb-btn"
                v-if="onlineMode && canWrite"
                @click="action('引用模型')"
                title="引用模型"
              >
                <AppIcon name="link" /><span>引用模型</span>
              </button>
              <button
                class="wb-btn wb-primary"
                v-if="canWrite"
                @click="action('编辑模型')"
                title="编辑模型"
              >
                <AppIcon name="pencil" :size="15" /><span>编辑模型</span>
              </button>
              <div class="popanchor">
                <button class="wb-btn sq" title="更多操作" @click.stop="toggle('more')">
                  <AppIcon name="ellipsis" :size="18" />
                </button>
                <div class="wb-menu" v-if="menu === 'more'">
                  <button v-if="canWrite" @click="action('重命名')">
                    <AppIcon name="pencil" />重命名
                  </button>
                  <button v-if="onlineMode && canWrite" @click="action('复制模型')">
                    <AppIcon name="copy" />复制模型
                  </button>
                  <button @click="copy(JSON.stringify(schema, null, 2), 'JSON Schema')">
                    <AppIcon name="braces" />复制 JSON Schema
                  </button>
                  <hr v-if="canWrite" />
                  <button
                    v-if="canWrite"
                    class="danger"
                    @click="action('删除模型')"
                    :disabled="onlineMode && (writing || !!tools?.affected.length)"
                    :title="tools?.affected.length ? '请先解除关联接口或模型引用' : ''"
                  >
                    <AppIcon name="trash-2" />删除模型
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
        <template v-if="current">
          <div class="tabline spread">
            <div class="wb-tabs" role="tablist">
              <button
                v-for="(t, i) in [
                  '字段结构',
                  'JSON Schema',
                  '关联接口',
                  onlineMode ? '版本记录' : '样例检查',
                ]"
                :key="t"
                :class="{ active: tab === i }"
                :aria-selected="tab === i"
                role="tab"
                @click="tab = i"
              >
                {{ t
                }}<span v-if="i === 2" class="wb-count">{{
                  onlineMode ? related.length : boundRows.length
                }}</span>
              </button>
            </div>
            <button
              v-if="tab === 0"
              class="previewctl"
              title="切换示例预览"
              role="switch"
              :aria-checked="preview"
              @click="preview = !preview"
            >
              <AppIcon name="cols" :size="16" /><span>示例预览</span><i class="wb-switch"></i>
            </button>
          </div>

          <ModelStructure
            v-if="tab < 2"
            :key="current.id"
            :schema="schema"
            :library="library"
            :schema-mode="tab === 1"
            v-model:preview="preview"
            @copy="copy"
          />
          <div v-else-if="tab === 2 && onlineMode" class="related">
            <div class="spread">
              <h3>引用 {{ model }} 的接口</h3>
              <button class="wb-btn" v-if="canWrite" @click="action('引用模型')">
                <AppIcon name="plus" />添加引用
              </button>
            </div>
            <button
              v-for="r in related"
              :key="r.api.id"
              class="wb-ref"
              @click="openRelated(r.api.id)"
            >
              <span class="wb-badge wb-verb" :class="r.api.method">{{ r.api.method }}</span>
              <b>{{ r.api.summary || r.api.name }}</b><code>{{ r.api.path }}</code
              ><span class="muted">{{ r.positions.join('、') || '接口契约' }}</span>
            </button>
            <p class="wb-empty" v-if="!related.length">暂无关联接口</p>
            <p v-if="tools?.affected.length" class="muted">
              删除前需解除以下引用 · {{ tools.affected.map((o) => o.name).join('、') }}
            </p>
          </div>
          <ModelVersions
            v-else-if="onlineMode && activeOnlineModel"
            :key="activeOnlineModel.id + ':' + activeOnlineModel.rev"
            :model="activeOnlineModel"
            @details="openOnlineSchema(activeOnlineModel)"
          />
          <div v-else class="related">
            <template v-if="tab === 2">
              <h2>关联接口（{{ boundRows.length }}）</h2>
              <div v-if="!boundRows.length" class="notice">
                该模型尚未被任何接口引用。可在接口页「请求体」或响应区绑定模型。
              </div>
              <div v-else class="row" style="gap: 6px; flex-wrap: wrap">
                <button
                  v-for="r in boundRows"
                  :key="r.key"
                  class="wb-btn"
                  :title="r.kind === 'request' ? '请求体绑定' : `响应 ${r.status} 绑定`"
                  @click="openApiById(r.apiId)"
                >
                  <span class="method" :class="r.method">{{ methodLabel(r.method) }}</span>
                  <span>{{ r.name }}</span>
                  <span class="tag">{{
                    r.kind === 'request' ? '请求体' : `响应 ${r.status}`
                  }}</span>
                </button>
              </div>
            </template>
            <template v-else>
              <h2>样例检查（{{ sampleChecks.length }}）</h2>
              <div v-if="!sampleChecks.length" class="notice">暂无绑定接口样例可校验。</div>
              <div v-for="chk in sampleChecks" :key="chk.key" class="panel chkRow">
                <div class="spread">
                  <button type="button" class="link" @click="openApiById(chk.apiId)">
                    {{ chk.title }}
                  </button>
                  <span v-if="chk.noSample" class="mute">暂无可校验样例</span>
                  <span
                    v-else-if="!chk.missing.length && !chk.mismatches.length"
                    class="badge passBadge"
                  >
                    字段完整
                  </span>
                  <span v-else class="badge failBadge">存在问题</span>
                </div>
                <div v-if="chk.missing.length" class="sub failText">
                  缺少必填字段：<span class="mono">{{ chk.missing.join('、') }}</span>
                </div>
                <div v-if="chk.mismatches.length" class="sub failText">
                  类型 / 格式问题：<span class="mono">{{ chk.mismatches.join('、') }}</span>
                </div>
              </div>
            </template>
          </div>
        </template>
        <div v-else class="blank">
          <div class="bigcube"><AppIcon name="gem" /></div>
          <h2>
            {{
              dataSource.onlineLoading.value
                ? '正在加载模型…'
                : dataSource.onlineError.value
                  ? '模型加载失败'
                  : '模型库中还没有模型'
            }}
          </h2>
          <p class="muted" v-if="canWrite">新建可复用的数据结构，或从已有接口和源码中提取模型。</p>
          <div class="wb-actions" v-if="canWrite">
            <button class="wb-btn wb-primary" @click="action('新建模型')">
              <AppIcon name="plus" />新建模型
            </button>
            <button class="wb-btn" v-if="onlineMode" @click="$router.push('/formats?target=online&source=code&from=models')">
              从 Java / Python 源码导入
            </button>
          </div>
        </div>
      </section>
    </section>
  </div>
  <ModelTools v-if="onlineMode && canWrite" ref="tools" :model="activeOnlineModel" />
  <WorkbenchDialog v-if="dialog && canWrite" :title="dialog" @close="dialog = ''">
    <form v-if="dialog === '新建模型'" @submit.prevent="onAddModel" class="row">
      <input
        class="field"
        placeholder="新模型名称"
        aria-label="新模型名称"
        v-model="newModelName"
      /><button class="btn primary">新增模型</button>
    </form>
    <div class="localEdit" v-else>
      <p class="sub">修改实时保存到本机</p>

      <div class="panel">
        <div class="spread">
          <div class="row">
            <input
              v-if="editable"
              class="field mono"
              style="width: 180px"
              :value="active?.name"
              :aria-label="'模型名称'"
              title="模型名称（失焦保存）"
              @change="onRenameModel"
            />
            <h3 v-else style="margin: 0">{{ active?.name }}</h3>
            <span class="sub">共 {{ active?.fields.length ?? 0 }} 个字段</span>
            <span v-if="active" class="mute mono" :title="'稳定模型 ID（接口引用使用）'">{{
              active.id
            }}</span>
          </div>
        </div>
        <p v-if="active?.description" class="sub">{{ active.description }}</p>

        <STable
          v-if="active?.fields.length"
          cls="modelFields"
          :heads="
            editable
              ? ['字段名称', '类型', '必填', '说明', '']
              : ['字段名称', '类型', '必填', '说明']
          "
        >
          <tr v-for="(f, fi) in active.fields" :key="fi" :class="{ editing: editingField === fi }">
            <td class="fieldSummary">
              <button
                type="button"
                :aria-expanded="editingField === fi"
                @click="editingField = editingField === fi ? null : fi"
              >
                <strong>{{ f[0] || '未命名字段' }}</strong>
                <span class="tag">{{ f[1] }} · {{ f[3] ? '必填' : '可选' }}</span>
                <span class="link">{{ editingField === fi ? '收起' : '展开' }}</span>
                <span class="fieldDescription">{{ f[2] || '暂无说明' }}</span>
              </button>
            </td>
            <td>
              <input
                type="text"
                class="mono"
                autocomplete="off"
                placeholder="字段名称（可写嵌套路径如 payment.method）"
                :value="f[0]"
                :disabled="!editable"
                @input="
                  models.updateField(activeIndex, fi, 0, ($event.target as HTMLInputElement).value)
                "
              />
            </td>
            <td>
              <select
                :value="f[1]"
                :disabled="!editable"
                aria-label="字段类型"
                @change="
                  models.updateField(activeIndex, fi, 1, ($event.target as HTMLSelectElement).value)
                "
              >
                <option v-for="t in MODEL_FIELD_TYPES" :key="t" :value="t">{{ t }}</option>
              </select>
            </td>
            <td style="text-align: center; width: 56px">
              <input
                type="checkbox"
                :checked="f[3] === true"
                :disabled="!editable"
                :aria-label="`字段 ${f[0]} 必填`"
                title="必填字段（样例校验缺失时报告路径）"
                @change="
                  models.toggleFieldRequired(
                    activeIndex,
                    fi,
                    ($event.target as HTMLInputElement).checked,
                  )
                "
              />
            </td>
            <td>
              <input
                type="text"
                autocomplete="off"
                placeholder="说明"
                :value="f[2]"
                :disabled="!editable"
                @input="
                  models.updateField(activeIndex, fi, 2, ($event.target as HTMLInputElement).value)
                "
              />
            </td>
            <td v-if="editable" style="width: 40px; text-align: center">
              <button class="icon" title="删除字段" aria-label="删除字段" @click="removeField(fi)">
                <AppIcon name="x" :size="14" />
              </button>
            </td>
          </tr>
        </STable>
        <div v-else class="empty">
          {{
            editable
              ? '该模型还没有字段。点击下方「添加字段」开始定义 schema。'
              : '该模型还没有字段。'
          }}
        </div>

        <div v-if="editable" class="actions" style="justify-content: flex-start">
          <button class="btn" @click="addField"><AppIcon name="plus" :size="15" />添加字段</button>
        </div>
      </div>
    </div>
  </WorkbenchDialog>
</template>
<style scoped>
.blank {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  gap: 14px;
  flex: 1;
  padding: 20px;
}
.related .wb-ref {
  width: 100%;
  white-space: normal;
  text-align: left;
  overflow-wrap: anywhere;
}
.related p,
.related h3,
.localEdit .row {
  overflow-wrap: anywhere;
}

.localEdit .row {
  flex-wrap: wrap;
}
.sf-workbench .wb-menu.importMenu {
  right: -48px;
}
@media (max-width: 760px) {
  .sf-workbench .refreshModel {
    margin-left: auto;
  }
  .sf-workbench .modelstatus {
    display: none;
  }
}
</style>
<style scoped>
.passBadge {
  color: var(--green, #16a34a);
}
.failBadge {
  color: var(--red, #dc2626);
}
.failText {
  color: var(--red, #dc2626);
  margin: 4px 0 0;
}
.chkRow {
  padding: 6px 10px;
}
</style>

<style scoped>
.fieldSummary {
  display: none;
}
@media (max-width: 760px) {
  .localEdit :deep(table.modelFields),
  .localEdit :deep(.modelFields tbody) {
    display: block;
    min-width: 0;
    width: 100%;
  }
  .localEdit :deep(.modelFields thead),
  .localEdit :deep(.modelFields tr:not(.editing) td:not(:first-child)) {
    display: none;
  }
  .localEdit :deep(.modelFields tr) {
    display: grid;
    grid-template-columns: minmax(0, 1fr) 74px;
    padding: 6px 10px;
    border-bottom: 1px solid var(--line);
  }
  .localEdit :deep(.modelFields td) {
    display: block;
    border: 0;
    padding: 4px 0;
    width: auto;
    height: auto;
    min-width: 0;
  }
  .fieldSummary,
  .localEdit :deep(.modelFields td:nth-child(2)) {
    grid-column: 1/-1;
  }
  .fieldSummary button {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto auto;
    width: 100%;
    gap: 8px;
    text-align: left;
    padding: 4px 0;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .fieldDescription {
    grid-column: 1/-1;
    color: var(--muted);
  }
  .localEdit :deep(.modelFields input[type='text']),
  .localEdit :deep(.modelFields select) {
    width: 100%;
    border: 1px solid var(--line);
    border-radius: 5px;
    height: 36px;
  }
  .localEdit :deep(.modelFields td:nth-child(4)) {
    display: flex;
    align-items: center;
    gap: 4px;
    margin: auto;
  }
  .localEdit :deep(.modelFields td:nth-child(4))::after {
    content: '必填';
  }
  .localEdit :deep(.modelFields td:last-child button.icon) {
    color: var(--red);
    height: 36px;
    width: 40px;
  }
}
</style>
