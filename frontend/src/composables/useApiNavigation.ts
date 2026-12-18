import { defineStore, storeToRefs } from 'pinia'
import { computed, ref, watch } from 'vue'
import { groups } from '@/mocks/apis'
import router from '@/router'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'

export type ApiMode = 'list' | 'doc' | 'edit' | 'debug' | 'cases' | 'mock'

// 目录名在在线重排后仍然有效，分组下标只在当前快照内有效。
const useNavigation = defineStore('apiNavigation', () => {
  const source = useDataSource()
  const platform = usePlatform()
  const local = useApis()
  const online = useOnlineApis()
  const isOnline = computed(() => source.mode.value === 'online')
  const store = computed(() => (isOnline.value ? online : local))
  const groupNames = computed(() => (isOnline.value ? online.searchGroups : groups))
  const mode = ref<ApiMode>('list')
  const scope = ref<{ group: string; folder: string } | null>(null)
  const method = ref('')
  const page = ref(1)
  const pageSize = ref(25)
  const scrollTop = ref(0)

  function showList() {
    mode.value = 'list'
    if (router.currentRoute.value.name !== 'api') void router.push('/api')
  }

  function selectFolder(group?: string, folder = '') {
    scrollTop.value = 0
    scope.value = group === undefined ? null : { group, folder }
    method.value = ''
    page.value = 1
    showList()
  }

  function openDetail(i: number, target: Exclude<ApiMode, 'list'> = 'doc') {
    if (!store.value.items[i]) return
    store.value.openItem(i)
    mode.value = target
    if (router.currentRoute.value.name !== 'api') void router.push('/api')
  }

  function openLocal(i: number, target: Exclude<ApiMode, 'list'> = 'debug') {
    if (isOnline.value || !local.items[i]) return
    openDetail(i, target)
  }

  function resetView() {
    scrollTop.value = 0
    mode.value = 'list'
    scope.value = null
    method.value = ''
    page.value = 1
  }

  watch(
    [
      source.mode,
      () => (isOnline.value ? platform.projectId : source.workspaceRoot.value),
      () => (isOnline.value ? platform.lineId : source.workspaceActiveCollectionId.value),
      () => (isOnline.value ? platform.user?.userId : ''),
    ],
    resetView,
    { flush: 'sync' },
  )

  watch(
    () => {
      if (!scope.value) return true
      const { group, folder } = scope.value
      const g = groupNames.value.indexOf(group)
      return g !== -1 && (!folder || store.value.folderPaths.includes(g + '/' + folder))
    },
    (valid) => {
      if (!valid) {
        scope.value = null
        page.value = 1
      }
    },
  )

  watch(
    () => router.currentRoute.value.name,
    (next, prev) => {
      if (next === 'api' && prev === 'projects') resetView()
    },
  )

  // 本地创建弹窗在 store 内完成提交和定位，快捷请求只存在于会话标签里。
  watch([() => local.current, () => local.items.length], ([i, count], [, prior]) => {
    if (isOnline.value || count !== prior + 1 || i !== prior || !local.items[i]?.draft) return
    mode.value = 'debug'
    if (router.currentRoute.value.name !== 'api') void router.push('/api')
  })

  return {
    isOnline,
    mode,
    scrollTop,
    scope,
    method,
    page,
    pageSize,
    groupNames,
    showList,
    selectFolder,
    openDetail,
    openLocal,
  }
})

export function useApiNavigation() {
  const nav = useNavigation()
  return {
    ...storeToRefs(nav),
    showList: nav.showList,
    selectFolder: nav.selectFolder,
    openDetail: nav.openDetail,
    openLocal: nav.openLocal,
  }
}
