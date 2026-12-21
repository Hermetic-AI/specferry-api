<script setup lang="ts">
/**
 * 接口目录树（Bruno 式分组 + 多级文件夹）——接口文档 / 文档管理两区共用。
 * 功能：分组折叠 / 多级子文件夹（新建/重命名/删除）/ 拖拽移动接口到分组或文件夹 /
 *      搜索过滤 / 协议筛选 / 仅收藏 / 数量徽标 / 收藏星标 / 当前项高亮 / 集合设置入口。
 */
import { computed, nextTick, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import DropdownMenu from '@/components/domain/DropdownMenu.vue'
import BranchManagerModal from '@/components/domain/BranchManagerModal.vue'
import { onlineActions } from '@/composables/onlineActions'
import { openNewMenu } from '@/composables/useNewMenu'
import type { DocFormat } from '@/utils/docBundle'
import { exportDocuments } from '@/views/docs/exportDocuments'
import { projectRequests } from '@/composables/useOnlineWorkbench'
import { makeDocumentation } from '@/utils/apiDocumentation'
import { useEndpointActions } from '@/composables/useEndpointActions'
import { useApiNavigation } from '@/composables/useApiNavigation'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import { usePlatform } from '@/stores/platform'
import { useDataSource } from '@/stores/dataSource'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { displayName, groups, protocolName, protoOf, type ApiItem, type ProtoKind } from '@/mocks/apis'

const props = defineProps<{ onlineGroups?: string[] }>()
const online = props.onlineGroups !== undefined
const apis = online ? useOnlineApis() : useApis()
const platform = usePlatform()
const source = useDataSource()
const groupNames = computed(() => props.onlineGroups ?? groups)
function toggleAll() {
  if (!online) return apis.toggleAllFold()
  apis.closed = allCollapsed.value ? new Set() : new Set(groupNames.value.map((_,i) => i))
}
const session = useSession()
const { hasEndpointActions, openEndpointMenu, canExportMarkdown } = useEndpointActions()
const ui = useUi()
const route = useRoute()
const router = useRouter()
const { mode, scope, selectFolder } = useApiNavigation()

const emit = defineEmits<{
  'toggle-side': []
  open: [i: number]
  browse: []
}>()

const canEditTeam=computed(()=>online && platform.can('contract.write'))
function exportMenu(anchor: Element, group?: number, folder = '') {
  const title = group === undefined ? '全部接口' : folder.split('/').pop() || groupNames.value[group] || '接口文档'
  const targets = apis.items.filter(item => !item.scratch && (group === undefined || (item.g === group &&
    (!folder || item.folder === folder || item.folder?.startsWith(folder + '/')))))
  if (!targets.length) return ui.toast('当前目录没有接口')
  ui.openPop([
    { action: 'md', label: 'Markdown', heading: title + ' · ' + targets.length + ' 个接口', icon:'download' },
    { action: 'html', label: 'HTML 网页', icon:'globe' },
    { action: 'json', label: 'OpenAPI JSON', icon:'braces' },
    { action: 'yaml', label: 'OpenAPI YAML', icon:'braces' },
  ], anchor, { onAction(format) {
    const activeItems = new Set(apis.items)
    if (!canExportMarkdown.value || !targets.every(item => activeItems.has(item))) return ui.toast('项目已更新，请重新选择')
    const snapshot = source.onlineSnapshot.value
    const saved = online ? projectRequests(source.onlineObjects.value) : null
    const byId = new Map(saved?.items.map(item => [item.id, item]))
    const items = saved ? targets.flatMap(item => byId.get(item.id) ?? []) : targets
    if (items.length !== targets.length) return ui.toast('请先保存定义并刷新当前项目')
    const names = saved?.groups ?? groupNames.value
    const entries = items.map(item => ({
      id: item.id, operationId: item.operationId, doc: makeDocumentation(item),
      directory: [names[item.g], item.folder].filter(Boolean).join(' / '),
    }))
    exportDocuments(title, entries, format as DocFormat, () => canExportMarkdown.value &&
      (online ? !!snapshot && source.onlineSnapshot.value === snapshot && platform.projectId === snapshot.projectId &&
        platform.lineId === snapshot.lineId && platform.can('contract.read') : targets.every(item => apis.items.includes(item))))
  }})
}
function folderMenu(event:MouseEvent,path:string, group:number, folder=''){
 const anchor = event.currentTarget as Element
 const actions=onlineActions()
 ui.openPop([
  {action:'api',label:'新建接口',icon:'globe'},
  {action:'folder',label:'新建子目录',icon:'folder'},
  {action:'rename',label:'重命名',icon:'pencil'},
  ...(canExportMarkdown.value ? [{action:'download-doc',label:'导出文档',icon:'download',sub:'Markdown / HTML / OpenAPI'}] : []),
  {action:'delete',label:'删除目录',icon:'trash-2'},
 ],event.currentTarget as Element,{onAction:k=>{
   if(k==='download-doc')return exportMenu(anchor,group,folder)
   if(k==='api')actions.createIn(path)
   if(k==='folder')actions.folder(path)
   if(k==='rename')actions.folder(path,true)
   if(k==='delete')actions.removeFolder(path)
 }})
}
const designer = computed(() => !online && session.can('design'))

/** 筛选按钮文案（原型 stat） */
const stat = computed(() => (apis.filterBy === 'all' ? '全部协议' : protocolName(apis.filterBy)))

/** 全部折叠态（决定 collapse 图标） */
const allCollapsed = computed(() => groupNames.value.length > 0 && groupNames.value.every((_,i) => apis.closed.has(i)))

/** 是否存在过滤条件（过滤时不展示空文件夹） */
const hasFilter = computed(
  () => !!apis.treeFilter.trim() || apis.filterBy !== 'all' || apis.fav,
)

/** 协议筛选菜单（原型 filterMenu pop） */
const scopeItems = computed(() =>
  (['all', 'MCP', 'A2A', 'SSE', 'WS', 'HTTP'] as (ProtoKind | 'all')[]).map((k) => ({
    key: k,
    label:
      (k === 'all' ? '全部协议' : protocolName(k)) +
      '　' +
      apis.items.filter((x) => k === 'all' || protoOf(x.m) === k).length,
    checked: apis.filterBy === k,
  })),
)

/** 当前是否在接口调试页（决定 node 高亮，原型 current === i && page === 'api'） */
const onApiPage = computed(() => route.name === 'api')

const listing = computed(() => onApiPage.value && mode.value === 'list')
const visibleCount = computed(() => apis.items.filter((_, i) => apis.available(i)).length)

function browse(group?: number, path = '') {
  if (group !== undefined) {
    apis.closed.delete(group)
    if (path) closedFolders.value.delete(group + '/' + path)
  }
  selectFolder(group === undefined ? undefined : groupNames.value[group], path)
  emit('browse')
}

/** 子文件夹折叠状态（组内路径 key：`${g}/${path}`） */
const closedFolders = ref<Set<string>>(new Set())
function toggleFolder(key: string): void {
  const next = new Set(closedFolders.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  closedFolders.value = next
}

type TreeRow =
  | {
      kind: 'group'
      key: string
      g: number
      name: string
      open: boolean
      count: number
      depth: 0
      dropFolder: string
    }
  | {
      kind: 'folder'
      key: string
      g: number
      path: string
      fullPath: string
      name: string
      open: boolean
      count: number
      depth: number
      dropFolder: string
    }
  | { kind: 'node'; key: string; idx: number; depth: number }

/** 展平后的树行：分组 → 文件夹（递归）→ 接口 */
const rows = computed<TreeRow[]>(() => {
  const out: TreeRow[] = []
  groupNames.value.forEach((gName, g) => {
    const visible = apis.items
      .map((_, i) => i)
      .filter((i) => apis.items[i]!.g === g && apis.available(i))
    const folderSet = new Set<string>()
    if (!hasFilter.value) {
      for (const full of apis.folderPaths) {
        if (full.startsWith(g + '/')) folderSet.add(full.slice(String(g).length + 1))
      }
    }
    for (const i of visible) {
      const f = apis.items[i]!.folder ?? ''
      if (!f) continue
      const segs = f.split('/').filter(Boolean)
      for (let k = 1; k <= segs.length; k++) folderSet.add(segs.slice(0, k).join('/'))
    }
    if (!visible.length && !folderSet.size && (!online || hasFilter.value)) return
    const groupOpen = !apis.closed.has(g)
    out.push({
      kind: 'group',
      key: 'g:' + g,
      g,
      name: gName,
      open: groupOpen,
      count: visible.length,
      depth: 0,
      dropFolder: '',
    })
    if (!groupOpen) return

    const countOf = (path: string): number =>
      visible.filter((i) => {
        const f = apis.items[i]!.folder ?? ''
        return f === path || f.startsWith(path + '/')
      }).length

    const walk = (parent: string, depth: number): void => {
      const prefix = parent ? parent + '/' : ''
      const names = [...new Set(
        [...folderSet]
          .filter((p) => p.startsWith(prefix) && !p.slice(prefix.length).includes('/'))
          .map((p) => p.slice(prefix.length)),
      )].sort((a, b) => a.localeCompare(b, 'zh-Hans-CN'))
      for (const name of names) {
        const path = prefix + name
        const fullPath = g + '/' + path
        const count = countOf(path)
        if (hasFilter.value && !count) continue
        const open = !closedFolders.value.has(fullPath)
        out.push({
          kind: 'folder',
          key: 'f:' + fullPath,
          g,
          path,
          fullPath,
          name,
          open,
          count,
          depth,
          dropFolder: path,
        })
        if (open) {
          walk(path, depth + 1)
          for (const i of visible) {
            if ((apis.items[i]!.folder ?? '') === path)
              out.push({ kind: 'node', key: 'n:' + i, idx: i, depth: depth + 1 })
          }
        }
      }
    }
    walk('', 1)
    for (const i of visible) {
      if (!apis.items[i]!.folder)
        out.push({ kind: 'node', key: 'n:' + i, idx: i, depth: 1 })
    }
  })
  if (online) apis.items.forEach((x,idx) => {
    if (x.g === -1 && apis.available(idx)) out.push({kind:'node',key:'n:'+idx,idx,depth:0})
  })
  return out
})

/* ---------------- 拖拽移动（接口 → 分组/文件夹） ---------------- */
const dragIdx = ref<number | null>(null)
const dragOverKey = ref<string | null>(null)

function onDragStart(i: number, e: DragEvent): void {
  if (!designer.value) return
  dragIdx.value = i
  e.dataTransfer?.setData('text/plain', String(i))
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move'
}

function onDragOver(key: string, e: DragEvent): void {
  if (dragIdx.value === null) return
  e.preventDefault()
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  dragOverKey.value = key
}

function onDragLeave(key: string): void {
  if (dragOverKey.value === key) dragOverKey.value = null
}

function onDrop(g: number, folder: string, e: DragEvent): void {
  if (!designer.value) return
  e.preventDefault()
  e.stopPropagation()
  const raw = e.dataTransfer?.getData('text/plain')
  const idx = dragIdx.value ?? (raw ? Number(raw) : null)
  dragIdx.value = null
  dragOverKey.value = null
  if (idx === null || Number.isNaN(idx)) return
  const item = apis.items[idx]
  if (!item) return
  if (item.g === g && (item.folder ?? '') === folder) return
  const before = effectiveSummaryIn(item, item.g, item.folder ?? '')
  const after = effectiveSummaryIn(item, g, folder)
  const changes: string[] = []
  if (before.auth !== after.auth)
    changes.push(`认证：${before.auth} → ${after.auth}`)
  const headerDiff = describeMapDiff('公共请求头', before.headers, after.headers)
  if (headerDiff) changes.push(headerDiff)
  const queryDiff = describeMapDiff('公共 Query', before.query, after.query)
  if (queryDiff) changes.push(queryDiff)
  const varDiff = describeMapDiff('目录 / 集合变量', before.variables, after.variables)
  if (varDiff) changes.push(varDiff)
  if (before.defaults !== after.defaults) changes.push('请求默认值（超时 / 重定向）发生变化')
  if (changes.length) {
    ui.openModal({
      title: '移动后继承配置变化',
      component: ConfirmDialog,
      props: {
        message: `「${item.name}」移动到新位置后，生效的公共配置将发生变化，是否继续？`,
        details: [
          ...changes,
          '继承顺序：集合 → 目录（远→近）→ 本接口；显式配置优先',
          '如需固定配置，可在接口或新目录的目录设置中显式覆盖',
        ],
        confirmText: '继续移动',
        onConfirm: () => apis.moveItem(idx, g, folder),
      },
    })
    return
  }
  apis.moveItem(idx, g, folder)
}

/** 目录视角生效配置摘要（用于移动前后的继承差异提示） */
function effectiveSummaryIn(
  item: ApiItem,
  g: number,
  folder: string,
): {
  auth: string
  headers: Record<string, string>
  query: Record<string, string>
  variables: Record<string, string>
  defaults: string
} {
  const eff = apis.effectiveFolderConfigAt(folder ? `${g}/${folder}` : String(g))
  const headers: Record<string, string> = {}
  for (const h of eff.headers) headers[h.name.toLowerCase()] = `${h.name}: ${h.value}`
  for (const r of item.headers ?? [])
    if (!r[4] && r[0]) headers[r[0].toLowerCase()] = `${r[0]}: ${r[1]}`
  const query: Record<string, string> = {}
  for (const q of eff.query) query[q.name] = `${q.name}=${q.value}`
  for (const r of item.params ?? []) {
    if (!r[4] && r[0] && (r[2] === 'Query' || !r[2])) query[r[0]] = `${r[0]}=${r[1]}`
  }
  const variables: Record<string, string> = {}
  for (const v of eff.variables) variables[v.key] = v.secret ? '••••••' : v.value
  const rawAuth = (item.auth || '').trim()
  const auth =
    rawAuth && rawAuth !== '继承集合' ? rawAuth : eff.auth.type === '继承集合' ? '无需认证' : eff.auth.type
  const defaults = `${eff.defaults.timeoutMs}|${eff.defaults.followRedirects}|${eff.defaults.defaultContentType ?? ''}`
  return { auth, headers, query, variables, defaults }
}

function describeMapDiff(
  label: string,
  before: Record<string, string>,
  after: Record<string, string>,
): string {
  const keys = new Set([...Object.keys(before), ...Object.keys(after)])
  const parts: string[] = []
  for (const k of keys) {
    const b = before[k]
    const a = after[k]
    if (b === a) continue
    if (!b && a) parts.push(`+ ${a}`)
    else if (b && !a) parts.push(`- ${b}`)
    else parts.push(`${b} → ${a}`)
  }
  if (!parts.length) return ''
  const preview = parts.slice(0, 3).join('；')
  return `${label}：${preview}${parts.length > 3 ? ` 等 ${parts.length} 项` : ''}`
}

/* ---------------- 新建 / 重命名文件夹 ---------------- */
const adding = ref<{ g: number; parent: string; name: string } | null>(null)
const addInput = ref<HTMLInputElement | null>(null)

function startAddFolder(g: number, parent = ''): void {
  if (!designer.value) return
  adding.value = { g, parent, name: '' }
  void nextTick(() => addInput.value?.focus())
}

function cancelAddFolder(): void {
  adding.value = null
}

function commitAddFolder(): void {
  const a = adding.value
  if (!a) return
  const name = a.name.trim()
  adding.value = null
  if (!name) return
  const path = a.parent ? a.parent + '/' + name : name
  apis.addFolder(a.g, path)
}

const editingFolder = ref<string | null>(null)
const renameDraft = ref('')
const renameInput = ref<HTMLInputElement | null>(null)

function startRenameFolder(path: string, fullPath: string): void {
  if (!designer.value) return
  editingFolder.value = fullPath
  renameDraft.value = path.split('/').pop() ?? path
  void nextTick(() => renameInput.value?.focus())
}

function commitRenameFolder(fullPath: string): void {
  if (editingFolder.value !== fullPath) return
  const value = renameDraft.value
  editingFolder.value = null
  const clean = value.trim()
  if (!clean) return
  if (fullPath.split('/').pop() === clean) return
  apis.renameFolder(fullPath, clean)
}

function cancelRenameFolder(): void {
  editingFolder.value = null
}

function onDeleteFolder(fullPath: string): void {
  if (!designer.value) return
  apis.deleteFolder(fullPath)
}

/** 新建文件夹输入的显示上下文标签 */
const addLabel = computed(() => {
  const a = adding.value
  if (!a) return ''
  return `${groups[a.g] ?? ''}${a.parent ? ' / ' + a.parent : ''}`
})

/** 集合 / 目录设置：独立页面（/collection?folder=<g/path>） */
function openCollectionSettings(folderKey?: string): void {
  void router.push({ path: '/collection', query: folderKey ? { folder: folderKey } : undefined })
}

/** 迭代分支管理（Apifox「迭代分支管理」本地版） */
function openBranches(): void {
  ui.openModal({ title: '迭代分支', component: BranchManagerModal })
}
</script>

<template>
  <div class="spread sideHead">
    <h2>接口集合</h2>
    <div class="row">
      <template v-if="online">
        <button class="icon" title="刷新接口" aria-label="刷新接口" @click="source.refreshOnline()"><AppIcon name="refresh-cw" :size="15" /></button>
        <template v-if="platform.can('contract.write') && platform.lineId">
          <button class="icon" title="导入接口" aria-label="导入接口" @click="router.push('/formats?target=online')"><AppIcon name="upload" :size="15" /></button>
          <button class="newEntry" @click="openNewMenu($event.currentTarget)"><AppIcon name="plus" :size="15" />新建</button>
        </template>
      </template>
      <template v-else>
      <button
        v-if="designer"
        type="button"
        class="icon"
        title="迭代分支（保存 / 切换 / 对比）"
        aria-label="迭代分支"
        @click="openBranches"
      >
        <AppIcon name="git-branch" :size="15" />
      </button>
      <button
        type="button"
        class="icon"
        title="集合设置（公共请求头 / Query / 变量 / 认证 / 前后置操作）"
        aria-label="集合设置"
        @click="openCollectionSettings()"
      >
        <AppIcon name="settings" :size="15" />
      </button>
      <button
        v-if="apis.canAct('add')"
        type="button"
        class="newEntry"
        title="新建（HTTP / 快捷请求 / WebSocket / MCP / 文档 / 目录 / 导入…）"
        @click="openNewMenu($event.currentTarget)"
      >
        <AppIcon name="plus" :size="15" />新建
      </button>
      </template>
      <button
        type="button"
        class="icon onlySmall"
        title="关闭目录"
        aria-label="关闭目录"
        @click="emit('toggle-side')"
      >
        <AppIcon name="x" :size="16" />
      </button>
    </div>
  </div>

  <label class="row search">
    <AppIcon name="search" :size="15" />
    <input
      id="filter"
      aria-label="搜索接口或协议"
      :value="apis.treeFilter"
      autocomplete="off"
      placeholder="定位目录、接口或协议"
      @input="apis.setFilter(($event.target as HTMLInputElement).value)"
    />
    <kbd>/</kbd>
  </label>

  <div class="spread treeFilters">
    <DropdownMenu :items="scopeItems" @select="(k) => apis.setScope(k as ProtoKind | 'all')">
      <button
        type="button"
        class="icon scopeBtn"
        :class="{ accent: apis.filterBy !== 'all' }"
        title="按协议筛选"
      >
        <AppIcon name="list-filter" :size="15" />{{ stat
        }}<AppIcon name="chevron-down" :size="13" />
      </button>
    </DropdownMenu>
    <span class="grow"></span>
    <button
      type="button"
      class="icon"
      :class="{ orange: apis.fav }"
      :title="apis.fav ? '显示全部' : '仅收藏'"
      :aria-label="apis.fav ? '显示全部' : '仅收藏'"
      @click="apis.toggleFav()"
    >
      <AppIcon name="star" :size="15" />
    </button>
    <button
      type="button"
      class="icon"
      :title="allCollapsed ? '展开全部' : '折叠全部'"
      aria-label="展开或折叠全部"
      @click="toggleAll"
    >
      <AppIcon :name="allCollapsed ? 'unfold-vertical' : 'fold-vertical'" :size="15" />
    </button>
  </div>

  <!-- 新建文件夹内联输入 -->
  <div v-if="adding" class="folderAddBar">
    <div class="mute">在「{{ addLabel }}」下新建文件夹</div>
    <div class="row">
      <input
        ref="addInput"
        v-model="adding.name"
        class="field"
        placeholder="文件夹名称（支持 a/b 多级）"
        @keydown.enter.prevent="commitAddFolder"
        @keydown.esc.prevent="cancelAddFolder"
      />
      <button type="button" class="btn small" @click="commitAddFolder">确定</button>
      <button type="button" class="btn small" @click="cancelAddFolder">取消</button>
    </div>
  </div>

  <div v-if="apis.lastDeleted" class="folderAddBar" style="display: flex; align-items: center; gap: 8px">
    <span class="cut" style="flex: 1">已删除接口「{{ apis.lastDeleted.name }}」</span>
    <button type="button" class="btn small" @click="apis.undoDelete()">撤销删除</button>
  </div>

  <div id="tree">
    <div v-if="onApiPage" class="treeRow allActions">
    <button class="leaf allApis" type="button"
      :class="{ active: listing && !scope }" @click="browse()">
      <AppIcon name="list" :size="16" />全部接口
      <span>{{ visibleCount }}</span>
    </button>
    <button v-if="canExportMarkdown" class="icon" title="导出全部接口" aria-label="导出全部接口" @click.stop="exportMenu($event.currentTarget as Element)"><AppIcon name="download" :size="15"/></button>
    </div>
    <template v-for="r in rows" :key="r.key">
      <!-- 一级分组 -->
      <div
        v-if="r.kind === 'group'"
        class="treeRow groupRow"
        :class="{ dropOver: dragOverKey === r.key, selected: listing && scope?.group === r.name && !scope.folder }"
        @dragover="onDragOver(r.key, $event)"
        @dragleave="onDragLeave(r.key)"
        @drop="onDrop(r.g, '', $event)"
      >
        <button type="button" class="icon folderToggle" :aria-label="(r.open ? '折叠' : '展开') + r.name"
          :aria-expanded="r.open" @click="apis.toggleFold(r.g)">
          <AppIcon :name="r.open ? 'chevron-down' : 'chevron-right'" :size="13" />
        </button>
        <button type="button" class="folder" :title="r.name" @click="onApiPage ? browse(r.g) : apis.toggleFold(r.g)">
          <AppIcon :name="r.open ? 'folder-open' : 'folder'" :size="17" />
          <span class="cut">{{ r.name }}</span><em>{{ r.count }}</em>
        </button>
        <button v-if="canEditTeam" type="button" class="icon" aria-label="目录操作" title="目录操作" @click.stop="folderMenu($event, r.name, r.g)"><AppIcon name="ellipsis" :size="16" /></button>
        <button v-else-if="canExportMarkdown" class="icon" :aria-label="'导出目录 · ' + r.name" title="导出目录" @click.stop="exportMenu($event.currentTarget as Element, r.g)"><AppIcon name="download" :size="15"/></button>
          <span class="rowActs">
          <button
            v-if="designer"
            type="button"
            class="icon"
            title="新建文件夹"
            @click.stop="startAddFolder(r.g)"
          >
            <AppIcon name="plus" :size="13" />
          </button>
        </span>
      </div>

      <!-- 子文件夹 -->
      <div
        v-else-if="r.kind === 'folder'"
        class="treeRow subFolderRow"
        :class="{ dropOver: dragOverKey === r.key, selected: listing && scope?.group === groupNames[r.g] && scope?.folder === r.path }"
        :style="{ paddingLeft: 10 + r.depth * 12 + 'px' }"
        @dragover="onDragOver(r.key, $event)"
        @dragleave="onDragLeave(r.key)"
        @drop="onDrop(r.g, r.path, $event)"
      >
        <input
          v-if="editingFolder === r.fullPath"
          v-model="renameDraft"
          class="renameBox"
          @keydown.enter.prevent="commitRenameFolder(r.fullPath)"
          @keydown.esc.prevent="cancelRenameFolder"
          @blur="commitRenameFolder(r.fullPath)"
        />
        <template v-else>
          <button type="button" class="icon folderToggle" :aria-label="(r.open ? '折叠' : '展开') + r.name"
            :aria-expanded="r.open" @click="toggleFolder(r.fullPath)">
            <AppIcon :name="r.open ? 'chevron-down' : 'chevron-right'" :size="12" />
          </button>
          <button type="button" class="folder sub" :title="r.name" @click="onApiPage ? browse(r.g, r.path) : toggleFolder(r.fullPath)">
            <AppIcon :name="r.open ? 'folder-open' : 'folder'" :size="15" />
            <span class="cut">{{ r.name }}</span><em>{{ r.count }}</em>
          </button>
          <button v-if="canEditTeam" type="button" class="icon" aria-label="目录操作" title="目录操作" @click.stop="folderMenu($event, groupNames[r.g]+'/'+r.path,r.g,r.path)"><AppIcon name="ellipsis" :size="16" /></button>
        <button v-else-if="canExportMarkdown" class="icon" :aria-label="'导出目录 · ' + r.name" title="导出目录" @click.stop="exportMenu($event.currentTarget as Element, r.g, r.path)"><AppIcon name="download" :size="15"/></button>
          <span v-if="designer" class="rowActs">
            <button
              type="button"
              class="icon"
              title="目录设置"
              aria-label="目录设置"
              @click.stop="openCollectionSettings(r.fullPath)"
            >
              <AppIcon name="sliders-horizontal" :size="12" />
            </button>
            <button
              type="button"
              class="icon"
              title="新建子文件夹"
              @click.stop="startAddFolder(r.g, r.path)"
            >
              <AppIcon name="plus" :size="12" />
            </button>
            <button
              type="button"
              class="icon"
              title="重命名文件夹"
              @click.stop="startRenameFolder(r.path, r.fullPath)"
            >
              <AppIcon name="pencil" :size="12" />
            </button>
            <button
              type="button"
              class="icon"
              title="删除文件夹（接口移至上一级）"
              @click.stop="onDeleteFolder(r.fullPath)"
            >
              <AppIcon name="trash-2" :size="12" />
            </button>
          </span>
        </template>
      </div>

      <!-- 接口节点 -->
      <div v-else class="nodeRow" :style="{ paddingLeft: 10 + r.depth * 12 + 'px' }">
        <button
          type="button"
          class="node"
          :class="{ active: onApiPage && !listing && apis.current === r.idx, dragging: dragIdx === r.idx }"
          :title="apis.items[r.idx]!.name"
          :draggable="designer"
          @dragstart="onDragStart(r.idx, $event)"
          @dragend="dragIdx = null"
          @click="emit('open', r.idx)"
        >
          <MethodBadge :m="apis.items[r.idx]!.docEndpoint?.method ?? apis.items[r.idx]!.m" /><span class="cut">{{
            displayName(apis.items[r.idx]!.m, apis.items[r.idx]!.name)
          }}</span>
          <AppIcon v-if="apis.stars.has(r.idx)" name="star" :size="12" />
        </button>
        <button
          v-if="hasEndpointActions"
          type="button"
          class="icon nodeMore"
          title="更多操作"
          :aria-label="'更多操作 · ' + apis.items[r.idx]!.name"
          @click.stop="openEndpointMenu($event, r.idx)"
        >
          <AppIcon name="ellipsis" :size="16" />
        </button>
      </div>
    </template>

    <div v-if="online && !apis.items.length && !hasFilter" class="empty">
      {{ source.onlineLoading.value ? '正在加载…' : source.onlineError.value ? '暂时无法读取接口' : '暂无接口' }}
    </div>
    <div v-else-if="!rows.length" class="empty">
      没有匹配的接口<br />
      <button type="button" class="link" @click="apis.resetFilters()">清除筛选</button>
    </div>
  </div>
</template>

<style scoped>
.allApis {
  flex:1;
  min-width:0;
  padding: 0 12px 0 8px;
  margin-bottom: 4px;
  font-weight: 550;
}
.allApis span {
  margin-left: auto;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.treeRow .folderToggle {
  flex: 0 0 20px;
  width: 20px;
  color: var(--muted);
}
.treeRow.selected {
  background: var(--light);
}
.treeRow.selected .folder,
.treeRow.selected .folder .ic {
  color: var(--accent);
}
.treeRow {
  display: flex;
  align-items: center;
  gap: 2px;
  border-radius: 6px;
  padding-right: 4px;
}
.treeRow:hover {
  background: var(--hover, rgba(127, 127, 127, 0.08));
}
.treeRow .folder {
  flex: 1;
  min-width: 0;
  background: none;
  border: none;
  text-align: left;
  padding-left: 2px;
}
.folder.sub {
  font-size: 13px;
}
.rowActs {
  display: none;
  align-items: center;
  gap: 1px;
}
.treeRow:hover .rowActs {
  display: inline-flex;
}
.treeRow.dropOver {
  outline: 1px dashed var(--accent, #6366f1);
  background: var(--sel, rgba(99, 102, 241, 0.12));
}
.node.dragging {
  opacity: 0.45;
}
.nodeRow {
  display: flex;
  align-items: center;
  gap: 2px;
  padding-right: 4px;
}
.nodeRow .node {
  flex: 1;
  min-width: 0;
}
.nodeRow .nodeMore {
  flex: none;
  width: 24px;
  height: 26px;
  opacity: 0.6;
}
.nodeRow:focus-within .nodeMore, .nodeRow:hover .nodeMore, .node.active + .nodeMore {
  opacity: 1;
}
.renameBox {
  flex: 1;
  min-width: 0;
  height: 24px;
  padding: 1px 6px;
  font-size: 12px;
  border: 1px solid var(--edge);
  border-radius: 5px;
  background: var(--bg);
}
.folderAddBar {
  padding: 6px 10px;
  font-size: 12px;
  border-bottom: 1px solid var(--edge);
}
.folderAddBar .row {
  margin-top: 4px;
  gap: 4px;
}
.btn.small {
  padding: 3px 6px;
  font-size: 12px;
}
@media (hover:none){.nodeRow .nodeMore{opacity:1}.treeRow .rowActs{display:inline-flex}}
</style>
