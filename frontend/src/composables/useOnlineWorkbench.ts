import { getApiBase } from '@/api/http'
import { folderPath } from './onlineActions'
import { inject, ref, watch } from 'vue'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { parseOpenApiDocument } from '@/formats/openapi'
import { normalizeCollectionConfig } from '@/utils/collectionConfig'
import { asObject } from '@/utils/onlineEdit'
import { syncFieldDescriptions } from '@/utils/apiDocumentation'
import { readBindings, schemaIndex } from '@/views/models/projectBindings'
import { createApi, specialTabs, type HttpMethod, type ApiItem } from '@/mocks/apis'

export const onlineEditor = Symbol('online-editor')
export function useEditorApis() {
  return inject(onlineEditor, false) ? useOnlineApis() : useApis()
}

/**
 * 在线项目的集合级配置（认证、公共请求头 / 查询、变量等）按账号存本机：
 * 快照加载时回填，修改后写回 localStorage；不上传服务端，目录结构仍以服务端为准（P0·08）。
 */
const ONLINE_COLLECTION_KEY = 'specferry.online.collection.v1:'
function loadOnlineCollection(ctx: string) {
  try {
    const raw = localStorage.getItem(ONLINE_COLLECTION_KEY + ctx)
    if (!raw) return normalizeCollectionConfig(undefined)
    return normalizeCollectionConfig(JSON.parse(raw) as Record<string, unknown>)
  } catch {
    return normalizeCollectionConfig(undefined)
  }
}

// 按服务端父子关系还原目录。没有标签的请求放在根层。
export function projectRequests(objects: OnlineObjectVM[]) {
  const folders = new Map(objects.filter((o) => o.kind === 'folder').map((o) => [o.id, o]))
  const index = schemaIndex(objects)
  const schemas = Object.fromEntries([...index].flatMap(([name, o]) => o ? [[name, o.raw.schema]] : []))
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
    const item = { ...request, ...location(o), id: o.id, fieldDescriptions, docEndpoint,
      modelRefs: readBindings(contract, index) }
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
  /** 当前在线集合上下文键（用于本机集合配置的存取；空串表示不在在线项目） */
  let collectionCtx = ''
  watch(
    () => online.collection,
    (c) => {
      if (!collectionCtx) return
      try {
        localStorage.setItem(
          ONLINE_COLLECTION_KEY + collectionCtx,
          JSON.stringify({ ...c, folders: undefined }),
        )
      } catch {
        /* 存储不可用（隐私模式）不影响主流程 */
      }
    },
    { deep: true },
  )
  // 仅在当前会话保留已编辑的试调值，不写入项目定义或浏览器存储。
  const sessions = new Map<string, {
    items: (Pick<ApiItem, 'id'> & Partial<ApiItem>)[]; opened: number[]; current: number; stars: number[]
    definitions: Map<string,string>; generatedBodies: Map<string,string>
  }>()
  let definitions = new Map<string, string>()
  let generatedBodies = new Map<string, string>()
  watch(
    [ds.mode, ds.onlineSnapshot, ds.onlineContextKey],
    ([mode, snapshot, key]) => {
      const active = mode === 'online' && snapshot && key
      const next = active ? JSON.stringify([getApiBase(), key]) : ''
      const hash = active ? snapshot.rootHash : ''
      if (next === context && hash === root) return
      const same = next !== '' && context === next
      if (!same && context) {
        const ids = new Set(online.opened)
        const items = online.items.map((item,i) => item.dirty || ids.has(i) ? item : { id: item.id })
        sessions.set(context, {items, opened:online.opened, current:online.current, stars:[...online.stars],
          definitions, generatedBodies})
      }
      const prior = same ? undefined : sessions.get(next)
      if (prior) {
        definitions = prior.definitions
        generatedBodies = prior.generatedBodies
        sessions.delete(next)
      }
      const previous = same ? online.items : prior?.items ?? []
      const { groups: names, items, empty } = projectRequests(active ? ds.onlineObjects.value : [])
      // 目录与其他接口更新时保留当前试调值，跨项目或接口定义变更时重新加载。
      const nextDefinitions = new Map(
        ds.onlineObjects.value
          .filter((o) => o.kind === 'operation')
          .map((o) => [o.id, JSON.stringify(o.raw.contract)]),
      )
      const priorItems = new Map(previous.map((x) => [x.id, x]))
      const nextBodies = new Map(items.map(item => [item.id!, item.body]))
      for (const item of items) {
        const old = priorItems.get(item.id)
        if (old?.url && item.id && definitions.get(item.id) === nextDefinitions.get(item.id)) {
          const { name, g, folder, description, docSections, fieldDescriptions, modelRefs } = item
          const body = old.body === generatedBodies.get(item.id) ? item.body : old.body
          Object.assign(item, old, { name, g, folder, description, docSections, fieldDescriptions, modelRefs, body })
          syncFieldDescriptions(item)
        }
      }
      definitions = nextDefinitions
      generatedBodies = nextBodies
      const index = new Map(items.map((x, i) => [x.id, i]))
      const remap = (indices: number[]) =>
        indices.map((i) => index.get(previous[i]?.id)).filter((i): i is number => i !== undefined)
      const current = remap([prior?.current ?? online.current])[0] ?? 0
      online.leave()
      online.restoreSnapshot({
        items,
        current,
        opened: remap(prior?.opened ?? online.opened),
        stars: remap(prior?.stars ?? [...online.stars]),
        closed: [],
        history: same ? online.historyList : [],
        collection: loadOnlineCollection(next),
      }, false, same)
      Object.assign(online.collection, { folders: empty })
      collectionCtx = next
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
