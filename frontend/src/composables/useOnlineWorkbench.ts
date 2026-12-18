import { folderPath } from './onlineActions'
import { inject, ref, watch } from 'vue'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { parseOpenApiDocument } from '@/formats/openapi'
import { normalizeCollectionConfig } from '@/utils/collectionConfig'
import { asObject } from '@/utils/onlineEdit'
import { syncFieldDescriptions } from '@/utils/apiDocumentation'
import { createApi, specialTabs, type HttpMethod, type ApiItem } from '@/mocks/apis'

export const onlineEditor = Symbol('online-editor')
export function useEditorApis() {
  return inject(onlineEditor, false) ? useOnlineApis() : useApis()
}

// 按服务端父子关系还原目录。没有标签的请求放在根层。
export function projectRequests(objects: OnlineObjectVM[]) {
  const folders = new Map(objects.filter((o) => o.kind === 'folder').map((o) => [o.id, o]))
  const schemas = Object.fromEntries(
    objects.filter((o) => o.kind === 'schema').map((o) => [o.name, o.raw.schema]),
  )
  const groups: string[] = []
  const items: ApiItem[] = []
  const empty: string[] = []
  function pathLocation(path: string) {
    const [first, ...remaining] = path.split('/')
    if (!first) return { g: -1, folder: '' }
    if (!groups.includes(first)) groups.push(first)
    return { g: groups.indexOf(first), folder: remaining.join('/') }
  }
  for (const folder of folders.values()) {
    const { g, folder: sub } = pathLocation(folderPath(folder, folders))
    if (sub) empty.push(g + '/' + sub)
  }
  function location(o: OnlineObjectVM) {
    const parent = folders.get(String(o.raw.parentId ?? ''))
    return pathLocation(parent ? folderPath(parent, folders) : o.folder)
  }
  for (const o of objects) {
    if (o.kind !== 'operation' || !o.path || !o.method) continue
    const manual = asObject(o.raw.manual)
    const contract = asObject(o.raw.contract)
    if (Object.hasOwn(specialTabs, o.method) && typeof contract?.endpoint === 'string') {
      const item = createApi([0, o.method as HttpMethod, o.summary || o.path, contract.endpoint])
      items.push({ ...item, ...location(o), id: o.id, config: asObject(contract.config) ?? {},
        description: String(manual?.description ?? ''), auth: '无需认证', token: '', headers: [], body: '', pre: '', post: '', assert: '' })
      continue
    }
    const op = {
      ...asObject(o.raw.contract),
      summary: o.summary || o.path,
      description: manual?.description ?? contract?.description,
    }
    const doc = {
      openapi: '3.0.3',
      paths: { [o.path]: { [o.method.toLowerCase()]: op } },
      components: { schemas },
    }
    const request = parseOpenApiDocument(doc).apis[0]
    if (!request) continue
    const fieldDescriptions = Object.fromEntries(
      Object.entries(asObject(manual?.fieldDescriptions) ?? {}).filter(
        (pair): pair is [string, string] => typeof pair[1] === 'string',
      ),
    )
    const docEndpoint = { method: request.m, path: o.path }
    const item = { ...request, ...location(o), id: o.id, fieldDescriptions, docEndpoint }
    syncFieldDescriptions(item)
    items.push(item)
  }
  return { groups, items, empty }
}

export function useOnlineWorkbench() {
  const ds = useDataSource()
  const online = useOnlineApis()
  const local = useApis()
  // 两个界面的执行位置选择与顶栏一致。
  watch(
    () => local.execMode,
    (mode) => {
      if (mode !== online.execMode) online.setExecMode(mode)
    },
    { immediate: true },
  )
  watch(
    () => online.execMode,
    (mode) => {
      if (mode !== local.execMode) local.setExecMode(mode)
    },
  )
  const groups = ref<string[]>([])
  let context = ''
  let root = ''
  let definitions = new Map<string, string>()
  watch(
    [ds.mode, ds.onlineSnapshot, ds.onlineContextKey],
    ([mode, snapshot, key]) => {
      const active = mode === 'online' && snapshot && key
      const next = active ? key : ''
      const hash = active ? snapshot.rootHash : ''
      if (next === context && hash === root) return
      const same = next !== '' && context === next
      const previous = same ? online.items : []
      const { groups: names, items, empty } = projectRequests(active ? ds.onlineObjects.value : [])
      // 目录与其他接口更新时保留当前试调值，跨项目或接口定义变更时重新加载。
      const nextDefinitions = new Map(
        ds.onlineObjects.value
          .filter((o) => o.kind === 'operation')
          .map((o) => [o.id, JSON.stringify(o.raw.contract)]),
      )
      const priorItems = new Map(previous.map((x) => [x.id, x]))
      for (const item of items) {
        const old = priorItems.get(item.id)
        if (old && item.id && definitions.get(item.id) === nextDefinitions.get(item.id)) {
          const { name, g, folder, description, docSections, fieldDescriptions } = item
          Object.assign(item, old, { name, g, folder, description, docSections, fieldDescriptions })
          syncFieldDescriptions(item)
        }
      }
      definitions = nextDefinitions
      const index = new Map(items.map((x, i) => [x.id, i]))
      const remap = (indices: number[]) =>
        indices.map((i) => index.get(previous[i]?.id)).filter((i): i is number => i !== undefined)
      const current = remap([online.current])[0] ?? 0
      online.leave()
      online.restoreSnapshot({
        items,
        current,
        opened: remap(online.opened),
        stars: remap([...online.stars]),
        closed: [],
        history: same ? online.historyList : [],
        collection: normalizeCollectionConfig(undefined),
      })
      Object.assign(online.collection, { folders: empty })
      if (!same) online.resetFilters()
      if (items.length) online.jump(current)
      online.searchGroups = names
      groups.value = names
      context = next
      root = hash
    },
    { immediate: true },
  )
  return { online, groups }
}
