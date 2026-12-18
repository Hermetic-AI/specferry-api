<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { scan } from './scan'
import { sourcePlan, selectPlan, type Candidate } from './sourcePlan'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { onlineActions, writing } from '@/composables/onlineActions'
const ds = useDataSource(),
  platform = usePlatform()
const rows = shallowRef<Candidate[]>([]),
  selected = ref(new Set<string>()),
  busy = ref(false),
  error = ref(''),
  notes = ref<string[]>([])
let actions = onlineActions()
const base = shallowRef<typeof ds.onlineSnapshot.value>()
const stale = computed(() => base.value !== ds.onlineSnapshot.value)
const plan = computed(() =>
  selectPlan(
    rows.value,
    selected.value,
    new Set(ds.onlineObjects.value.filter((o) => o.kind === 'schema').map((o) => o.name)),
  ),
)
async function read(e: Event) {
  const input = e.target as HTMLInputElement
  const files = Array.from(input.files ?? []).filter(
    (f) =>
      /\.(py|java)$/i.test(f.name) &&
      !/(^|\/)(node_modules|build|target|venv|\.venv|\.git)\//.test(f.webkitRelativePath),
  )
  input.value = ''
  busy.value = true
  error.value = ''
  rows.value = []
  notes.value = []
  actions = onlineActions()
  base.value = ds.onlineSnapshot.value
  try {
    if (!files.length) throw Error('请选择 Java 或 Python 文件')
    if (files.length > 300 || files.reduce((a, f) => a + f.size, 0) > 5000000)
      throw Error('单次最多 300 个源文件、共 5 MB，请按模块选择')
    const result = scan(
      await Promise.all(files.map(async (f) => ({ name: f.name, text: await f.text() }))),
    )
    notes.value = result.warnings
    rows.value = sourcePlan(result, ds.onlineObjects.value, platform.can('manual.write'))
    selected.value = new Set(rows.value.filter((r) => !r.before).map((r) => r.key))
    if (!rows.value.length) error.value = '未识别到支持的模型或路由'
  } catch (err) {
    error.value = String(err)
  } finally {
    busy.value = false
  }
}
async function apply() {
  if (stale.value || plan.value.missing.size || !plan.value.changes.length) return
  if (await actions.submit(plan.value.changes, '已导入所选源码结构')) {
    rows.value = []
    notes.value = []
  }
}
</script>
<template>
  <details class="scan">
    <summary>从 Java / Python 源码导入</summary>
    <p>
      本机解析 Spring MVC 和 FastAPI
      的静态路由与简单模型。动态注册、复杂类型和部分路由前缀需要人工核对。更新仅补充缺失字段，保留已有值、说明和测试。
    </p>
    <div class="row">
      <label class="btn"
        >选择源码文件<input
          hidden
          type="file"
          multiple
          accept=".java,.py"
          :disabled="busy || writing"
          @change="read"
      /></label>
      <label class="btn"
        >选择项目目录<input
          hidden
          type="file"
          webkitdirectory
          multiple
          :disabled="busy || writing"
          @change="read"
      /></label>
      <span v-if="busy">解析中…</span>
    </div>
    <p v-if="error">{{ error }}</p>
    <p v-if="notes.length">{{ notes.join(' · ') }}</p>
    <template v-if="rows.length">
      <p>共 {{ rows.length }} 项 · 默认勾选新增，自动带入依赖。已有对象需手动勾选更新。</p>
      <div class="list">
        <div v-for="r in rows" :key="r.key" class="candidate">
          <label
            ><input
              type="checkbox"
              v-model="selected"
              :value="r.key"
              :disabled="!r.change || writing"
            />
            {{ r.key }} · {{ !r.before ? '新增' : r.change ? '可更新' : '保持原样' }}
            <small v-if="!selected.has(r.key) && plan.included.has(r.key)">随依赖导入</small></label
          >
          <details>
            <summary>
              查看差异 · 补充 {{ r.additions.length }} 处 · 保留 {{ r.conflicts.length }} 处
            </summary>
            <p v-for="c in r.conflicts" :key="c">{{ c }}</p>
            <p v-for="a in r.additions" :key="a">＋ {{ a }}</p>
            <div class="compare">
              <pre v-if="r.before">
当前项目
{{ JSON.stringify(r.before, null, 2) }}</pre>
              <pre>
提交后
{{ JSON.stringify(r.before ? r.after : r.change?.object, null, 2) }}</pre>
            </div>
          </details>
        </div>
      </div>
      <p v-if="stale">项目版本已变化，请重新选择源文件比较。</p>
      <p v-if="plan.missing.size">
        缺少模型 {{ [...plan.missing].join('、') }}，请补充文件或取消相关项。
      </p>
      <button
        class="btn primary"
        :disabled="writing || stale || !!plan.missing.size || !plan.changes.length"
        @click="apply"
      >
        确认导入 {{ plan.changes.length }} 项
      </button>
    </template>
  </details>
</template>
<style scoped>
summary {
  cursor: pointer;
  color: #365deb;
}
.list {
  max-height: 420px;
  overflow: auto;
  margin: 12px 0;
}
.candidate {
  padding: 10px;
  border-bottom: 1px solid #8999b433;
}
.compare {
  display: flex;
  gap: 12px;
}
.compare pre {
  flex: 1;
  min-width: 0;
  max-height: 260px;
  overflow: auto;
  font-size: 12px;
}
.candidate details {
  margin: 6px 0 0 22px;
}
label {
  cursor: pointer;
}
</style>
