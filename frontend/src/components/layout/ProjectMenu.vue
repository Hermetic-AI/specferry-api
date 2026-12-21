<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import type { ProjectView } from '@/api/types'
import router from '@/router'
import { fallbackSlug, nameSlug } from '@/utils/managementSlug'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useActions } from '@/composables/useActions'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { useSession, topSections } from '@/stores/session'
import { useDefinitionDrafts } from '@/stores/definitionDrafts'
import { useOnlineApis } from '@/stores/apis'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { useUi } from '@/stores/ui'

const session = useSession()
const platform = usePlatform()
const ui = useUi()
const route = useRoute()
const { run } = useActions()
const { mode, contextLabel } = useDataSource()
const modeNames = { local: '本地集合', online: '在线项目', workspace: '桌面工作区' }
const label = computed(() => {
  if (mode.value === 'workspace') return contextLabel.value
  if (mode.value === 'local') return '本地集合'
  return platform.currentProject?.displayName || platform.currentProject?.slug || '在线项目'
})

const groups = computed(() => {
  const pages = session.pagesForRole().filter((d) => !topSections.includes(d.key))
  return [
    { name: '工作工具', links: pages.filter((d) => d.group === '协作') },
    { name: '项目管理', links: pages.filter((d) => d.group === '项目管理') },
  ].filter((group) => group.links.length)
})
const current = computed(() =>
  groups.value.flatMap((g) => g.links).find((d) => d.key === route.name),
)

/* ---------------- 面板状态：常用 / 查找 / 新建 ---------------- */
const screen = ref<'home' | 'create'>('home')
const expanded = ref(false)
const query = ref('')
const space = ref('')
const busy = ref(false)

const trigger = ref<HTMLButtonElement>()
const panel = ref<HTMLElement>()
const searchInput = ref<HTMLInputElement>()
const listEl = ref<HTMLElement>()

/** 目录失败时不得误报零项目，先给错误与重试。 */
const directoryError = computed(
  () =>
    mode.value === 'online' &&
    platform.authChecked &&
    platform.sessionState === 'active' &&
    !platform.projects.length &&
    (platform.contextStale || platform.serverStatus === 'down'),
)

const creatable = computed(() => platform.workspaces.filter(w => w.canCreateProject))
const canCreate = computed(() => creatable.value.some(w => !space.value || w.workspaceId === space.value))
const term = computed(() => query.value.trim().toLowerCase())
const searching = computed(() => expanded.value || !!term.value || !!space.value)

const spaceProjects = computed(() =>
  platform.projects.filter((p) => !space.value || p.workspaceId === space.value),
)

/** 搜索排序：完全同名/同标识最前，其次前缀与包含；同档按最近打开顺序。 */
const searchResults = computed<ProjectView[]>(() => {
  const list = spaceProjects.value
  const t = term.value
  if (!t) return list
  const scored = list
    .map((p) => {
      const name = (p.displayName || '').toLowerCase()
      const slug = p.slug.toLowerCase()
      const w = platform.workspaces.find((w) => w.workspaceId === p.workspaceId)
      const ws = [p.workspaceId, w?.displayName, w?.slug].join(' ').toLowerCase()
      let score = -1
      if (name === t || slug === t) score = 0
      else if (name.startsWith(t) || slug.startsWith(t)) score = 1
      else if (name.includes(t) || slug.includes(t) || ws.includes(t)) score = 2
      return { p, score }
    })
    .filter((x) => x.score >= 0)
  const order = new Map(platform.orderedProjects.map((p, i) => [p.projectId, i]))
  scored.sort(
    (a, b) =>
      a.score - b.score || (order.get(a.p.projectId) ?? 0) - (order.get(b.p.projectId) ?? 0),
  )
  return scored.map((x) => x.p)
})

/** 常用视图：当前项目置顶，展示最近打开的项目。 */
const homeRows = computed(() => platform.orderedProjects.slice(0, 6))
const visibleRows = computed(() => (searching.value ? searchResults.value : homeRows.value))
const listCaption = computed(() =>
  searching.value ? `匹配 ${searchResults.value.length} 个项目` : '你最近的项目',
)

function wsLabel(id: string): string {
  const w = platform.workspaces.find((x) => x.workspaceId === id)
  const name = w?.displayName || w?.slug
  if (name) return name === 'default' ? '默认空间' : name
  return '未命名空间'
}

/** 空间筛选项文案：真实名称优先，带默认空间标记与项目数。 */
function spaceOptionLabel(w: {
  workspaceId: string
  slug: string
  displayName: string
  isDefault: boolean
  projectCount: number
}): string {
  const name = wsLabel(w.workspaceId)
  const mark = w.isDefault && name !== '默认空间' ? ' · 默认' : ''
  return `${name}${mark} · ${w.projectCount} 个项目`
}

/* ---------------- 弹层定位与开合 ---------------- */
function position() {
  if (!trigger.value || !panel.value) return
  const rect = trigger.value.getBoundingClientRect()
  panel.value.style.setProperty('--anchor-x', rect.left + 'px')
  panel.value.style.setProperty('--anchor-y', rect.bottom + 7 + 'px')
}

function toggle(event: Event) {
  if ((event as ToggleEvent).newState === 'open') {
    ui.closePop()
    position()
    // 常用视图重置筛选；新建表单保留已填内容（防误触丢失）
    expanded.value = false
    query.value = ''
    space.value = ''
    window.addEventListener('resize', position)
    void nextTick(() => {
      if (mode.value === 'online' && screen.value !== 'create') searchInput.value?.focus()
    })
  } else {
    window.removeEventListener('resize', position)
  }
}
onBeforeUnmount(() => window.removeEventListener('resize', position))
function close() {
  if (panel.value?.matches(':popover-open')) panel.value.hidePopover()
}
watch(
  () => route.name,
  (_, prev) => {
    if (prev) close()
  },
)
watch(
  () => ui.modal,
  (modal) => {
    if (modal) close()
  },
)

/** Esc 在新建页先返回常用，再交还给弹层关闭。 */
function onEsc(event: KeyboardEvent) {
  if (screen.value !== 'create' || submitting.value) return
  event.preventDefault()
  backFromCreate()
}

function manage() {
  close()
  void router.push('/projects')
}

function go(key: string) {
  close()
  run('go:' + key)
}

/* ---------------- 查找与切换 ---------------- */
const drafts = useDefinitionDrafts()
const onlineApis = useOnlineApis()
const { openDetail } = useApiNavigation()
function guardSwitch(proceed: () => void) {
  drafts.guard(drafts.current.map(entry => entry.id), '切换', proceed, id => {
    const index = onlineApis.items.findIndex(item => item.id === id)
    if (index >= 0) openDetail(index, 'edit')
  })
}
function changeLine(event: Event) {
  const el = event.target as HTMLSelectElement
  const next = el.value
  el.value = platform.lineId
  guardSwitch(() => platform.selectLine(next))
}
function openProjectRow(p: ProjectView) {
  if (p.projectId === platform.projectId) return switchProject(p)
  guardSwitch(() => void switchProject(p))
}
async function switchProject(p: ProjectView) {
  if (p.projectId === platform.projectId) {
    close()
    if(session.canOpen('api'))run('go:api')
    return
  }
  busy.value = true
  try {
    await platform.selectProject(p.projectId)
    if (platform.contextStale) ui.toast(platform.lastError?.message || '项目加载失败，请重试')
    if (!platform.contextStale) run(session.canOpen('api') ? 'go:api' : 'go:settings')
    close()
  } finally {
    busy.value = false
  }
}

function openFirst() {
  const first = visibleRows.value[0]
  if (first) void openProjectRow(first)
}

function focusFirstResult() {
  listEl.value?.querySelector<HTMLButtonElement>('button')?.focus()
}

function toggleAll() {
  if (searching.value) {
    expanded.value = false
    query.value = ''
    space.value = ''
  } else {
    expanded.value = true
  }
}

const retrying = ref(false)
async function retryDirectory() {
  retrying.value = true
  try {
    const res = await platform.refreshContext()
    if (!res.ok) ui.toast(res.message)
  } finally {
    retrying.value = false
  }
}

/* ---------------- 新建项目 ---------------- */
const formName = ref('')
const formSlug = ref('')
const slugEdited = ref(false)
const slugOpen = ref(false)
const formSpace = ref('')
const formError = ref('')
const conflict = ref(false)
const submitting = ref(false)
const nameInput = ref<HTMLInputElement>()
const slugInput = ref<HTMLInputElement>()
let generated = ''
const submitted = ref(false)
const createdId = ref('')
const createdRow = computed(() => platform.projects.find(p => p.projectId === createdId.value))
watch(
  () => platform.user?.userId,
  () => {
    screen.value = 'home'
    close()
  },
)

watch(formName, () => {
  if (slugEdited.value) return
  formSlug.value = nameSlug(formName.value, generated)
})

function onSlugToggle(event: Event) {
  slugOpen.value = (event.target as HTMLDetailsElement).open
}

/** 查找即新建：以搜索词预填名称；搜索词为空时从空白开始。 */
const startWithImport=ref(false)
function startCreate(seed = '') {
  startWithImport.value=false
  generated = fallbackSlug('project')
  createdId.value = ''
  submitted.value = false
  screen.value = 'create'
  formName.value = seed.slice(0, 255)
  formSlug.value = nameSlug(formName.value, generated)
  slugEdited.value = false
  slugOpen.value = false
  formError.value = ''
  conflict.value = false
  const available = creatable.value
  formSpace.value = (available.find(w => w.workspaceId === space.value)
    ?? available.find(w => w.workspaceId === platform.currentProject?.workspaceId)
    ?? available[0])?.workspaceId ?? ''
  void nextTick(() => nameInput.value?.focus())
}

function backFromCreate() {
  screen.value = 'home'
  formError.value = ''
  void nextTick(() => {
    if (mode.value === 'online') searchInput.value?.focus()
  })
}

/** 409 冲突时，若可见目录能确认同一项目则提供打开入口。 */
const conflictMatch = computed(() => {
  if (!conflict.value) return null
  const slug = formSlug.value.trim().toLowerCase()
  if (!slug) return null
  return (
    platform.projects.find(
      (p) =>
        p.slug.toLowerCase() === slug && (!formSpace.value || p.workspaceId === formSpace.value),
    ) ?? null
  )
})

async function submitCreate() {
  if (submitting.value || submitted.value || !creatable.value.some(w => w.workspaceId === formSpace.value)) return
  const name = formName.value.trim()
  const slug = formSlug.value.trim()
  formError.value = ''
  conflict.value = false
  if (!name) {
    formError.value = '请输入项目名称'
    nameInput.value?.focus()
    return
  }
  if (!slug) {
    slugOpen.value = true
    formError.value = '请填写项目标识'
    void nextTick(() => slugInput.value?.focus())
    return
  }
  submitting.value = true
  try {
    const res = await platform.createProject({
      displayName: name,
      slug,
      workspaceId: formSpace.value || undefined,
    })
    if (res.created && res.opened) {
      close()
      screen.value = 'home'
      ui.toast('已创建在线项目 · ' + name)
      if(startWithImport.value)void router.push('/formats?target=online')
      else run(session.canOpen('api') ? 'go:api' : 'go:settings')
      return
    }
    if (res.created) {
      createdId.value = res.projectId ?? ''
      ui.toast(res.warning || '项目已创建，可在项目菜单中打开')
      submitted.value = true
      // 项目已建成，下一步未完成：只提示，不重复提交建项请求
      formError.value = res.warning || '项目已创建，下一步未完成。可在项目菜单中重试打开'
      return
    }
    const info = res.error
    if (!info) return
    if (info.status === 409) {
      conflict.value = true
      slugOpen.value = true
      formError.value = '这个空间已使用该项目标识，请换一个'
      void nextTick(() => slugInput.value?.focus())
    } else if (info.status === 401) {
      formError.value = '登录状态已失效，请重新登录后再创建'
    } else if (info.status === 403) {
      formError.value = '当前账号没有在该空间创建项目的权限'
    } else if (info.status === 422 && info.errors?.length) {
      formError.value = info.errors.map((e) => e.message || e.code).join('；')
    } else if (info.timeout || info.network) {
      submitted.value = true
      formError.value = '创建结果待确认：请稍后在项目菜单中核对，不要重复提交'
    } else {
      formError.value = `${info.code}：${info.message}`
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <button
    ref="trigger"
    class="projectTrigger"
    popovertarget="project-panel"
    aria-label="当前项目"
    :title="label + ' · 项目工具 · ' + contextLabel"
    :class="{ selected: current }"
  >
    <AppIcon name="boxes" :size="16" />
    <span class="cut">{{ label }}</span>
    <span v-if="current" class="toolsHint">{{ current.name }}</span>
    <AppIcon name="chevron-down" :size="14" />
  </button>
  <nav
    id="project-panel"
    ref="panel"
    popover="auto"
    aria-label="项目菜单"
    @beforetoggle="toggle"
    @keydown.esc="onEsc"
  >
    <div class="context">
      <div class="row">
        <strong class="cut">{{ label }}</strong>
        <span class="grow"></span>
        <span class="sourceBadge">{{ modeNames[mode] }}</span>
      </div>
      <div v-if="mode === 'online' && platform.currentProject" class="curSpace">
        空间 {{ wsLabel(platform.currentProject.workspaceId) }}
      </div>
      <div v-if="mode === 'online' && platform.lines.length > 1" class="selectors">
        <select
          class="field compactField"
          aria-label="切换协作线"
          :value="platform.lineId"
          :disabled="busy"
          @change="changeLine"
        >
          <option v-for="l in platform.lines" :key="l.lineId" :value="l.lineId">
            {{ l.name }}
          </option>
        </select>
      </div>
    </div>

    <!-- 新建在线项目 -->
    <form v-if="screen === 'create'" class="create" @submit.prevent="submitCreate">
      <div class="formBody">
        <label class="formlabel" for="np-name">项目名称</label>
        <input
          id="np-name"
          ref="nameInput"
          v-model="formName"
          type="text"
          maxlength="255"
          autocomplete="off"
          placeholder="例如，订单回放测试"
        />
        <div class="spaceRow">
          <label for="np-space">所属空间</label>
          <select id="np-space" v-model="formSpace" class="field" aria-label="所属空间">
            <option v-if="!formSpace" value="" disabled>暂无可用空间</option>
            <option
              v-for="w in platform.workspaces"
              :key="w.workspaceId"
              :value="w.workspaceId"
              :disabled="!w.canCreateProject"
            >
              {{ spaceOptionLabel(w) }}
            </option>
          </select>
        </div>
        <button v-if="!formSpace" type="button" class="link" @click="manage">前往空间管理，新建或选择空间 →</button>
        <div class="formlabel">创建后，从哪里开始？</div>
        <div class="options">
          <label class="option">
            <input type="radio" name="np-start" v-model="startWithImport" :value="false" />
            <span><b>从空白开始</b><small>创建后进入接口调试台</small></span>
          </label>
          <label class="option">
            <input type="radio" name="np-start" v-model="startWithImport" :value="true" />
            <span><b>从 OpenAPI 开始</b><small>创建后可在「导入与导出」选择文件</small></span>
          </label>
        </div>
        <details class="slugBox" :open="slugOpen" @toggle="onSlugToggle">
          <summary>
            高级设置
          </summary>
          <input
            ref="slugInput"
            v-model="formSlug"
            type="text"
            maxlength="160"
            aria-label="项目标识"
            autocomplete="off"
            @input="slugEdited = true"
          />
        </details>
        <button v-if="submitted && createdRow" type="button" class="link" @click="openProjectRow(createdRow)">
          打开项目 {{ createdRow.displayName || createdRow.slug }}
        </button>
        <p v-if="conflict && conflictMatch" class="conflictRow">
          目录中已有该项目：
          <button type="button" class="link" @click="openProjectRow(conflictMatch)">
            打开 {{ conflictMatch.displayName || conflictMatch.slug }}
          </button>
        </p>
        <p v-if="formError" role="alert" class="formError">{{ formError }}</p>
      </div>
      <div class="createFoot">
        <span class="grow">不会上传当前集合</span>
        <button type="button" :disabled="submitting" @click="backFromCreate">
          {{ submitted ? '返回目录' : '取消' }}
        </button>
        <button v-if="!submitted" type="submit" class="primaryBtn" :disabled="submitting || !formSpace">
          {{ submitting ? '创建中…' : '创建并进入' }}
        </button>
      </div>
    </form>

    <!-- 查找与切换 -->
    <template v-else-if="mode === 'online'">
      <div class="sourceRow manageRow">
        <button class="link" @click="manage">空间与项目管理</button>
        <button v-if="platform.projects.length && canCreate" class="primaryBtn" @click="startCreate()">
          ＋ 新建项目
        </button>
      </div>
      <div class="searchRow">
        <AppIcon name="search" :size="16" />
        <input
          ref="searchInput"
          v-model="query"
          type="search"
          placeholder="搜索项目名、标识或空间"
          aria-label="搜索项目"
          @keydown.enter.prevent="openFirst"
          @keydown.down.prevent="focusFirstResult"
        />
      </div>
      <div class="capRow">
        <span class="grow">{{ listCaption }}</span>
        <select
          v-if="platform.workspaces.length > 1"
          v-model="space"
          class="field"
          aria-label="空间筛选"
        >
          <option value="">所有空间</option>
          <option v-for="w in platform.workspaces" :key="w.workspaceId" :value="w.workspaceId">
            {{ spaceOptionLabel(w) }}
          </option>
        </select>
      </div>
      <div v-if="directoryError" class="emptyState">
        <span>项目目录读取失败：{{ platform.lastError?.message || '请检查网络后重试' }}</span>
        <button class="primaryBtn" :disabled="retrying" @click="retryDirectory">
          {{ retrying ? '重试中…' : '重试' }}
        </button>
      </div>
      <div v-else-if="!platform.projects.length" class="emptyState">
        <span>{{ platform.workspaces[0]?.displayName || "当前空间" }} · 还没有项目</span>
        <button v-if="canCreate" class="primaryBtn" @click="startCreate()">创建第一个项目</button>
      </div>
      <div v-else ref="listEl" class="list">
        <button
          v-for="p in visibleRows"
          :key="p.projectId"
          class="item"
          :aria-current="p.projectId === platform.projectId ? 'true' : undefined"
          :disabled="busy"
          @click="openProjectRow(p)"
        >
          <span class="mark" :style="{ '--h': [224, 164, 268, 26, 192][p.projectId.charCodeAt(0) % 5] }">{{ (p.displayName || p.slug).slice(0, 1).toUpperCase() }}</span>
          <span class="grow" style="min-width: 0">
            <strong class="cut">{{ p.displayName || p.slug }}</strong>
            <small class="cut" :title="p.workspaceId"
              >{{ wsLabel(p.workspaceId) }}</small
            >
          </span>
          <span class="tail">{{ p.projectId === platform.projectId ? '✓ 当前' : '→' }}</span>
        </button>
        <button
          v-if="canCreate && searching && !visibleRows.length && term"
          class="item"
          :disabled="busy"
          @click="startCreate(query.trim())"
        >
          <span class="mark"><AppIcon name="plus" :size="16" /></span>
          <span class="grow">以“{{ query.trim() }}”新建项目</span>
          <span class="tail">→</span>
        </button>
        <p v-else-if="searching && !visibleRows.length" class="mute listMute">
          该空间没有可见项目。
        </p>
      </div>
      <div v-if="platform.projects.length" class="sourceRow">
        <span class="grow">共 {{ platform.workspaces.length }} 个空间 · {{ platform.projects.length }} 个项目</span>
        <button v-if="searching || platform.projects.length > 6" class="link" :disabled="busy" @click="toggleAll">
          {{ searching ? '返回最近' : '查看全部 →' }}
        </button>
      </div>
    </template>

    <div v-else-if="platform.isOnline || platform.loginAvailable" class="sourceRow manageRow">
      <button v-if="platform.isOnline" class="link" @click="manage">空间与项目管理</button>
      <RouterLink v-else class="link" to="/login" @click="close"
        >登录平台，管理空间与项目</RouterLink
      >
    </div>
    <div v-if="groups.length" class="groups">
      <section v-for="group in groups" :key="group.name">
        <h3>{{ group.name }}</h3>
        <button
          v-for="d in group.links"
          :key="d.key"
          :disabled="busy"
          :aria-current="route.name === d.key ? 'page' : undefined"
          @click="go(d.key)"
        >
          <AppIcon :name="d.icon" :size="16" />{{ d.name }}
          <template v-if="route.name === d.key"
            ><span class="grow"></span><AppIcon name="check" :size="14"
          /></template>
        </button>
      </section>
    </div>
    <p v-else class="mute">当前角色可用的页面已显示在主导航中。</p>
  </nav>
</template>

<style scoped>
.toolsHint { font-size:12px; font-weight:500; color:var(--muted); white-space:nowrap; }
@media(max-width:1150px) { .toolsHint span { display:none; } }
@media(max-width:760px) { .toolsHint { font-size:11px; } }
.projectTrigger {
  flex: 0 1 auto;
  min-width: 82px;
  max-width: min(26vw, 300px);
  height: 34px;
  padding: 0 9px;
  font-weight: 600;
  font-size: 14px;
  border-radius: 7px;
  color: var(--ink);
}
.projectTrigger:hover,
.projectTrigger.selected,
.projectTrigger:has(+ :popover-open) {
  color: var(--accent);
  background: var(--light);
}
#project-panel {
  position: fixed;
  inset: var(--anchor-y) auto auto clamp(8px, var(--anchor-x), calc(100vw - 408px));
  width: min(400px, calc(100vw - 16px));
  max-height: calc(100dvh - var(--anchor-y) - 8px);
  margin: 0;
  padding: 0;
  overflow: auto;
  color: var(--text);
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 13px;
  box-shadow:
    0 18px 65px #16224b24,
    0 4px 12px #16224b09;
  font-size: 14px;
}
.context {
  padding: 14px 18px;
  border-bottom: 1px solid var(--line);
}
.context strong {
  color: var(--ink);
  font-size: 15px;
}
.context .sourceBadge {
  font-size: 12px;
  color: var(--muted);
  padding: 2px 7px;
  background: var(--soft);
}
.curSpace {
  margin-top: 4px;
  font-size: 12px;
  color: var(--muted);
}
.selectors {
  display: flex;
  gap: 6px;
  margin-top: 10px;
  font-size: 13px;
}
.selectors select {
  flex: 1;
}
.searchRow {
  position: relative;
  margin: 12px 18px 0;
  color: var(--muted);
}
.searchRow .ic {
  position: absolute;
  top: 10px;
  left: 10px;
  pointer-events: none;
}
.searchRow input {
  width: 100%;
  padding: 9px 11px 9px 34px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--bg);
  color: var(--text);
}
.capRow {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 12px 18px 4px;
  font-size: 12px;
  color: var(--muted);
}
.capRow .grow { white-space: nowrap; }
.capRow select {
  width: auto;
  min-width: 0;
  max-width: 58%;
  font-size: 12px;
  padding: 4px 6px;
}
.list {
  padding: 0 10px 8px;
  max-height: 300px;
  overflow: auto;
}
.item {
  width: 100%;
  display: flex;
  text-align: left;
  align-items: center;
  gap: 12px;
  padding: 9px 10px;
  border-radius: 7px;
  justify-content: flex-start;
}
.item .mark {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: var(--soft);
  color: var(--accent);
  flex: none;
}
.item strong {
  display: block;
  color: var(--ink);
}
.item small {
  display: block;
  color: var(--muted);
  font-size: 12px;
}
.item .tail {
  flex: none;
  font-size: 12px;
  font-weight: 600;
  color: var(--accent);
}
.item[aria-current='true'] {
  background: var(--light);
}
.listMute {
  margin: 6px 10px;
  font-size: 13px;
}
.sourceRow {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 18px;
  border-top: 1px solid var(--line);
  font-size: 12px;
  color: var(--muted);
}
.manageRow {
  justify-content: space-between;
  font-size: 13px;
  border-top: 0;
}
.emptyState {
  margin: 10px 18px;
  padding: 14px;
  background: var(--soft);
  border-radius: 10px;
  font-size: 13px;
  color: var(--muted);
  display: grid;
  gap: 10px;
  justify-items: start;
}
.create .formBody {
  padding: 14px 18px;
  display: grid;
  gap: 10px;
}
.formlabel {
  font-weight: 600;
  font-size: 13px;
  color: var(--ink);
}
.create input[type='text'] {
  width: 100%;
  padding: 9px 11px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--bg);
  color: var(--text);
}
.spaceRow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 13px;
  margin: 2px 0 6px;
}
.spaceRow select {
  max-width: 60%;
  font-size: 12px;
}
.options {
  display: grid;
  gap: 6px;
}
.option {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 9px 12px;
  display: flex;
  align-items: center;
  gap: 12px;
  cursor: pointer;
}
.option:has(input:checked) {
  background: var(--light);
  border-color: var(--accent);
}
.option:has(input:disabled) {
  opacity: 0.5;
  cursor: default;
}
.option input {
  accent-color: var(--accent);
  margin: 0;
}
.option b {
  font-size: 13px;
  color: var(--ink);
}
.option small {
  display: block;
  color: var(--muted);
}
.slugBox {
  color: var(--muted);
  font-size: 13px;
}
.slugBox summary {
  cursor: pointer;
}
.slugBox code {
  color: var(--accent);
  font-size: 12px;
  overflow-wrap: anywhere;
}
.slugBox input {
  margin-top: 8px;
}
.conflictRow {
  margin: 0;
  font-size: 13px;
  color: var(--muted);
}
.formError {
  margin: 0;
  font-size: 13px;
  color: #b43434;
}
.createFoot {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 18px;
  border-top: 1px solid var(--line);
  font-size: 12px;
  color: var(--muted);
}
.primaryBtn {
  background: var(--accent);
  color: #fff;
  font-weight: 600;
  padding: 8px 14px;
  border-radius: 8px;
}
.primaryBtn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.groups {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(155px, 100%), 1fr));
  padding: 10px;
}
section {
  padding: 0 3px;
}
section + section {
  border-left: 1px solid var(--line);
  padding-left: 10px;
}
h3,
p {
  font-size: 12px;
  color: var(--muted);
  margin: 5px 10px 7px;
}
p {
  padding: 8px;
}
section button {
  width: 100%;
  height: 39px;
  padding-inline: 10px;
  gap: 10px;
  justify-content: flex-start;
  border-radius: 6px;
}
button:hover {
  background: var(--soft);
}
button[aria-current] {
  background: var(--light);
  color: var(--accent);
  font-weight: 600;
}
@media (max-width: 760px) {
  .projectTrigger {
    max-width: min(54vw, 230px);
    padding-inline: 4px;
    gap: 4px;
  }
}
@media (max-width: 360px) {
  section + section {
    border-left: 0;
    padding-left: 3px;
  }
}

#project-panel .list { display: grid; gap: 4px; padding: 4px 12px 10px; max-height: min(330px, 38dvh); }
#project-panel .item { background: transparent; border: 1px solid transparent; border-radius: 10px; padding: 10px; }
#project-panel .item:hover { background: var(--soft); }
#project-panel .item[aria-current] { background: var(--light); border-color: color-mix(in srgb,var(--accent) 24%,transparent); }
#project-panel .item .mark { background: hsl(var(--h,224) 85% 94%); color: hsl(var(--h,224) 62% 37%); font-weight: 700; width: 36px; height: 36px; }
.item small { margin-top: 3px; }
.item:not([aria-current]):not(:hover):not(:focus-visible) .tail { visibility: hidden; }
.item[aria-current] .tail { background: var(--bg); padding: 4px 8px; border-radius: 12px; }
.context { background: linear-gradient(110deg,var(--light),var(--bg)); }
.sourceBadge { border-radius: 6px; }
.projectTrigger { border: 1px solid var(--line); gap: 7px; }
</style>
