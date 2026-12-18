<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import PublishModal from './PublishModal.vue'
import MarkdownExport from './MarkdownExport.vue'
import DocNoteModal from './DocNoteModal.vue'
import { useSiteVersion } from '@/composables/useSiteVersion'
import ReleaseComparison from './ReleaseComparison.vue'
import SitePublishPanel from './SitePublishPanel.vue'
import { methodLabel } from '@/mocks/project'
import type { ResponseExample } from '@/mocks/apis'
import { pickExample, examplePayload } from '@/utils/examples'

/**
 * 接口文档页（原型 other() 的 docs 分支）：
 * 接口说明 / Markdown / 发布记录 三页签 + 文档接口下拉 + 发布流程。
 */
const TABS = ['接口说明', 'Markdown', '发布记录']

const router = useRouter()
const route = useRoute()
const apis = useApis()
const project = useProject()
const session = useSession()
const platform = usePlatform()
const { release } = useSiteVersion()
const ui = useUi()

/** 在线模式：使用成员站真实站点/发布数据，不展示本地模拟版本 */
const online = computed(() => platform.isOnline)

// 对应原型 changePage 的 view = 0（进入页面时页签复位）
onMounted(() => {
  project.view = 0
  applyFocus(route.query.focus)
})

const current = computed(() => apis.item())
const params = computed(() => current.value.params)
const desc = computed(() => project.summary())
const mdText = computed(() => project.markdown())

/** {{变量}} 高亮（复用 apis.highlight，同原型 highlight 辅助） */
const highlightUrl = computed(() => apis.highlight(current.value.url))

/** 文档→调试双向（接收端）：/docs?focus={itemId} 定位并高亮对应接口 */
const focusId = ref('')
const focusMissing = ref(false)
const focused = computed(() => !!focusId.value && focusId.value === current.value.id)

/** 按 focus 参数打开接口并高亮（按稳定 ID 查找；找不到时如实提示，不静默） */
function applyFocus(raw: unknown): void {
  focusId.value = ''
  focusMissing.value = false
  const value = Array.isArray(raw) ? raw[0] : raw
  const id = typeof value === 'string' ? value : ''
  if (!id) return
  const idx = apis.items.findIndex((x) => x.id === id)
  if (idx < 0) {
    focusMissing.value = true
    return
  }
  apis.openItem(idx)
  apis.setReqTab(0)
  focusId.value = id
  void nextTick(() => {
    document.getElementById('doc-api-detail')?.scrollIntoView({ block: 'center' })
  })
}

/** 在调试页打开（约定 /api?item={itemId}，接收端由调试页实现） */
function onDebugFocus(): void {
  if (!project.guard('try')) return
  router.push({ path: '/api', query: { item: current.value.id } })
}

// 已在文档页时再次携带 focus 跳转（如全局命令面板）同样定位
watch(
  () => route.query.focus,
  (v) => applyFocus(v),
)

/** 示例元数据（另一智能体正在补充 source/statusCode/capturedAt/isDefault；缺失时回退现有字段） */
type DocExample = ResponseExample & {
  source?: 'real' | 'simulated'
  statusCode?: number
  capturedAt?: string
  isDefault?: boolean
}

/** 已保存的响应示例（文档页与 Markdown 共用同一默认示例规则；无示例不展示演示数据） */
const docExamples = computed<DocExample[]>(() => current.value.examples ?? [])
const activeExampleId = ref('')
const showDemo = ref(false)
watch(
  () => current.value.id ?? apis.current,
  () => {
    activeExampleId.value = ''
    showDemo.value = false
  },
)
const activeExample = computed<DocExample | undefined>(() => {
  const list = docExamples.value
  if (!list.length) return undefined
  if (activeExampleId.value) {
    const hit = list.find((e) => e.id === activeExampleId.value)
    if (hit) return hit
  }
  return pickExample(current.value)
})

/** 返回示例：优先保存示例；无示例时留空，仅在用户主动选择后展示演示数据 */
const sample = computed<unknown>(() => {
  const ex = activeExample.value
  if (ex) return examplePayload(ex)
  if (showDemo.value) return apis.stream ? apis.allEvents() : apis.sample()
  return undefined
})

function toggleDemo(): void {
  showDemo.value = !showDemo.value
}

/** 示例统一标签："示例名 · 状态码 · 来源"；元数据缺失时回退为现有"示例 · 200"形态 */
function exampleLabel(ex: DocExample): string {
  const status = ex.statusCode ?? ex.status
  const parts = [ex.name || '示例', `${status}${ex.statusText ? ' ' + ex.statusText : ''}`]
  if (ex.source === 'simulated') parts.push('模拟生成')
  else if (ex.source === 'real') parts.push('真实捕获')
  return parts.join(' · ')
}

/** 默认示例判定（兼容元数据 isDefault 与集合 defaultExampleId） */
function isDefaultExample(ex: DocExample): boolean {
  return ex.isDefault === true || current.value.defaultExampleId === ex.id
}

/** 默认示例统一标签（Markdown 预览 / 导出说明共用；无示例为空） */
const defaultExampleLabel = computed(() => {
  const ex = pickExample(current.value)
  return ex ? exampleLabel(ex) : ''
})

/** 切换文档接口（原型 data-model="doc"：打开接口并把请求页签复位到 0；手动切换即退出 focus 定位） */
function onDocChange(e: Event): void {
  const sel = e.target as HTMLSelectElement
  focusId.value = ''
  focusMissing.value = false
  apis.openItem(Number(sel.value))
  apis.setReqTab(0)
}

/** 去调试（原型 action "try"：打开接口并跳转调试） */
function onTry(): void {
  if (!project.guard('try')) return
  apis.openItem(apis.current)
  router.push('/api')
}

/** Markdown（原型 action "md"，此处经弹窗展示后复制 / 下载） */
function onMd(): void {
  if (!project.guard('md')) return
  ui.openModal({ title: 'Markdown 源文件', component: MarkdownExport })
}

/** 发布文档（在线模式切到成员站发布面板，本地模式为模拟发布流程预览弹窗） */
function onPublish(): void {
  if (online.value) {
    project.view = 2
    return
  }
  if (!project.guard('publish')) return
  ui.openModal({ title: '发布流程预览（本地模拟）', component: PublishModal })
}

/** 切换页签（在线模式进入发布记录时由成员站面板加载真实数据） */
function onTab(i: number): void {
  project.view = i
}

/** 编辑说明（原型 action "editdoc"） */
function onEditDoc(): void {
  if (!project.guard('editdoc')) return
  ui.openModal({
    title: '编辑接口说明',
    component: DocNoteModal,
    props: { apiIndex: apis.current },
  })
}
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>文档管理</h1>
        <p v-if="online" class="sub measured">
          {{
            platform.currentProject?.displayName || platform.currentProject?.slug || '未选择项目'
          }}
          /
          {{ platform.currentLine?.name || '未选择协作线' }}
          <template v-if="platform.currentLine">
            · 协作线最新 r{{ platform.currentLine.rev }}</template
          >
        </p>
        <p v-else class="sub measured">{{ apis.collection.name }} / 开发者文档 · 本地预览</p>
      </div>
      <div class="row publishingActions">
        <button v-if="session.permitted('md')" class="btn" title="Markdown" @click="onMd">
          <AppIcon name="download" :size="16" />Markdown
        </button>
        <span class="tag">{{
          online
            ? release
              ? '成员站在用 r' + release.rev
              : '成员站尚未核对'
            : project.published
              ? '本地模拟发布 v1.4'
              : '演示版本 v1.3 · 成员站版本未获取'
        }}</span>
        <button
          v-if="session.permitted('publish')"
          class="btn primary"
          :title="online ? '发布文档' : '预览发布流程（本地模拟，不会同步到成员站点）'"
          @click="onPublish"
        >
          <AppIcon name="send" :size="16" />{{ online ? '发布文档' : '预览发布流程' }}
        </button>
      </div>
    </div>

    <div class="tabs">
      <button
        v-for="(n, i) in TABS"
        :key="n"
        :class="{ active: project.view === i }"
        @click="onTab(i)"
      >
        {{ n }}
      </button>
    </div>

    <!-- 发布记录：在线模式展示真实成员站与发布记录；本地模式为模拟记录 -->
    <template v-if="project.view === 2 && online">
      <ReleaseComparison />
      <SitePublishPanel />
    </template>
    <template v-else-if="project.view === 2">
      <p class="sub">本地模拟发布记录（仅保存在本机，不会同步到成员站点）</p>
      <STable :heads="['版本', '发布人', '可见范围', '状态']">
        <tr v-if="project.published">
          <td>v1.4</td>
          <td>林舟</td>
          <td>{{ project.published }}</td>
          <td><span class="badge">当前版本</span></td>
        </tr>
        <tr>
          <td>v1.3</td>
          <td>林舟</td>
          <td>项目成员</td>
          <td>
            <span v-if="project.published" class="tag">历史版本</span>
            <span v-else class="badge">当前版本</span>
          </td>
        </tr>
      </STable>
    </template>

    <template v-else>
      <div class="spread docPicker">
        <strong>本地预览</strong>
        <select
          aria-label="文档接口"
          class="field"
          style="max-width: 300px"
          :value="apis.current"
          @change="onDocChange"
        >
          <option v-for="(a, i) in apis.items" :key="i" :value="i">
            {{ a.name }} · {{ a.m }} {{ a.url }}
          </option>
        </select>
      </div>

      <!-- Markdown 源文件 -->
      <template v-if="project.view === 1">
        <div class="spread">
          <h2>Markdown 源文件</h2>
          <button v-if="session.permitted('try')" class="link" @click="onTry">
            <AppIcon name="play" :size="14" />去调试
          </button>
        </div>
        <p v-if="defaultExampleLabel" class="sub">默认返回示例：{{ defaultExampleLabel }}</p>
        <pre>{{ mdText }}</pre>
      </template>

      <!-- 接口说明 -->
      <template v-else>
        <div v-if="focusMissing" class="notice" role="status">
          未在当前集合中找到调试页指定的接口（可能已被删除或不在本集合）
        </div>
        <div v-if="focused" class="notice" role="status">
          已定位指定接口：<b>{{ current.name }}</b>
          <button type="button" class="link" @click="onDebugFocus">在调试页打开</button>
        </div>
        <div id="doc-api-detail" :class="{ 'doc-focus': focused }">
          <h2>{{ current.name }}</h2>
          <div class="panel docTarget">
            <!-- prettier-ignore -->
            <span class="method" :class="current.m">{{ methodLabel(current.m) }}</span>　<code
              v-html="highlightUrl"
            ></code>
            <button v-if="session.permitted('try')" class="link" @click="onTry">
              <AppIcon name="play" :size="14" />去调试
            </button>
          </div>
        </div>
        <div class="spread">
          <span>{{ desc }}</span>
          <button v-if="session.permitted('editdoc')" class="link" @click="onEditDoc">
            <AppIcon name="pencil" :size="14" />编辑说明
          </button>
        </div>
        <h2>请求参数</h2>
        <STable v-if="params.length" :heads="['名称', '位置', '说明']">
          <tr v-for="(p, i) in params" :key="i">
            <td>{{ p[0] }}</td>
            <td>
              <span class="tag">{{ p[2] }}</span>
            </td>
            <td>{{ p[3] }}</td>
          </tr>
        </STable>
        <p v-else class="sub">无额外参数</p>
        <h2>返回示例</h2>
        <div
          v-if="docExamples.length > 1"
          class="row"
          style="gap: 6px; flex-wrap: wrap; margin-bottom: 6px"
        >
          <button
            v-for="ex in docExamples"
            :key="ex.id"
            type="button"
            class="btn small"
            :class="{ primary: activeExample?.id === ex.id }"
            @click="activeExampleId = ex.id"
          >
            {{ exampleLabel(ex) }}
            <template v-if="isDefaultExample(ex)">（默认）</template>
          </button>
        </div>
        <p v-if="activeExample" class="sub" style="margin-bottom: 6px">
          返回示例：<b>{{ exampleLabel(activeExample) }}</b>
          <template v-if="isDefaultExample(activeExample)"> · 默认示例</template>
        </p>
        <div v-if="activeExample || showDemo" class="panel" style="overflow: auto">
          <p v-if="!activeExample && showDemo" class="sub" style="margin: 0 0 6px">
            演示数据（未保存，仅供参考）
            <button type="button" class="link" @click="toggleDemo">关闭演示数据</button>
          </p>
          <JsonViewer :value="sample" />
        </div>
        <div v-else class="notice">
          该接口暂无保存的响应示例（不会自动带入演示数据）。
          <button type="button" class="link" @click="toggleDemo">插入演示数据预览</button>
        </div>
      </template>
    </template>
  </article>
</template>

<style scoped>
/* 调试页 focus 定位的高亮（同 OnlineEditPanel.focusRow 的 accent-soft 语义） */
.doc-focus {
  background: var(--accent-soft, rgba(37, 99, 235, 0.08));
  border-radius: 8px;
  box-shadow: 0 0 0 4px var(--accent-soft, rgba(37, 99, 235, 0.08));
}
</style>

<style scoped>
.docTarget,
.publishingActions,
.page > .spread {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.page > .spread .publishingActions {
  max-width: 100%;
  flex-wrap: wrap;
}
@media (max-width: 600px) {
  .publishingActions .tag {
    order: -1;
    flex-basis: 100%;
    width: fit-content;
    background: transparent;
    padding: 0;
    justify-content: start;
  }
}
.docTarget code {
  flex: 1;
  overflow-wrap: anywhere;
  min-width: 100px;
}
.docPicker select {
  width: 100%;
  min-width: 0;
}
@media (min-width: 1024px) {
  :global(#side:not(.closed):has(.sideHead) ~ #content .docPicker) {
    display: none;
  }
}
</style>
