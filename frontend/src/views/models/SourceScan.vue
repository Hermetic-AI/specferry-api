<script setup lang="ts">
import { watch, computed, ref, shallowRef } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useRoute, useRouter } from 'vue-router'
import { openProjectRequest, useOriginRequest } from '@/composables/openProjectRequest'
import { resolveSources } from './sourceFiles'
import { sourcePlan, prepareImport, pendingNames, type Candidate } from './sourcePlan'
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
const mode = ref<'full' | 'api' | 'skip'>('full')
const link = ref(true)
const directoryInput = ref<HTMLInputElement>()
const indexed = ref(0)
const plan = computed(() =>
  prepareImport(rows.value, selected.value, ds.onlineObjects.value, mode.value, link.value),
)
const needsFiles = computed(() => mode.value === 'full' && plan.value.missing.size > 0)
watch(
  () => plan.value.missing.size,
  (n) => {
    if (!n) mode.value = 'full'
  },
)
const route = useRoute()
const router = useRouter()
const origin = useOriginRequest()
const back = computed(() =>
  route.query.from === 'models'
    ? '/models'
    : route.query.from === 'api'
      ? '/api'
      : '/formats?target=online',
)
const files = shallowRef<File[]>([])
const dragging = ref(false),
  filter = ref('全部'),
  query = ref('')
const apiCount = computed(() => rows.value.filter((row) => row.key.startsWith('operation ')).length)
const visible = computed(() =>
  rows.value.filter(
    (r) =>
      (filter.value === '全部' ||
        r.key.startsWith(filter.value === '接口' ? 'operation ' : 'schema ')) &&
      r.key.toLowerCase().includes(query.value.toLowerCase()),
  ),
)
const ready = computed(
  () =>
    !!ds.onlineSnapshot.value && platform.can('contract.write') && !busy.value && !writing.value,
)
function reset() {
  mode.value = 'full'
  indexed.value = 0
  link.value = true
  files.value = []
  rows.value = []
  notes.value = []
  error.value = ''
  selected.value = new Set()
  query.value = ''
  filter.value = '全部'
}
function read(e: Event) {
  const input = e.target as HTMLInputElement
  void collect(Array.from(input.files ?? []), input.webkitdirectory)
  input.value = ''
}
function drop(e: DragEvent) {
  dragging.value = false
  void collect(Array.from(e.dataTransfer?.files ?? []))
}
function checkAll(enabled: boolean) {
  const next = new Set(selected.value)
  for (const r of visible.value)
    if (r.change) {
      if (enabled) next.add(r.key)
      else next.delete(r.key)
    }
  selected.value = next
}
async function collect(incoming: File[], directory = false) {
  if (!ready.value || !incoming.length) return
  const chosen = incoming.filter(
    (f) =>
      /\.(java|py)$/i.test(f.name) &&
      !/(^|\/)(node_modules|src\/test|__pycache__|build|target|venv|\.venv|\.git|\.gradle|site-packages)\//.test(
        f.webkitRelativePath,
      ),
  )
  if (!chosen.length) {
    error.value = '没有找到 .java 或 .py 源文件。请先解压压缩包，或使用“选择目录”读取子目录。'
    return
  }
  const merged = Array.from(
    new Map(
      [...files.value, ...(directory ? [] : chosen)].map((f) => [
        f.webkitRelativePath || f.name + '-' + f.size + '-' + f.lastModified,
        f,
      ]),
    ).values(),
  )
  busy.value = true
  error.value = ''
  const nextActions = onlineActions()
  const snapshot = ds.onlineSnapshot.value
  const previous = new Map(rows.value.map((r) => [r.key, selected.value.has(r.key)]))
  filter.value = '全部'
  query.value = ''
  try {
    const { result, files: resolved } = await resolveSources(
      merged,
      directory ? chosen : [],
      new Set(ds.onlineObjects.value.filter((o) => o.kind === 'schema').map((o) => o.name)),
    )
    if (directory) indexed.value = chosen.length
    mode.value = 'full'
    link.value = true
    const candidates = sourcePlan(result, ds.onlineObjects.value, platform.can('manual.write'))
    actions = nextActions
    base.value = snapshot
    files.value = resolved
    notes.value = result.warnings
    rows.value = candidates
    selected.value = new Set(
      candidates.filter((r) => r.change && (previous.get(r.key) ?? !r.before)).map((r) => r.key),
    )
    if (!candidates.length)
      error.value =
        '未识别到接口或模型。请检查方法上是否有静态路由，或另选含实例字段的 DTO。常量路径、仅含继承字段的类和普通脚本不能直接提取。'
  } catch (err) {
    error.value = String(err) + '。请分批选择文件，避免同名模型或重复路由。'
  } finally {
    busy.value = false
  }
}
const emit = defineEmits<{ imported: [] }>()
async function apply() {
  if (!ready.value || error.value || stale.value || needsFiles.value || !plan.value.changes.length)
    return
  const focus = origin.value?.id
  if (await actions.submit(plan.value.changes, '已导入所选源码结构', focus)) {
    rows.value = []
    notes.value = []
    if (!focus) emit('imported')
  }
}
</script>
<template>
  <section class="scan" :class="{ reviewing: rows.length }">
    <header>
      <button v-if="origin" class="link" @click="openProjectRequest(router, origin.id)">返回原接口</button>
      <RouterLink v-else :to="back"
        ><AppIcon name="chevron-right" />
        {{
          route.query.from === 'models'
            ? '数据模型'
            : route.query.from === 'api'
              ? '接口调试'
              : '导入与导出'
        }}</RouterLink
      ><span>/</span>源码导入
    </header>
    <div class="hero">
      <div>
        <h1>从源码导入</h1>
        <p>从代码中提取接口、模型和注释。源码在本机解析，确认后只提交所选结构。</p>
      </div>
      <div class="destination">
        <AppIcon name="boxes" /> {{ platform.currentProject?.displayName }} / {{ platform.currentLine?.name }} · r{{ ds.onlineRev.value }}
      </div>
    </div>
    <p v-if="origin" class="notice">
      {{ origin.method }} {{ origin.path }} · {{ origin.name }}
      <span v-if="pendingNames(origin.raw.contract).size"> · 待补充 {{ [...pendingNames(origin.raw.contract)].join('、') }}</span>
    </p>
    <div class="sourceGrid" :class="{ compact: rows.length }">
      <div
        class="drop"
        :class="{ dragging }"
        @dragover.prevent="dragging = true"
        @dragleave.self="dragging = false"
        @drop.prevent="drop"
      >
        <div class="art"><AppIcon name="code" :size="29" /></div>
        <div>
          <h2>
            {{
              busy
                ? '正在解析…'
                : files.length
                  ? '已读取 ' + files.length + ' 个源文件'
                  : '拖放 Java 或 Python 文件到这里'
            }}
          </h2>
          <p>.java · .py　按需解析最多 300 个文件，合计 5 MB</p>
        </div>
        <div class="buttons">
          <label class="btn primary" :class="{ off: !ready }"
            ><AppIcon name="upload" />{{ files.length ? '补充文件' : '选择源码文件'
            }}<input type="file" multiple accept=".java,.py" :disabled="!ready" @change="read"
          /></label>
          <label class="btn" :class="{ off: !ready }"
            ><AppIcon name="folder-open" />{{ files.length ? '查找 Java 依赖' : '选择项目目录'
            }}<input
              ref="directoryInput"
              type="file"
              multiple
              webkitdirectory
              :disabled="!ready"
              @change="read"
          /></label>
          <button v-if="files.length" class="link" :disabled="busy || writing" @click="reset">
            清空
          </button>
        </div>
      </div>
      <aside v-if="!rows.length">
        <h3>应该选哪些文件？</h3>
        <div class="guide">
          <b>Java</b>
          <div>
            <strong>Spring MVC</strong>
            <p>
              可单选 Controller，再选择项目根目录跨模块查找 DTO。支持 @GetMapping、@PostMapping
              和指定 HTTP 方法的 @RequestMapping。
            </p>
          </div>
        </div>
        <div class="guide">
          <b>Python</b>
          <div>
            <strong>FastAPI / Pydantic</strong>
            <p>选择包含 @app.get、@router.post 等路由的文件，以及定义 BaseModel 的模块。</p>
          </div>
        </div>
      </aside>
    </div>
    <p v-if="!ds.onlineSnapshot.value" class="notice">
      {{ ds.onlineError.value || '正在读取项目快照…' }}
    </p>
    <p v-if="error" role="alert" class="warn">
      {{ error }} <button v-if="rows.length" class="link" @click="error = ''">保留原预览</button>
    </p>
    <details v-if="notes.length" class="warnings" :open="!rows.length">
      <summary>解析提示 · {{ notes.length }} 项</summary>
      <p v-for="n in notes" :key="n">{{ n }}</p>
    </details>
    <p v-if="indexed">已索引 {{ indexed }} 个源文件 · 当前解析 {{ files.length }} 个文件</p>
    <details v-if="files.length" class="filelist">
      <summary>已选文件 · {{ files.length }}</summary>
      <p v-for="(f, i) in files" :key="i">{{ f.webkitRelativePath || f.name }}</p>
    </details>
    <div v-if="!rows.length" class="steps">
      <div><b>01</b>选择同一业务模块的源码</div>
      <div><b>02</b>核对路径、字段和依赖</div>
      <div><b>03</b>确认导入当前项目</div>
    </div>
    <template v-else>
      <div class="toolbarSrc">
        <h2>导入预览</h2>
        <div class="segments">
          <button
            v-for="t in ['全部', '接口', '模型']"
            :key="t"
            :class="{ chosen: filter === t }"
            @click="filter = t"
          >
            {{ t }}
            {{ t === '全部' ? rows.length : t === '接口' ? apiCount : rows.length - apiCount }}
          </button>
        </div>
        <input class="field" type="search" v-model.trim="query" placeholder="搜索路径或模型名" />
      </div>
      <p>默认勾选新增项，自动带入依赖模型。更新仅补充缺失内容，保留已有字段、说明和测试。</p>
      <section v-if="plan.missing.size" class="resolve">
        <div class="resolveHead">
          <div>
            <h3>有 {{ plan.missing.size }} 个模型待补充</h3>
            <p>
              选择项目根目录，按 Java 类名和导入路径查找嵌套依赖。Python
              请通过「补充文件」添加定义。
            </p>
          </div>
          <button class="btn" :disabled="!ready" @click="directoryInput?.click()">
            <AppIcon name="folder-open" />自动查找依赖
          </button>
        </div>
        <details>
          <summary>查看缺失模型</summary>
          <p v-for="[key, names] in plan.reasons" :key="key">
            {{ key.slice(key.indexOf(' ') + 1) }} · {{ names.join('、') }}
          </p>
        </details>
        <div class="options">
          <label><input type="radio" v-model="mode" value="full" />补齐后导入</label>
          <label><input type="radio" v-model="mode" value="api" />仅导入接口</label>
          <label><input type="radio" v-model="mode" value="skip" />跳过不完整项</label>
        </div>
        <p v-if="mode === 'api'">
          本次不写入模型。未关联的类型保留名称，下次从源码导入同名模型时可确认关联。
        </p>
        <p v-if="mode === 'skip'">仅提交依赖完整的已选项。若全部跳过，可改选「仅导入接口」。</p>
      </section>
      <section v-if="plan.links.length" class="resolve">
        <label
          ><input type="checkbox" v-model="link" />同步关联
          {{ plan.links.length }} 个已有接口的待补充模型</label
        >
        <p v-for="item in plan.links" :key="item">{{ item }}</p>
      </section>
      <div class="list">
        <div class="listHead">
          <button class="link" @click="checkAll(true)" :disabled="writing">全选当前列表</button
          ><button class="link" @click="checkAll(false)" :disabled="writing">取消全选</button>
        </div>
        <p v-if="!visible.length">没有匹配项</p>
        <div v-for="r in visible" :key="r.key" class="candidate">
          <label
            ><input
              type="checkbox"
              v-model="selected"
              :value="r.key"
              :disabled="!r.change || writing || busy"
            />
            <span class="kind" :class="{ api: r.key.startsWith('operation ') }">{{
              r.key.startsWith('schema ') ? '模型' : '接口'
            }}</span><strong>{{ r.key.slice(r.key.indexOf(' ') + 1) }}</strong>
            <small v-if="selected.has(r.key) && !plan.included.has(r.key)">已跳过</small
            ><small v-else-if="plan.reasons.has(r.key)">待补充</small
            ><small v-if="!selected.has(r.key) && plan.included.has(r.key)">随依赖导入</small
            ><em>{{ !r.before ? '新增' : r.change ? '可更新' : '无变化' }}</em></label
          >
          <details>
            <summary v-if="!r.before">查看识别内容</summary>
            <summary v-else>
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
{{
                  JSON.stringify(
                    plan.previews.get(r.key) ?? (r.before ? r.after : r.change?.object),
                    null,
                    2,
                  )
                }}</pre>
            </div>
          </details>
        </div>
      </div>
      <footer>
        <div>
          <p v-if="stale" class="warn">项目版本已变化，请清空后重新选择源文件。</p>
          <p v-else-if="needsFiles" class="warn">
            请补齐 {{ plan.missing.size }} 个模型或选择其他导入策略
          </p>
          <span v-else>已选 {{ plan.changes.length }} 项 · 请核对路径前缀和复杂类型</span>
        </div>
        <button
          class="btn primary"
          :disabled="!ready || !!error || stale || needsFiles || !plan.changes.length"
          @click="apply"
        >
          确认导入 {{ plan.changes.length }} 项
        </button>
      </footer></template
    >
  </section>
</template>
<style scoped>
.resolve {
  margin-top: 16px;
  padding: 16px 20px;
  background: color-mix(in srgb, var(--light) 46%, var(--bg));
  border: 1px solid var(--light);
  border-radius: 12px;
}
.resolveHead,
.options,
.resolve label {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.resolveHead {
  justify-content: space-between;
}
.resolve details {
  margin: 8px 0;
  font-size: 13px;
}
.options {
  border-top: 1px solid var(--line);
  padding-top: 12px;
  gap: 12px 24px;
}
.resolve label {
  cursor: pointer;
  gap: 6px;
}
.resolve input {
  accent-color: var(--solid);
}

.scan {
  flex: none;
  width: min(1080px, 100%);
  margin: 0 auto;
  padding: clamp(16px, 3vw, 40px);
  background: var(--bg);
  color: var(--ink);
  border: 1px solid var(--line);
  border-radius: 16px;
  font-size: 14px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.scan header,
header a,
.hero,
.destination,
.buttons,
.guide,
.steps,
.steps div,
.toolbarSrc,
.segments,
.listHead,
.candidate label,
footer {
  display: flex;
  align-items: center;
  gap: 12px;
}
.scan header,
header a {
  font-size: 13px;
  color: var(--muted);
  text-decoration: none;
  gap: 8px;
}
header a:hover,
summary,
.kind,
.steps b {
  color: var(--accent);
}
header .ic {
  transform: rotate(180deg);
}
h1,
h2,
h3,
p {
  margin: 0;
}
h1 {
  font-size: 26px;
  letter-spacing: -0.5px;
}
h2,
h3 {
  font-size: 17px;
}
p {
  color: var(--muted);
  font-size: 13px;
  line-height: 1.8;
  margin-top: 5px;
}
.hero,
footer {
  justify-content: space-between;
  flex-wrap: wrap;
}
.hero {
  margin: 24px 0 26px;
}
.destination {
  gap: 7px;
  color: var(--accent);
  background: var(--light);
  border-radius: 8px;
  padding: 6px 12px;
  font-weight: 600;
}
.sourceGrid {
  display: grid;
  grid-template-columns: 1.45fr 1fr;
  gap: 24px;
}
.drop,
aside {
  border-radius: 14px;
  padding: 24px;
  min-width: 0;
}
.drop {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  gap: 20px;
  background: color-mix(in srgb, var(--light) 38%, var(--bg));
  border: 1.5px dashed color-mix(in srgb, var(--solid) 42%, var(--line));
}
.drop.dragging {
  background: var(--light);
  border-color: var(--solid);
}
.art {
  display: grid;
  place-items: center;
  width: 60px;
  height: 60px;
  color: var(--solid);
  border-radius: 16px;
  background: var(--bg);
  box-shadow: 0 4px 16px #224aa019;
  border: 1px solid var(--light);
}
.buttons,
.toolbarSrc,
.candidate label {
  flex-wrap: wrap;
}
.buttons {
  justify-content: center;
  gap: 9px;
}
.buttons label.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  flex-direction: row;
  white-space: nowrap;
}
.buttons label {
  position: relative;
  overflow: hidden;
  cursor: pointer;
  height: 38px;
  padding: 0 14px;
}
.buttons input {
  position: absolute;
  inset: 0;
  width: 100%;
  opacity: 0;
  cursor: pointer;
}
.buttons label:focus-within {
  outline: 2px solid var(--solid);
}
.off {
  opacity: 0.55;
}
aside,
.list {
  border: 1px solid var(--line);
}
.guide {
  align-items: flex-start;
  margin-top: 20px;
  gap: 10px;
}
.guide + .guide {
  border-top: 1px solid var(--line);
  padding-top: 18px;
}
.guide b,
.kind {
  flex: none;
  white-space: nowrap;
  padding: 2px 7px;
  background: var(--light);
  color: var(--accent);
  font-size: 12px;
  border-radius: 5px;
}
.kind.api {
  background: #dcf8f0;
  color: #087656;
}
.guide:first-of-type b {
  background: #fff1df;
  color: #ac580b;
}
.steps {
  margin-top: 28px;
  justify-content: space-around;
  background: var(--soft);
  padding: 18px;
  border-radius: 10px;
  font-size: 13px;
  color: var(--text);
  flex-wrap: wrap;
}
.steps b {
  font: 600 14px monospace;
}
.reviewing .hero {
  margin: 12px 0 16px;
}
.reviewing .toolbarSrc {
  margin-top: 14px;
}
.reviewing .candidate {
  padding-block: 10px;
}
.compact {
  grid-template-columns: 1fr;
}
.compact .drop {
  flex-direction: row;
  flex-wrap: wrap;
  justify-content: space-between;
  text-align: left;
  padding: 16px 20px;
  gap: 14px;
}
.compact .art {
  width: 42px;
  height: 42px;
}
.compact .buttons {
  margin-left: auto;
}
summary {
  cursor: pointer;
  font-size: 13px;
}
.warnings,
.filelist,
.warn {
  padding: 10px 14px;
  margin-top: 12px;
  background: var(--soft);
  border-radius: 8px;
  max-height: 170px;
  overflow: auto;
}
.warn,
.warnings summary {
  color: var(--orange);
}
.toolbarSrc {
  margin: 25px 0 10px;
}
.toolbarSrc input {
  max-width: 225px;
  margin-left: auto;
}
.segments {
  gap: 3px;
  padding: 4px;
  background: var(--soft);
  border-radius: 9px;
}
.segments button {
  font-size: 13px;
  color: var(--muted);
  padding: 6px 12px;
  border-radius: 6px;
}
.segments .chosen {
  color: var(--accent);
  background: var(--bg);
  box-shadow: 0 1px 4px #1b325b17;
}
.list {
  margin: 14px 0;
  border-radius: 12px;
  overflow: hidden;
}
.listHead,
.list > p {
  background: var(--soft);
  padding: 10px 18px;
}
.candidate {
  border-top: 1px solid var(--line);
  padding: 14px 18px;
}
.candidate label {
  cursor: pointer;
}
.candidate strong {
  font:
    600 14px/1.6 Consolas,
    monospace;
  min-width: 0;
}
.candidate em {
  font-size: 13px;
  margin-left: auto;
  color: var(--green, #08805c);
  font-style: normal;
}
.candidate details {
  margin: 6px 0 0 28px;
}
.compare {
  display: flex;
  gap: 10px;
}
.compare pre {
  flex: 1;
  min-width: 0;
  max-height: 270px;
  overflow: auto;
  font-size: 12px;
  background: var(--soft);
  padding: 12px;
  border-radius: 8px;
}
footer {
  position: sticky;
  bottom: 0;
  background: var(--bg);
  padding: 16px 0;
  border-top: 1px solid var(--line);
  z-index: 2;
}
footer div {
  flex: 1;
  min-width: min(250px, 100%);
}
footer .warn {
  margin: 0;
}
@media (max-width: 930px) {
  .sourceGrid {
    grid-template-columns: 1fr;
  }
  .steps {
    align-items: flex-start;
    flex-direction: column;
  }
  .drop,
  aside {
    padding: 18px;
  }
  .toolbarSrc input {
    max-width: 100%;
  }
}
@media (max-width: 560px) {
  .compare {
    flex-direction: column;
  }
  .scan {
    padding: 14px;
  }
  .compact .art {
    display: none;
  }
  .compact .buttons {
    margin: 0;
  }
  .buttons label {
    padding: 0 9px;
  }
  h1 {
    font-size: 22px;
  }
  .hero {
    margin: 16px 0;
  }
  .candidate {
    padding: 12px;
  }
}
</style>
