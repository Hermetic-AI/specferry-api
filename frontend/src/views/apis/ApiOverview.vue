<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import { useEndpointActions } from '@/composables/useEndpointActions'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { openNewMenu } from '@/composables/useNewMenu'
import { displayName, protocolName } from '@/mocks/apis'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { useSession } from '@/stores/session'
import { useShell } from '@/composables/useShell'
import { documentationPath } from '@/utils/apiDocumentation'

const router = useRouter()
defineEmits<{ ask: [] }>()
const platform = usePlatform()
const session = useSession()
const { hasEndpointActions, openEndpointMenu } = useEndpointActions()
const { toggleSide } = useShell()
const source = useDataSource()
const local = useApis()
const online = useOnlineApis()
const team = computed(() => source.mode.value === 'online')
const apis = computed(() => (team.value ? online : local))
const project = computed(() =>
  team.value ? platform.currentProject?.displayName : local.collection.name,
)
const canCreate = computed(() =>
  team.value ? platform.can('contract.write') : local.canAct('add'),
)
const { scope, method, page, pageSize, scrollTop, groupNames, openDetail, selectFolder } =
  useApiNavigation()
const tableArea = ref<HTMLElement>()
onMounted(() => {
  if (tableArea.value) tableArea.value.scrollTop = scrollTop.value
})
const trail = computed(() =>
  scope.value ? [scope.value.group, ...scope.value.folder.split('/').filter(Boolean)] : [],
)
const title = computed(() => trail.value.at(-1) ?? '全部接口')
const hasFilters = computed(
  () => method.value || apis.value.treeFilter || apis.value.filterBy !== 'all' || apis.value.fav,
)

function resetFilters() {
  apis.value.resetFilters()
  method.value = ''
}

function showAncestor(index: number) {
  selectFolder(trail.value[0], trail.value.slice(1, index + 1).join('/'))
}

// 与左侧目录共用搜索、协议与收藏筛选；保留原下标，翻页后仍能定位到正确接口。
const rows = computed(() => {
  const filter = scope.value
  const store = apis.value
  return store.items.flatMap((item, index) => {
    const group = groupNames.value[item.g]
    const folder = item.folder || ''
    if (
      filter &&
      (group !== filter.group ||
        (filter.folder && folder !== filter.folder && !folder.startsWith(filter.folder + '/')))
    )
      return []
    if (!store.available(index)) return []
    const path = documentationPath(item.docEndpoint?.path ?? item.url)
    const verb = item.docEndpoint?.method ?? item.m
    const directory = [group, folder].filter(Boolean).join(' / ')
    return [
      { item, index, group, directory, path, verb, name: displayName(verb, item.name) || path },
    ]
  })
})
const methods = computed(() => {
  const list = new Set<string>(rows.value.map(({ verb }) => verb))
  if (method.value) list.add(method.value)
  return [...list].sort()
})
const results = computed(() =>
  method.value ? rows.value.filter((r) => r.verb === method.value) : rows.value,
)
const pages = computed(() => Math.max(1, Math.ceil(results.value.length / pageSize.value)))
const offset = computed(() => (page.value - 1) * pageSize.value)
const visibleRows = computed(() => results.value.slice(offset.value, offset.value + pageSize.value))

watch(
  pages,
  (count) => {
    if (page.value > count) page.value = count
  },
  { immediate: true },
)
watch(
  [method, pageSize, () => apis.value.treeFilter, () => apis.value.filterBy, () => apis.value.fav],
  () => {
    page.value = 1
  },
)
watch([page, scope, results], () => {
  if (tableArea.value) tableArea.value.scrollTop = 0
})
function openResult(event: KeyboardEvent, index?: number) {
  if (event.isComposing || event.keyCode === 229 || event.repeat || index === undefined) return
  event.preventDefault()
  event.stopPropagation()
  const debug = event.ctrlKey || event.metaKey
  if (debug && !session.can('run')) return
  openDetail(index, debug ? 'debug' : 'doc')
}
</script>

<template>
  <section class="overview" aria-label="接口清单">
    <header>
      <div class="crumbs">
        <button class="icon onlySmall" aria-label="目录" @click="toggleSide">
          <AppIcon name="panel-left" />
        </button>
        <span class="cut">{{ project || '接口集合' }}</span>
        <span v-if="team && source.onlineSnapshot.value" class="cut">
          {{ platform.currentLine?.name }} · r{{ source.onlineRev.value }}
        </span>
        <template v-if="scope">
          <AppIcon name="chevron-right" :size="13" />
          <button @click="selectFolder()">全部接口</button>
          <template v-for="(part, index) in trail.slice(0, -1)" :key="index">
            <AppIcon name="chevron-right" :size="13" />
            <button class="cut" @click="showAncestor(index)">{{ part }}</button>
          </template>
        </template>
      </div>
      <div class="heading">
        <h1 class="cut" :title="title">{{ title }}</h1>
        <span class="count" aria-live="polite">{{ results.length }}</span>
        <div v-if="canCreate || team" class="overviewActions">
          <button v-if="team && canCreate" class="btn sourceImport" @click="router.push('/formats?target=online&source=code&from=api')">
            <AppIcon name="code" :size="15" />源码导入
          </button>
          <button v-if="team && platform.can('contract.read')" class="btn ask" aria-label="问接口"
            :disabled="!source.onlineSnapshot.value" @click="$emit('ask')">
            <AppIcon name="bot" :size="16" /><span>问接口</span>
          </button>
          <button
            v-if="canCreate"
            class="btn"
            @click="router.push(team ? '/formats?target=online' : '/formats?target=local')"
          >
            <AppIcon name="upload" :size="15" />导入
          </button>
          <button v-if="canCreate" class="btn primary" @click="openNewMenu($event.currentTarget)">
            <AppIcon name="plus" :size="15" />新建接口
          </button>
        </div>
      </div>
      <div class="filters">
        <label class="search">
          <AppIcon name="search" :size="15" />
          <input
            type="search"
            aria-label="搜索接口清单"
            placeholder="筛选当前列表 · 名称、路径或目录"
            title="Enter 阅读首条结果，Ctrl+Enter 调试"
            @keydown.enter="openResult($event, visibleRows[0]?.index)"
            :value="apis.treeFilter"
            @input="apis.setFilter(($event.target as HTMLInputElement).value)"
          />
        </label>
        <select v-model="method" class="field" aria-label="按请求方法筛选">
          <option value="">全部方法</option>
          <option v-for="verb in methods" :key="verb" :value="verb">{{ verb }}</option>
        </select>
        <button v-if="apis.filterBy !== 'all'" class="chip" @click="apis.setScope('all')">
          {{ protocolName(apis.filterBy) }}<AppIcon name="x" :size="12" />
        </button>
        <button v-if="apis.fav" class="chip" @click="apis.toggleFav()">
          仅收藏<AppIcon name="x" :size="12" />
        </button>
        <button v-if="hasFilters" class="link" @click="resetFilters">重置筛选</button>
      </div>
    </header>

    <div
      ref="tableArea"
      class="tableArea"
      @scroll.passive="scrollTop = ($event.target as HTMLElement).scrollTop"
    >
      <table v-if="visibleRows.length">
        <thead>
          <tr>
            <th>接口名称</th>
            <th>请求方法与路径</th>
            <th>所属目录</th>
            <th aria-label="操作"></th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in visibleRows"
            :key="row.item.id || row.index"
            @click="openDetail(row.index)"
          >
            <td>
              <button class="name" :title="row.name + ' · Ctrl+Enter 调试'" @keydown.enter="openResult($event, row.index)">
                <AppIcon v-if="apis.stars.has(row.index)" name="star" :size="13" />
                <span class="cut">{{ row.name }}</span>
              </button>
            </td>
            <td>
              <div class="overviewAddress">
                <MethodBadge :m="row.verb" />
                <code class="cut" :title="row.path">{{ row.path }}</code>
              </div>
            </td>
            <td>
              <button
                v-if="row.group"
                class="directory"
                :title="row.directory"
                @click.stop="selectFolder(row.group, row.item.folder)"
              >
                <AppIcon name="folder" :size="14" /><span class="cut">{{ row.directory }}</span>
              </button>
              <span v-else class="root">根目录</span>
            </td>
            <td>
              <div class="rowActions">
                <button
                  v-if="session.can('run')"
                  class="run"
                  :aria-label="'调试 ' + row.name"
                  @click.stop="openDetail(row.index, 'debug')"
                >
                  <AppIcon name="play" :size="13" /><span>调试</span>
                </button>
                <button
                  v-if="hasEndpointActions"
                  class="icon"
                  title="更多操作"
                  :aria-label="'更多操作 · ' + row.name"
                  @click.stop="openEndpointMenu($event, row.index)"
                >
                  <AppIcon name="ellipsis" :size="16" />
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="noRows">
        <AppIcon :name="hasFilters ? 'file-search' : 'folder-open'" :size="29" />
        <h2>{{ hasFilters ? '没有匹配的接口' : '这里还没有接口' }}</h2>
        <button v-if="hasFilters" class="link" @click="resetFilters">清除筛选</button>
        <button v-else-if="scope" class="link" @click="selectFolder()">查看全部接口</button>
      </div>
    </div>
    <footer v-if="results.length">
      <span>{{ offset + 1 }}–{{ offset + visibleRows.length }} / {{ results.length }} 条</span>
      <select v-model.number="pageSize" class="field" aria-label="每页条数">
        <option v-for="size in [25, 50, 100]" :key="size" :value="size">{{ size }} 条 / 页</option>
      </select>
      <button class="icon" aria-label="上一页" :disabled="page === 1" @click="page--">
        <AppIcon name="chevron-left" :size="15" />
      </button>
      <span>{{ page }} / {{ pages }}</span>
      <button class="icon" aria-label="下一页" :disabled="page === pages" @click="page++">
        <AppIcon name="chevron-right" :size="15" />
      </button>
    </footer>
  </section>
</template>

<style scoped>
.overview {
  display: flex;
  flex: 1;
  min-height: 0;
  flex-direction: column;
  padding: 0 var(--pad);
  color: var(--text);
  container-type: inline-size;
  font-size: 13px;
}
header {
  padding: 20px 0 16px;
}
.crumbs,
.heading,
.filters,
.overviewActions,
.overviewAddress,
footer {
  display: flex;
  align-items: center;
  gap: 10px;
}
.crumbs {
  color: var(--muted);
  font-size: 12px;
  gap: 6px;
  min-height: 18px;
}
.crumbs button {
  color: inherit;
  padding: 0;
  min-width: 0;
}
.crumbs button:hover,
.directory:hover,
.name:hover,
.run:hover {
  color: var(--accent);
}
.heading {
  margin: 6px 0 18px;
}
h1 {
  font-size: 22px;
  line-height: 34px;
  margin: 0;
  letter-spacing: -0.025em;
}
.count {
  font-size: 12px;
  font-weight: 600;
  color: var(--accent);
  background: var(--light);
  padding: 3px 8px;
  border-radius: 6px;
}
.overviewActions {
  margin-left: auto;
  gap: 8px;
  flex-shrink: 0;
}
.filters {
  flex-wrap: wrap;
}
.filters .search {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0;
  width: min(350px, 58%);
  height: 34px;
  padding: 0 10px;
}
.filters .field,
footer select {
  width: auto;
  font-size: 13px;
  height: 34px;
}
.chip {
  gap: 5px;
  color: var(--accent);
  background: var(--light);
  border-radius: 6px;
  padding: 5px 8px;
}
.tableArea {
  flex: 1;
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 10px;
  scrollbar-gutter: stable;
}
table {
  width: 100%;
  table-layout: fixed;
  border-spacing: 0;
  border-collapse: separate;
  text-align: left;
}
thead {
  position: sticky;
  top: 0;
  z-index: 1;
}
th {
  background: var(--soft);
  font-size: 12px;
  height: 39px;
  color: var(--muted);
  font-weight: 550;
}
th,
td {
  padding: 0 16px;
  border-bottom: 1px solid var(--line);
  text-align: left;
}
th:first-child {
  width: 27%;
}
th:nth-child(3) {
  width: 22%;
}
th:last-child {
  width: 124px;
}
.rowActions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
}
td {
  height: 49px;
}
tbody tr {
  cursor: pointer;
}
tbody tr:hover,
tbody tr:focus-within {
  background: color-mix(in srgb, var(--light) 45%, var(--bg));
}
.name,
.directory,
.run {
  padding: 0;
  gap: 7px;
  max-width: 100%;
  height: 32px;
  font-size: 13px;
}
.name {
  font-weight: 550;
  color: var(--ink);
}
.name .ic {
  color: var(--orange);
}
.directory,
.run,
.root {
  color: var(--muted);
}
.run {
  padding: 0 6px;
  border-radius: 6px;
  font-size: 12px;
}
.run:hover {
  background: var(--light);
}
.overviewAddress .method {
  min-width: 49px;
  text-align: center;
  padding: 4px 6px;
  border-radius: 5px;
  background: color-mix(in srgb, currentColor 9%, transparent);
}
code {
  font: 12.5px var(--mono);
  color: var(--text);
}
.noRows {
  display: grid;
  height: 100%;
  place-content: center;
  justify-items: center;
  gap: 12px;
  color: var(--muted);
}
.noRows h2 {
  font-size: 14px;
}
footer {
  padding: 12px 0;
  color: var(--muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
footer select {
  margin-left: auto;
  height: 30px;
  font-size: 12px;
}
footer button:disabled {
  opacity: 0.4;
}
@container (max-width: 770px) {
  th,
  td {
    padding: 0 9px;
  }
  th:last-child {
    width: 88px;
  }
  .run span {
    display: none;
  }
}
@container (max-width: 580px) {
  header {
    padding: 10px 0;
  }
  .heading {
    margin-bottom: 10px;
  }
  h1 {
    font-size: 18px;
  }
  .overviewActions .sourceImport, .overviewActions .ask span {
    display: none;
  }
  .filters .search {
    flex: 1 0 130px;
    width: auto;
  }
  thead {
    display: none;
  }
  tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    padding: 8px 10px;
    border-bottom: 1px solid var(--line);
  }
  td {
    height: auto;
    padding: 0;
    border: none;
    min-width: 0;
  }
  td:nth-child(2) {
    grid-area: 2 / 1 / auto / 3;
  }
  td:nth-child(3) {
    grid-area: 3 / 1 / auto / 3;
  }
  td:last-child {
    grid-area: 1 / 2;
  }
  .directory,
  .root {
    font-size: 12px;
    height: 25px;
  }
  footer {
    gap: 4px;
  }
  footer select {
    padding-left: 6px;
  }
}
</style>
