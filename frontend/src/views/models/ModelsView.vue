<script setup lang="ts">
import ModelTools from './ModelTools.vue'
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

/**
 * 数据模型页（可编辑实化）：
 * Order / Payment / User 页签来自 models store（localStorage 持久化）；
 * 字段表行内编辑（名称 / 类型 / 必填 / 说明 + 加行删行），编辑需 design 权限；
 * 关联接口按接口 modelRefs（稳定模型 ID）反查，改名 / 移动后关联不变；
 * 用绑定接口的请求体 / 保存响应示例校验必填与对象 / 数组类型，展示缺失字段路径。
 */
const { openLocal } = useApiNavigation()
const apis = useApis()
const models = useModels()
const project = useProject()
const session = useSession()
const ui = useUi()
const dataSource = useDataSource()

/** F04：在线模式下模型页直接读取协作线快照中的 schema 对象（只读，不展示/编辑本地模型） */
const dsMode = computed(() => dataSource.mode.value)
const onlineMode = computed(() => dsMode.value === 'online')
const onlineModels = computed<OnlineObjectVM[]>(() =>
  onlineMode.value
    ? dataSource.onlineObjects.value.filter((o) => o.kind === 'schema')
    : [],
)
const activeOnlineModel = computed(() =>
  onlineModels.value.find(o => o.id === dataSource.selectedModel.value) ?? onlineModels.value[0],
)

interface OnlineField {
  name: string
  type: string
  required: boolean
  description: string
}

function rec(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

/** 从扁平 IR schema 对象中提取字段（兼容 JSON Schema properties 与 fields 数组两种形态） */
function onlineFieldsOf(obj: OnlineObjectVM): OnlineField[] {
  const raw = obj.raw
  const schema = rec(raw['schema'])
  const props = rec(schema?.['properties'])
  const required = Array.isArray(schema?.['required'])
    ? (schema['required'] as unknown[]).filter((x): x is string => typeof x === 'string')
    : []
  if (props) {
    return Object.entries(props).map(([name, def]) => {
      const d = rec(def) ?? {}
      return {
        name,
        type: typeof d['type'] === 'string' ? d['type'] : 'any',
        required: required.includes(name),
        description: typeof d['description'] === 'string' ? d['description'] : '',
      }
    })
  }
  const fields = Array.isArray(raw['fields']) ? raw['fields'] : []
  return fields
    .map((f): OnlineField | null => {
      if (Array.isArray(f)) {
        return {
          name: String(f[0] ?? ''),
          type: String(f[1] ?? 'any'),
          description: String(f[2] ?? ''),
          required: f[3] === true,
        }
      }
      const d = rec(f)
      if (!d) return null
      return {
        name: String(d['name'] ?? ''),
        type: String(d['type'] ?? 'any'),
        required: d['required'] === true,
        description: String(d['description'] ?? ''),
      }
    })
    .filter((x): x is OnlineField => !!x && !!x.name)
}

const onlineFieldRows = computed<OnlineField[]>(() =>
  activeOnlineModel.value ? onlineFieldsOf(activeOnlineModel.value) : [],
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

/** 是否可编辑（对应 can('design')；只读时控件禁用、增删按钮隐藏；在线模式始终只读） */
const editable = computed(() => !onlineMode.value && session.can('design'))

/** 当前页签（project.view 复用为页签下标，越界时收敛到最后一个模型） */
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
watch(activeIndex,()=>{editingField.value=null})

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
        out.push({ key: `${apiId}:req`, apiId, title: `${baseTitle} · 请求体`, noSample: true, missing: [], mismatches: [] })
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
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>数据模型</h1>
        <p v-if="onlineMode" class="sub measured">
          共 {{ onlineModels.length }} 个模型
        </p>
        <p v-else class="sub measured">
          订单中心 / 公共 Schema{{ editable ? ' · 行内编辑实时保存到本机' : ' · 只读' }}
        </p>
      </div>
      <div class="row">
        <button
          v-if="onlineMode"
          type="button"
          class="btn"
          :disabled="dataSource.onlineLoading.value"
          @click="dataSource.refreshOnline()"
        >
          <AppIcon name="refresh-cw" :size="15" />刷新模型
        </button>
      </div>
    </div>

    <!-- F04：在线模式：快照中的 schema 对象（只读统一 ViewModel） -->
    <template v-if="onlineMode">
      <div v-if="dataSource.onlineError.value" class="notice">
        {{ dataSource.onlineError.value }}
      </div>
      <div v-else-if="dataSource.onlineLoading.value && !onlineModels.length" class="notice">
        正在加载模型…
      </div>
      <template v-else>
        <ModelTools :model="activeOnlineModel" />
        <div class="tabs">
          <button
            v-for="m in onlineModels"
            :key="m.id"
            :class="{ active: activeOnlineModel === m }"
            @click="dataSource.selectedModel.value = m.id"
          >
            {{ m.name }}
          </button>
        </div>
        <div v-if="activeOnlineModel" class="panel">
          <div class="spread">
            <div class="row">
              <h3 style="margin: 0">{{ activeOnlineModel.name }}</h3>
              <span class="sub">共 {{ onlineFieldRows.length }} 个字段</span>
            </div>
            <button type="button" class="btn" @click="openOnlineSchema(activeOnlineModel)">
              查看版本详情
            </button>
          </div>
          <p v-if="activeOnlineModel.summary" class="sub">{{ activeOnlineModel.summary }}</p>
          <STable v-if="onlineFieldRows.length" :heads="['字段名称', '类型', '必填', '说明']">
            <tr v-for="f in onlineFieldRows" :key="f.name">
              <td class="mono">{{ f.name }}</td>
              <td class="mono">{{ f.type }}</td>
              <td style="text-align: center">{{ f.required ? '是' : '否' }}</td>
              <td>{{ f.description || '—' }}</td>
            </tr>
          </STable>
          <div v-else class="empty">这个模型尚未定义字段。</div>
        </div>
        <div v-else class="empty">当前项目还没有数据模型。</div>
      </template>
    </template>

    <template v-else>
    <!-- 页签仅小屏兜底（≤1020px 侧栏隐藏）；宽屏用左侧模型清单切换 -->
    <div class="tabs onlySmall">
      <button
        v-for="(m, i) in models.models"
        :key="m.id"
        :class="{ active: activeIndex === i }"
        @click="project.view = i"
      >
        {{ m.name }}
      </button>
    </div>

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
          <span v-if="active" class="mute mono" :title="'稳定模型 ID（接口引用使用）'">{{ active.id }}</span>
        </div>
        <div class="row">
          <template v-if="editable">
            <input
              v-model="newModelName"
              class="field"
              style="width: 140px"
              placeholder="新模型名称"
              :aria-label="'新模型名称'"
              @keyup.enter="onAddModel"
            />
            <button class="btn" title="新增模型" @click="onAddModel">
              <AppIcon name="plus" :size="15" />新增模型
            </button>
            <button class="btn" title="删除当前模型" @click="onRemoveModel">
              <AppIcon name="x" :size="15" />删除模型
            </button>
          </template>
        </div>
      </div>
      <p v-if="active?.description" class="sub">{{ active.description }}</p>

      <STable
        v-if="active?.fields.length" cls="modelFields"
        :heads="editable ? ['字段名称', '类型', '必填', '说明', ''] : ['字段名称', '类型', '必填', '说明']"
      >
        <tr v-for="(f, fi) in active.fields" :key="fi" :class="{editing:editingField === fi}">
          <td class="fieldSummary">
            <button type="button" :aria-expanded="editingField===fi" @click="editingField=editingField===fi ? null : fi">
              <strong>{{ f[0] || '未命名字段' }}</strong>
              <span class="tag">{{ f[1] }} · {{ f[3] ? '必填' : '可选' }}</span>
              <span class="link">{{ editingField===fi ? '收起' : '展开' }}</span>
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
            <button
              class="icon"
              title="删除字段"
              aria-label="删除字段"
              @click="removeField(fi)"
            >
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
        <button class="btn" @click="addField">
          <AppIcon name="plus" :size="15" />添加字段
        </button>
      </div>
    </div>

    <h2>关联接口（{{ boundRows.length }}）</h2>
    <div v-if="!boundRows.length" class="notice">
      该模型尚未被任何接口引用。可在接口页「请求体」或响应区绑定模型。
    </div>
    <div v-else class="row" style="gap: 6px; flex-wrap: wrap">
      <button
        v-for="r in boundRows"
        :key="r.key"
        class="choice"
        :title="r.kind === 'request' ? '请求体绑定' : `响应 ${r.status} 绑定`"
        @click="openApiById(r.apiId)"
      >
        <span class="method" :class="r.method">{{ methodLabel(r.method) }}</span>
        <span>{{ r.name }}</span>
        <span class="tag">{{ r.kind === 'request' ? '请求体' : `响应 ${r.status}` }}</span>
      </button>
    </div>

    <h2>样例检查（{{ sampleChecks.length }}）</h2>
    <div v-if="!sampleChecks.length" class="notice">暂无绑定接口样例可校验。</div>
    <div v-for="chk in sampleChecks" :key="chk.key" class="panel chkRow">
      <div class="spread">
        <button type="button" class="link" @click="openApiById(chk.apiId)">{{ chk.title }}</button>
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
  </article>
</template>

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
.fieldSummary { display:none; }
@media(max-width:760px) {
  .page :deep(table.modelFields), .page :deep(.modelFields tbody) { display:block; min-width:0; width:100%; }
  .page :deep(.modelFields thead), .page :deep(.modelFields tr:not(.editing) td:not(:first-child)) { display:none; }
  .page :deep(.modelFields tr) { display:grid; grid-template-columns:minmax(0,1fr) 74px; padding:6px 10px; border-bottom:1px solid var(--line); }
  .page :deep(.modelFields td) { display:block; border:0; padding:4px 0; width:auto; height:auto; min-width:0; }
  .fieldSummary, .page :deep(.modelFields td:nth-child(2)) { grid-column:1/-1; }
  .fieldSummary button { display:grid; grid-template-columns:minmax(0,1fr) auto auto; width:100%; gap:8px; text-align:left; padding:4px 0; white-space:normal; overflow-wrap:anywhere; }
  .fieldDescription { grid-column:1/-1; color:var(--muted); }
  .page :deep(.modelFields input[type=text]), .page :deep(.modelFields select) { width:100%; border:1px solid var(--line); border-radius:5px; height:36px; }
  .page :deep(.modelFields td:nth-child(4)) { display:flex; align-items:center; gap:4px; margin:auto; }
  .page :deep(.modelFields td:nth-child(4))::after { content:'必填'; }
  .page :deep(.modelFields td:last-child button.icon) { color:var(--red); height:36px; width:40px; }
}
</style>
