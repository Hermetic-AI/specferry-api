import { protoOf, protocolName, type ProtoKind, type ApiItem } from '@/mocks/apis'
import { nextTick, ref } from 'vue'
import { platformApi } from '@/api/platform'
import type { ChangeItem } from '@/api/types'
import { usePlatform, platformErrorInfo } from '@/stores/platform'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { useOnlineApis, type CreatePayload } from '@/stores/apis'
import { useApiNavigation } from './useApiNavigation'
import { useUi } from '@/stores/ui'
import ApiCreateDialog from '@/components/domain/ApiCreateDialog.vue'
import NewFolderModal from '@/components/domain/NewFolderModal.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import {
  createOperationObject,
  createFolderObject,
  contractPath,
  uuidV4,
  validateOperationForm,
  applyOperationForm,
  operationFormFrom,
} from '@/utils/onlineEdit'
import { applyOnlineDocumentation, type DocumentationDraft } from '@/utils/documentationEdit'

export const writing = ref(false)
export function folderPath(o: OnlineObjectVM, all: Map<string, OnlineObjectVM>) {
  const parts: string[] = []
  const seen = new Set<string>()
  let current: OnlineObjectVM | undefined = o
  while (current && current.kind === 'folder' && !seen.has(current.id)) {
    seen.add(current.id)
    parts.unshift(current.name === current.id ? '未命名目录' : current.name.replaceAll('/', '／'))
    current = all.get(String(current.raw.parentId ?? ''))
  }
  return parts.join('/')
}

export function onlineActions() {
  const ds = useDataSource(),
    platform = usePlatform(),
    ui = useUi(),
    store = useOnlineApis()
  let snap = ds.onlineSnapshot.value
  const account = platform.user?.userId
  const key = ds.onlineContextKey.value
  const folders = ds.onlineObjects.value.filter((o) => o.kind === 'folder')
  const byId = new Map(folders.map((o) => [o.id, o]))
  const paths = folders.map((o) => folderPath(o, byId))
  const options = ['根目录', ...paths]
  const current = () =>
    !!snap &&
    ds.mode.value === 'online' &&
    key === ds.onlineContextKey.value &&
    snap.projectId === platform.projectId &&
    snap.lineId === platform.lineId &&
    account === platform.user?.userId
  function valid() {
    if (writing.value) {
      ui.toast('正在保存，请稍候')
      return false
    }
    if (!current() || snap !== ds.onlineSnapshot.value || ds.onlineLoading.value) {
      ui.toast('项目内容已变化或正在加载，请刷新后重试')
      return false
    }
    if (!platform.can('contract.write')) {
      ui.toast('需要项目编辑权限')
      return false
    }
    return true
  }
  async function submit(changes: ChangeItem[], message: string, focus?: string) {
    if (!valid() || !snap) return
    const modal = ui.modal
    const release = platform.beginPending()
    writing.value = true
    let written = false
    try {
      const result = await platformApi.submitChanges(
        snap.projectId,
        snap.lineId,
        { expectedRev: snap.rev, changes },
        uuidV4(),
      )
      written = true
      if (modal && ui.modal === modal) ui.closeModal()
      if (!current()) return
      await platform.refreshLines()
      if (!current()) return
      await ds.refreshOnline()
      await nextTick()
      if (!current()) return
      if (ds.onlineError.value || ds.onlineRev.value < result.rev) {
        ui.toast('已保存，列表加载失败，请刷新接口')
        return
      }
      if (focus) {
        const i = store.items.findIndex((x) => x.id === focus)
        if (i >= 0) {
          store.resetFilters()
          useApiNavigation().openDetail(i, 'debug')
        }
      }
      ui.toast(message)
      return true
    } catch (e) {
      const info = platformErrorInfo(e)
      ui.toast(
        written
          ? '已保存，请刷新接口列表'
          : info.status === 409
            ? '项目已被他人修改，请刷新后再操作'
            : info.status === 403
              ? '没有修改此项目的权限'
              : info.timeout || info.network
                ? '暂时无法确认结果，请刷新后核对'
                : '操作未完成，请检查名称、路径或目录是否重复',
      )
    } finally {
      writing.value = false
      release()
    }
  }
  // 仅在自己的提交成功且仍是同一条定义时合回调试值。域名来自用户原先的调试地址。
  function restoreDebug(item: ApiItem, saved: ApiItem, path: string) {
    if (saved.docEndpoint?.path !== path || saved.m !== item.m) return
    const prefix = item.url.match(/^(?:https?:\/\/[^/?#]+|\{\{[^{}]+\}\})/i)?.[0] ?? ''
    const suffix = item.url.match(/[?#].*$/)?.[0] ?? ''
    const url = contractPath(item.url) === path ? item.url :
      prefix + path.replaceAll(/\{([\w.-]+)\}/g, '{{$1}}') + suffix
    const { params, headers, body, bodyType, bodyFields, auth, token, authConfig, pre, post, assert,
      assertRules, timeoutMs, followRedirects, examples, defaultExampleId, dirty } = item
    Object.assign(saved, { url, params, headers, body, bodyType, bodyFields, auth, token,
      authConfig, pre, post, assert, assertRules, timeoutMs, followRedirects, examples, defaultExampleId, dirty })
  }
  async function saveDocumentation(
    id: string,
    draft: DocumentationDraft,
  ) {
    if (!valid()) return
    if (!platform.can('manual.write')) {
      ui.toast('需要接口说明编辑权限')
      return
    }
    const obj = ds.findOnlineById(id)
    if (!obj || obj.kind !== 'operation') return
    if (ds.onlineObjects.value.some(
      (o) => o.id !== id && o.method === draft.method && o.path === draft.path,
    )) {
      ui.toast('该方法和路径已存在')
      return
    }
    const object = applyOnlineDocumentation(obj.raw, draft)
    const previous = store.items.find(item => item.id === id)
    const ok = await submit(
      [{ op: 'upsert', object, ifDigest: obj.digest }],
      '接口文档已保存',
    )
    const saved = store.items.find(item => item.id === id)
    if (ok && previous && saved && current() && previous.docEndpoint?.path !== draft.path &&
        JSON.stringify((obj.raw.contract as Record<string, unknown>)?.parameters) === JSON.stringify(object.contract.parameters))
      restoreDebug(previous, saved, draft.path)
    return ok
  }
  function edit(id?: string, parent = '', type: ProtoKind = 'HTTP', startCurl = false) {
    if (!valid()) return
    let obj = id ? ds.findOnlineById(id) : undefined
    const item = id ? store.items.find((x) => x.id === id) : undefined
    if (id && (!obj || !item)) return
    const group = Math.max(0, folders.findIndex((f) => f.id === (obj?.raw.parentId || parent)) + 1)
    const kind = item ? protoOf(item.m) : type
    const initial = {
      name: item?.name ?? '',
      verb: item?.m ?? 'GET',
      endpoint: kind === 'HTTP' && item?.url.startsWith('{{') ? contractPath(item.url) : item?.url ?? '',
      group,
      auth: '无需认证',
      config: item?.config ?? {},
    }
    ui.openModal({
      title: obj ? '保存接口' : startCurl ? '导入 cURL' : '新建 ' + protocolName(kind) + ' 接口',
      component: ApiCreateDialog,
      props: {
        kind, startCurl,
        editing: !!obj,
        onlineFolders: options,
        initial,
        canName: platform.can('manual.write'),
        onReload: async () => {
          if (!current() || writing.value) return
          await ds.refreshOnline()
          if (!current() || ds.onlineError.value || !ds.onlineSnapshot.value) return
          const latest = id ? ds.findOnlineById(id) : undefined
          if (id && latest?.kind !== 'operation') return
          snap = ds.onlineSnapshot.value
          obj = latest
          return ['版本 r' + snap.rev, latest?.name, latest?.method, latest?.path].filter(Boolean).join(' · ')
        },
        onSubmit: async (input: CreatePayload) => {
          const special = input.kind !== 'HTTP'
          const path = special ? '/' + input.endpoint.replace(/^[a-z]+:\/\//i, '').replace(/^\/+/, '') : contractPath(input.endpoint)
          const parentId = folders[input.group - 1]?.id ?? ''
          if (parentId && ds.findOnlineById(parentId)?.kind !== 'folder') {
            ui.toast('原目录已移除，请重新选择有效目录')
            return false
          }
          const form = {
            ...(obj ? operationFormFrom(obj.raw) : { description: '' }),
            method: input.verb,
            path,
            summary: input.name,
            parentId,
          }
          const err = validateOperationForm(form)
          if (err) {
            ui.toast(err)
            return
          }
          if (
            ds.onlineObjects.value.some(
              (o) => o.id !== id && o.method === input.verb && o.path === path,
            )
          ) {
            ui.toast('该方法和路径已存在')
            return
          }
          const target = id ?? uuidV4()
          const object = obj
            ? applyOperationForm(obj.raw, form)
            : createOperationObject({
                id: target,
                parentId,
                form,
                allowManual: platform.can('manual.write'),
              })
          if (obj && !platform.can('manual.write')) {
            if (input.name !== item?.name) {
              ui.toast('没有修改接口名称的权限')
              return
            }
            if (obj.raw.manual) object.manual = obj.raw.manual
            else delete object.manual
          }
          if (special) {
            object.protocol = input.kind.toLowerCase()
            object.contract = { ...object.contract as object, endpoint: input.endpoint, config: input.config }
          }
          const imp = input.imported
          if (imp) {
            // 重复值只保留在试调中。契约按位置和名称声明一次，不能覆盖已有参数说明。
            const contract = object.contract as Record<string, unknown>
            const parameters = Array.isArray(contract.parameters) ? [...contract.parameters] : []
            for (const [name, , location] of [...(imp.params ?? []), ...(imp.headers ?? [])]) {
              const where = location.toLowerCase()
              if (!name.trim() || parameters.some(p => p.in === where && p.name === name)) continue
              parameters.push({ name, in: where, schema: { type: 'string' } })
            }
            object.contract = { ...contract, parameters }
          }
          const ok = await submit(
            [{ op: 'upsert', object, ...(obj ? { ifDigest: obj.digest } : {}) }],
            obj ? '接口已更新' : '接口已创建',
            target,
          )
          if (!ok || !current()) return false
          const saved = store.items.find(x => x.id === target)
          if (saved && !special && item && obj &&
              JSON.stringify((obj.raw.contract as Record<string, unknown>)?.parameters) ===
              JSON.stringify((object.contract as Record<string, unknown>)?.parameters))
            restoreDebug(item, saved, path)
          if (saved && imp && saved.docEndpoint?.path === path) Object.assign(saved, imp, {
            url: imp.url && contractPath(imp.url) === path ? imp.url : saved.url,
          })
          return true
        },
      },
    })
  }
  function folder(path = '', rename = false) {
    if (!valid()) return
    const existing = path ? find(path) : undefined
    if (path && !existing) return
    const parent = rename ? existing?.raw.parentId : existing?.id
    const group = folders.findIndex((f) => f.id === parent) + 1
    ui.openModal({
      title: rename ? '修改目录' : '新建接口目录',
      component: NewFolderModal,
      props: {
        onlineFolders: options,
        initialGroup: group,
        initialName: rename ? existing?.name : '',
        onSubmit: (name: string, index: number) => {
          const parentId = folders[index - 1]?.id ?? ''
          if (name.includes('/') || !name.trim()) {
            ui.toast('请填写不含斜杠的目录名称')
            return
          }
          if (
            folders.some(
              (f) =>
                f.name === name &&
                (f.raw.parentId || '') === parentId &&
                (!rename || f !== existing),
            )
          ) {
            ui.toast('此目录下已存在同名文件夹')
            return
          }
          const change: ChangeItem =
            rename && existing
              ? { op: 'upsert', ifDigest: existing.digest, object: { ...existing.raw, name } }
              : { op: 'upsert', object: createFolderObject({ id: uuidV4(), parentId, name }) }
          void submit([change], rename ? '目录已更新' : '目录已创建')
        },
      },
    })
  }
  function find(path: string) {
    const hits = folders.filter((_, i) => paths[i] === path)
    if (hits.length !== 1) {
      ui.toast('无法唯一定位目录，请刷新后确认')
      return
    }
    return hits[0]
  }
  function remove(target?: OnlineObjectVM) {
    if (!valid() || !target) return
    const isFolder = target.kind === 'folder'
    const children = ds.onlineObjects.value.filter((o) => o.raw.parentId === target.id)
    const changes: ChangeItem[] = children.map((o) => ({
      op: 'upsert',
      object: { ...o.raw, parentId: target.raw.parentId ?? null },
      ifDigest: o.digest,
    }))
    changes.push({ op: 'delete', id: target.id, ifDigest: target.digest })
    const noun = isFolder ? '目录' : '接口'
    ui.openModal({
      title: '删除' + noun,
      component: ConfirmDialog,
      props: {
        message:
          '确定删除「' +
          target.name +
          '」？' +
          (isFolder
            ? '子目录和接口会移到上一级，内容将保留。'
            : '删除后团队成员将无法再使用这个接口。'),
        confirmText: '确认删除',
        danger: true,
        onConfirm: () => void submit(changes, noun + '已删除'),
      },
    })
  }
  return {
    submit,
    saveDocumentation,
    edit,
    folder,
    removeFolder: (path: string) => remove(find(path)),
    removeItem: (id: string) => remove(ds.findOnlineById(id)),
    createIn: (path: string) => {
      const f = find(path)
      if (f) edit(undefined, f.id)
    },
  }
}
