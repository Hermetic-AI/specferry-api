<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { shareSelection } from '@/stores/shareSelection'
import { usePlatform } from '@/stores/platform'
import { useDataSource } from '@/stores/dataSource'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { useApis } from '@/stores/apis'
import { projectRequests } from '@/composables/useOnlineWorkbench'
import { openProjectRequest } from '@/composables/openProjectRequest'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { useSiteVersion } from '@/composables/useSiteVersion'
import ReleaseComparison from './ReleaseComparison.vue'
import SitePublishPanel from './SitePublishPanel.vue'
import { groups, type HttpMethod } from '@/mocks/apis'
import { ApiError, getApiBase, http } from '@/api/http'
import { documentationPath, makeDocumentation } from '@/utils/apiDocumentation'
import type { DocFormat } from '@/utils/docBundle'
import { exportDocuments } from './exportDocuments'
import DocReader from '@/components/domain/DocReader.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import AppIcon from '@/components/icons/AppIcon.vue'
const SiteManager = defineAsyncComponent(() => import('./DocsView.vue'))
interface Share {
  id: string
  title: string
  documentCount: number
  createdAt: string
  creator: string
  expiresAt?: string
  source?: { lineId: string; rev: number; objectIds: string[] }
}
const local = useApis()
const { release } = useSiteVersion()
const ds = useDataSource(),
  platform = usePlatform(),
  session = useSession(),
  ui = useUi()
const route = useRoute()
const router = useRouter()
const nav = useApiNavigation()
// 桌面端登录后只保留用户刚刚勾选的分享清单，不改变工作台的在线数据源。
const localSource = () =>
  JSON.stringify([ds.workspaceRoot.value, ds.workspaceActiveCollectionId.value])
const pending = ref(
  ds.isDesktop.value &&
    route.query.share === 'selected' &&
    shareSelection.pending?.source === localSource()
    ? shareSelection.pending
    : undefined,
)
shareSelection.pending = undefined
const team = computed(() => ds.mode.value === 'online' && !pending.value)
const project = computed(() =>
  team.value ? platform.currentProject?.displayName : local.collection.name,
)
const endpoint = computed(
  () => '/v1/projects/' + (team.value ? platform.projectId : 'local') + '/doc-shares',
)
const canPublish = computed(
  () =>
    platform.isOnline && (!team.value || (!!platform.projectId && platform.can('contract.read') && platform.can('docs.publish'))),
)
const canManage = computed(() => team.value && canPublish.value && platform.can('member.manage'))
const canExport = computed(() =>
  team.value ? platform.can('project.export') : session.can('export'),
)
const tab = ref<'select' | 'history' | 'sites'>('select')
const sitePreview = ref(false)
const manageAll = ref(false)
const validDays = ref(0)
const checked = ref(new Set<string>())
const term = ref(''),
  folder = ref(''),
  active = ref(''),
  title = ref('')
const onlySelected = ref(false)
const history = ref<Share[]>([]),
  busy = ref(false),
  error = ref('')
const result = ref<{ id: string; url: string; title: string; range: string[]; version: string; key: string }>()
const preview = ref<HTMLElement>()
const snapshot = computed(() => {
  const source = ds.onlineSnapshot.value
  return team.value && platform.can('contract.read') && source?.projectId === platform.projectId &&
    source.lineId === platform.lineId ? source : null
})
const version = computed(() =>
  team.value ? `${project.value} / ${platform.currentLine?.name || platform.lineId} · ${snapshot.value ? 'r' + snapshot.value.rev : '未载入版本'}` :
    `${project.value} · 本机快照`,
)
const online = computed(() => {
  const objects = snapshot.value ? ds.onlineObjects.value : []
  const requests = projectRequests(objects)
  const operations = new Map(objects.map(o => [o.id, o]))
  for (const item of requests.items) {
    const operation = item.id && operations.get(item.id)
    if (operation) item.docEndpoint = { method: operation.method as HttpMethod, path: operation.path }
  }
  return requests
})
function debug(id: string) {
  if (pending.value || !session.can('run')) return
  if (team.value) {
    if (!openProjectRequest(router, id)) ui.toast('当前协作线已找不到该接口，请刷新后重试')
    return
  }
  nav.openLocal(local.items.findIndex(item => item.id === id))
}
const rows = computed(() => {
  const names = team.value ? online.value.groups : groups
  return (team.value ? online.value : local).items.flatMap((item) => {
    if (!item.id || item.scratch) return []
    if (pending.value && !pending.value.ids.includes(item.id)) return []
    return [
      {
        id: item.id,
        item,
        path: documentationPath(item.docEndpoint?.path ?? item.url),
        folder: [names[item.g], item.folder].filter(Boolean).join(' / ') || '未分组',
      },
    ]
  })
})
const folders = computed(() => Array.from(new Set(rows.value.map((r) => r.folder))))
const selected = computed(() => rows.value.filter((r) => checked.value.has(r.id)))
const visible = computed(() =>
  (onlySelected.value && tab.value === 'select' ? selected.value : rows.value).filter(
    (r) =>
      (!folder.value || r.folder === folder.value || r.folder.startsWith(folder.value + ' / ')) &&
      [r.item.name, r.item.m, r.path, r.folder]
        .join(' ')
        .toLowerCase()
        .includes(term.value.trim().toLowerCase()),
  ),
)
const all = computed(
  () => !!visible.value.length && visible.value.every((r) => checked.value.has(r.id)),
)
const partial = computed(() => !all.value && visible.value.some((r) => checked.value.has(r.id)))
const current = computed(() => visible.value.find((r) => r.id === active.value) ??
  (active.value && active.value === route.query.focus ? undefined : visible.value[0]))
const doc = computed(() => current.value && makeDocumentation(current.value.item))
const context = computed(() =>
  JSON.stringify([
    ds.mode.value,
    team.value,
    platform.user?.userId,
    team.value ? platform.projectId : ds.workspaceRoot.value,
    team.value ? platform.lineId : ds.workspaceActiveCollectionId.value,
  ]),
)
watch(
  context,
  () => {
    checked.value.clear()
    term.value = ''
    active.value = ''
    folder.value = ''
    result.value = undefined
    sitePreview.value = manageAll.value = false
    validDays.value = 0
    error.value = ''
    title.value = (project.value || '项目') + ' · 接口文档'
    onlySelected.value = false
    tab.value = 'select'
    history.value = []
  },
  { immediate: true },
)
watch(
  () => route.query.focus,
  (id) => {
    if (typeof id === 'string') {
      term.value = folder.value = ''
      onlySelected.value = false
      active.value = id
    }
  },
  { immediate: true },
)
function finishPending() {
  pending.value = undefined
  void router.replace(session.canOpen('docs') ? '/docs' : '/projects')
}
function prepareLogin() {
  shareSelection.pending = { source: localSource(), ids: [...checked.value], title: title.value }
}
if (pending.value) {
  checked.value = new Set(pending.value.ids)
  title.value = pending.value.title
}
watch(
  [localSource, () => platform.user?.userId, () => platform.projectId, () => route.query.share],
  () => {
    pending.value = undefined
  },
)
watch(current, () => preview.value?.scrollTo(0, 0))
function toggleAll() {
  const add = !all.value
  for (const r of visible.value)
    if (add) checked.value.add(r.id)
    else checked.value.delete(r.id)
}
const bundle = () => selected.value.map((r) => makeDocumentation(r.item))
const documents = computed(bundle)
const range = computed(() => selected.value.map(r => `${r.item.name} · ${r.item.docEndpoint?.method ?? r.item.m} ${r.path}`))
const digests = computed(() => new Map(ds.onlineObjects.value.map(o => [o.id, o.digest])))
const payload = computed(() => ({
  title: title.value.trim(),
  documents: documents.value,
  validDays: validDays.value || undefined,
  source: snapshot.value ? {
    lineId: snapshot.value.lineId, rev: snapshot.value.rev, objectIds: selected.value.map(r => r.id),
    objectDigests: selected.value.map(r => digests.value.get(r.id)),
  } : undefined,
}))
const selectionKey = computed(() => JSON.stringify([selected.value.map(r => r.id), payload.value]))
const previous = computed(() => result.value && result.value.key !== selectionKey.value)
const sensitive = computed(() => {
  const hints = /authorization|cookie|password|passwd|secret|token|密钥|密码|口令|令牌|bearer\s|api[-_ ]?key|\*{8}/i
  const flagged = documents.value.filter(doc => hints.test(JSON.stringify(doc))).length
  return [
    hints.test(title.value) ? '标题含敏感词' : '',
    flagged ? `${flagged} 个接口含敏感词或遮蔽值` : '',
    documents.value.some(d => /data:image\//.test(d.description)) ? '图片需人工检查' : '',
  ].filter(Boolean).join(' · ') || '未检测到常见敏感词'
})
const lifetime = computed(() => validDays.value ? `${validDays.value} 天后到期` : '长期有效，直至撤销')
const format = ref<DocFormat>('html')
function download() {
  if (!canExport.value || !selected.value.length) return
  const key = context.value
  const selection = selectionKey.value
  const entries = selected.value.map(({ id, item, folder }) => ({
    id, operationId: item.operationId, doc: makeDocumentation(item), directory: folder,
  }))
  exportDocuments(title.value.trim() || '接口文档', entries, format.value,
    () => canExport.value && context.value === key && selectionKey.value === selection)
}
const base = computed(() => {
  const origin =
    import.meta.env.VITE_PUBLIC_WEB_URL ||
    (/^https?:$/.test(location.protocol) ? location.origin : getApiBase().replace(/\/api\/?$/, ''))
  return origin.replace(/\/+$/, '')
})
const localhost = computed(() => /^https?:\/\/(?:localhost|127\.|\[::1\])/.test(base.value))
function checkShare(documents: ReturnType<typeof bundle>) {
  for (const doc of documents) {
    const label = '「' + doc.name + '」'
    if (!doc.name.trim() || doc.name.length > 256) return '接口名称不能为空或超过 256 个字符，请检查 ' + doc.path
    if (doc.description.length > 524288) return label + '的说明超过 524288 个字符，请缩小图片或缩短说明。'
    if (doc.path.length > 2048 || doc.path.startsWith('//')) return label + '的路径无效或超过 2048 个字符。'
    if (doc.sections.length > 32) return label + '的参数与响应分区超过 32 个。'
    for (const section of doc.sections) {
      const part = label + '的「' + section.title + '」'
      if ((section.description?.length ?? 0) > 16384) return part + '说明超过 16384 个字符。'
      if (section.fields.length > 2000) return part + '超过 2000 个字段。'
      for (const [index, field] of section.fields.entries()) {
        if (!field.name.trim() || field.name.length > 256) return part + '第 ' + (index + 1) + ' 个字段的名称为空或超过 256 个字符。'
        if (field.description.length > 16384) return part + '中字段「' + field.name + '」的说明超过 16384 个字符。'
      }
    }
  }
  return ''
}
function shareError(e: unknown, documents: ReturnType<typeof bundle>) {
  if (!(e instanceof ApiError)) return '无法读取分享结果，请刷新「我的分享」确认链接状态。'
  if (e.timeout || e.status === 504) return '请求超时，请先在「我的分享」确认链接状态。'
  if (e.network || e.status === 502 || e.status === 503)
    return '无法连接分享服务，请检查平台连接后重试。'
  if (e.status === 401) return '登录已过期，请重新登录后分享。'
  if (e.status === 403) return '当前账号没有分享权限。'
  if (e.code === 'PROJECT_ARCHIVED') return '项目已归档，请恢复项目后再分享。'
  if (e.status === 404 && e.method === 'DELETE') return '分享记录已失效，请刷新列表。'
  if (e.status === 404 || e.status === 405)
    return '找不到分享入口，请确认项目仍可访问，并检查服务端是否已更新。'
  if (e.status === 413) return '文档过大，请分批分享。'
  if (e.status === 400 || e.status === 422) {
    const field = e.errors[0]?.field ?? ''
    if (field.startsWith('source')) return '接口来源或版本已变化，请刷新当前协作线后重新选择。'
    const match = /^documents\[(\d+)\]/.exec(field)
    const doc = match && documents[Number(match[1])]
    const subject = doc ? '「' + doc.name + '」' : '文档'
    if (field.endsWith('.path')) return subject + '的接口路径无效，请在编辑页检查路径。'
    if (field.endsWith('.example')) return subject + '的字段示例过长，请缩短后重试。'
    if (!doc && documents.some(d => d.description.length > 16384))
      return '分享服务未能读取长说明，请确认后端已更新并重启。'
    if (field.endsWith('.description')) return subject + '的说明过长，请缩短文字或压缩图片。'
    if (field.endsWith('.name')) return subject + '的名称为空或过长，请检查接口和字段名称。'
    return subject + '的格式无法读取，请检查接口定义或联系管理员。'
  }
  return '服务端未能完成分享操作，请在「我的分享」确认结果后重试。'
}
async function action(fn: () => Promise<void>, documents: ReturnType<typeof bundle> = []) {
  if (!canPublish.value || busy.value) return
  error.value = ''
  busy.value = true
  const key = context.value
  try {
    await fn()
  } catch (e) {
    if (context.value !== key) return
    error.value = shareError(e, documents)
  } finally {
    busy.value = false
  }
}
function publish() {
  if (!selected.value.length || !title.value.trim() || !canPublish.value) return
  if (team.value && !snapshot.value) return
  if (!/^https?:\/\//.test(base.value)) return ui.toast('请先配置文档站点地址')
  if (
    !window.confirm(
      [`生成「${payload.value.title}」的只读快照？`, version.value,
        `持有链接的人均可匿名查看这 ${selected.value.length} 个接口。${lifetime.value}。`,
        ...range.value.slice(0, 5), range.value.length > 5 ? '完整清单见页面分享范围。' : '',
        '敏感信息检查 · ' + sensitive.value, '请确认标题、路径、说明、图片和示例可以公开。',
      ].filter(Boolean).join('\n'),
    )
  )
    return
  const saved = payload.value
  const identity = { key: selectionKey.value, version: version.value, title: saved.title, range: range.value }
  error.value = checkShare(saved.documents)
  if (error.value) return
  if (
    saved.documents.length > 1000 ||
    new Blob([JSON.stringify(saved)]).size > 16 * 1024 * 1024
  )
    return ui.toast('最多分享 1000 个接口、16 MB，请分批分享')
  const key = context.value
  void action(async () => {
    const created = await http.post<{ id: string; token: string }>(endpoint.value, saved)
    if (key !== context.value || !canPublish.value) return
    if (!/^[\w-]{43}$/.test(created?.token)) throw Error()
    result.value = { ...identity, id: created.id, url: base.value + '/share#' + created.token }
  }, saved.documents)
}
async function copy() {
  if (!result.value || !canPublish.value) return
  try {
    await navigator.clipboard.writeText(result.value.url)
    ui.toast('已复制只读链接')
  } catch {
    ui.toast('请选中链接并手动复制')
  }
}
function showHistory(allShares = false) {
  if (allShares && !canManage.value) return
  manageAll.value = allShares
  tab.value = 'history'
  history.value = []
  const key = context.value
  void action(async () => {
    const result = await http.get<Share[]>(endpoint.value + (allShares ? '?all=true' : ''))
    if (!Array.isArray(result)) throw Error()
    if (context.value === key) history.value = result
  })
}
function revoke(s: Share) {
  if (!window.confirm('撤销「' + s.title + '」？原链接将无法再打开。')) return
  const key = context.value
  void action(async () => {
    await http.delete(endpoint.value + '/' + s.id + (manageAll.value ? '?all=true' : ''))
    if (key !== context.value) return
    if (result.value?.id === s.id) result.value = undefined
    history.value = history.value.filter((r) => r.id !== s.id)
  })
}
watch([canPublish, canManage], ([publish, manage]) => {
  if (!publish || (manageAll.value && !manage)) {
    result.value = undefined
    history.value = []
    manageAll.value = false
    if (tab.value === 'history') tab.value = 'select'
  }
})
</script>
<template>
  <div class="manager" :class="{ site: tab === 'sites' && !sitePreview }">
    <header class="bar">
      <h1>文档管理</h1>
      <button
        :class="{ chosen: tab === 'select' }"
        @click="
          () => {
            tab = 'select'
            error = ''
          }
        "
      >
        选择接口
      </button>
      <button
        v-if="canPublish"
        :disabled="busy"
        :class="{ chosen: tab === 'history' && !manageAll }"
        @click="showHistory()"
      >
        我的分享
      </button>
      <button v-if="canManage" :disabled="busy" :class="{ chosen: tab === 'history' && manageAll }"
        @click="showHistory(true)">项目分享</button>
      <button
        v-if="!pending"
        class="siteButton"
        :class="{ chosen: tab === 'sites' }"
        @click="
          () => {
            tab = 'sites'
            sitePreview = false
            error = ''
          }
        "
      >
        站点与发布
      </button>
    </header>
    <div v-if="pending" class="bar">
      <span>待分享的本机文档 · {{ project }}</span>
      <button class="link" :disabled="busy" @click="finishPending">返回在线项目</button>
    </div>
    <p v-if="error" role="alert" class="warning">{{ error }}</p>
    <div v-if="tab === 'sites' && team" class="member">
      <div class="bar">
        <h2>成员站</h2>
        <button class="btn" :class="{primary: !sitePreview}" @click="sitePreview = false">发布记录</button>
        <button class="btn" :class="{primary: sitePreview}" @click="sitePreview = true">待发布预览</button>
        <span class="grow"></span>
        <span v-if="release">成员站在用 r{{ release.rev }} · {{ platform.lines.find(l => l.lineId === release?.lineId)?.name || release.lineId }}</span>
        <span v-else>成员站尚未核对</span>
        <span v-if="platform.currentLine">协作线最新 r{{ platform.currentLine.rev }}</span>
      </div>
      <p class="sub">{{ version }} · 发布整条协作线，仅授权成员可读，与对外快照的勾选范围无关。</p>
      <ReleaseComparison v-if="!sitePreview" />
      <SitePublishPanel v-show="!sitePreview" />
    </div>
    <template v-if="tab === 'select' || (tab === 'sites' && team && sitePreview)">
      <template v-if="tab === 'select'">
      <div class="actions">
        <input
          class="field"
          aria-label="文档标题"
          v-model="title"
          maxlength="200"
          placeholder="文档标题"
        />
        <span
          >已选 <b>{{ selected.length }}</b> / {{ rows.length }}</span
        >
        <button
          class="link"
          :disabled="!selected.length"
          @click="
            () => {
              checked.clear()
              onlySelected = false
            }
          "
        >
          清空
        </button>
        <span class="grow"></span>
        <select v-if="canExport" v-model="format" aria-label="导出文档格式" class="field" style="width:auto">
          <option value="html">HTML</option><option value="md">Markdown</option>
          <option value="json">OpenAPI JSON</option><option value="yaml">OpenAPI YAML</option>
        </select>
        <button v-if="canExport" class="btn" :disabled="!selected.length" @click="download">
          <AppIcon name="download" :size="14" />导出 {{ ({html:"HTML",md:"Markdown",json:"JSON",yaml:"YAML"})[format] }}
        </button>
        <button
          v-if="canPublish"
          class="btn primary"
          :disabled="busy || !selected.length || !title.trim()"
          @click="publish"
        >
          {{ busy ? '正在生成…' : '生成只读链接' }}
        </button>
        <RouterLink
          v-else-if="!platform.isOnline && selected.length"
          class="link"
          :to="{ path: '/login', query: { redirect: '/docs?share=selected' } }"
          @click="prepareLogin"
          >登录后分享</RouterLink
        >
        <small v-else>{{
          platform.isOnline ? '当前账号没有发布权限' : '勾选接口后可登录分享'
        }}</small>
      </div>
      <div v-if="canPublish && selected.length" class="shareCheck">
        <div class="bar">
          <b>对外快照</b><span>{{ version }}</span>
          <span>持有链接即可匿名查看</span>
          <select v-model="validDays" class="field" aria-label="分享有效期">
            <option :value="0">长期有效，直至撤销</option>
            <option :value="7">7 天后到期</option>
            <option :value="30">30 天后到期</option>
          </select>
        </div>
        <details>
          <summary>分享范围 · {{ title.trim() || '请填写标题' }} · {{ selected.length }} 个接口 · {{ range[0] }}{{ selected.length > 1 ? ' 等' : '' }}</summary>
          <ol><li v-for="(row, i) in selected" :key="row.id">{{ range[i] }} · {{ row.id }}</li></ol>
        </details>
        <small>敏感信息检查 · {{ sensitive }}。已过滤调试值和请求头示例，请复核标题、说明、图片及示例。</small>
      </div>
      <div class="shareResult" v-if="result && canPublish">
        <div class="bar">
          <b>{{ previous ? '上一份分享 · 链接未更新' : '已生成只读链接' }}</b
          ><input
            readonly
            :aria-label="previous ? '上一份分享链接' : '只读链接'"
            class="field"
            :value="result.url"
            @focus="($event.target as HTMLInputElement).select()"
          />
          <button class="btn" @click="copy">{{ previous ? '复制上一份链接' : '复制链接' }}</button
          ><button class="link" @click="result = undefined">关闭</button>
        </div>
        <details>
          <summary>{{ result.title }} · {{ result.version }} · {{ result.range.length }} 个接口 · {{ result.range[0] }}</summary>
          <ol><li v-for="(row, i) in result.range" :key="i">{{ row }}</li></ol>
        </details>
        <small
          >请现在复制，关闭后只能在「我的分享」中撤销。{{
            localhost ? '当前为本机地址，其他设备访问需要可达的工作台网址。' : ''
          }}</small
        >
      </div>
      </template>
      <div class="split">
        <aside>
          <div class="controls">
            <select class="field" aria-label="按目录选择" v-model="folder">
              <option value="">全部目录</option>
              <option v-for="f in folders" :key="f">{{ f }}</option>
            </select>
            <input
              class="field"
              v-model="term"
              placeholder="搜索名称、路径或目录"
              aria-label="搜索待分享接口"
            />
            <div v-if="tab === 'select'" class="bar">
              <label
                ><input
                  type="checkbox"
                  :checked="all"
                  :indeterminate="partial"
                  :disabled="!visible.length"
                  @change="toggleAll"
                />全选当前结果 ({{ visible.length }})</label
              >
              <button class="link" @click="onlySelected = !onlySelected">
                {{ onlySelected ? '查看全部' : '只看已选' }}
              </button>
            </div>
          </div>
          <div class="items">
            <div v-for="r in visible" :key="r.id" class="pick" :class="{ active: r === current }">
              <input
                v-if="tab === 'select'"
                type="checkbox"
                :aria-label="'选择 ' + r.item.name"
                v-model="checked"
                :value="r.id"
              />
              <button @click="active = r.id">
                <span class="bar"
                  ><MethodBadge :m="r.item.docEndpoint?.method ?? r.item.m" /><span class="cut">{{
                    r.item.name
                  }}</span></span
                ><small class="cut" :title="r.folder + ' · ' + r.path"
                  >{{ r.folder }} · {{ r.path }}</small
                >
              </button>
            </div>
            <div class="empty" v-if="!visible.length">
              {{ team && ds.onlineError.value || (ds.onlineLoading.value && team ? '正在加载接口…' : '没有匹配的接口') }}
            </div>
          </div>
        </aside>
        <section class="preview" ref="preview">
          <div class="caption" v-if="current">
            <b>{{ tab === 'select' ? '对外预览' : '待发布接口' }} · {{ version }}</b>
            <span v-if="tab === 'select'">{{ checked.has(current.id) ? '已选入文档' : '仅预览，尚未选入' }}</span>
            <button v-if="!pending && session.can('run')" class="link"
              @click="debug(current.id)">去调试</button>
          </div>
          <DocReader v-if="doc" :doc="doc" />
          <div v-else class="empty">{{ active && active === route.query.focus ? '在当前范围找不到指定接口' : '选择接口查看文档' }}</div>
        </section>
      </div>
    </template>
    <section v-else-if="tab === 'history'" class="history">
      <p>{{ manageAll ? '项目管理员可撤销本项目内所有人的分享。' : '这里只列出你创建的分享。' }}
        每条链接仅包含生成时选中的文档。撤销后无法再次打开。
        <template v-if="team">项目归档或创建者的发布、读取权限收回时暂停访问。恢复后，未到期且未撤销的链接重新可读。</template>
      </p>
      <div v-for="s in history" :key="s.id" class="entry bar">
        <div class="grow">
          <h3>{{ s.title }}</h3>
          <small>{{ s.documentCount }} 个接口 · {{ s.creator }} · {{ new Date(s.createdAt).toLocaleString() }} ·
            {{ s.expiresAt ? new Date(s.expiresAt).toLocaleString() + ' 到期' : '长期有效' }}</small>
          <details v-if="s.source">
            <summary>{{ platform.lines.find(l => l.lineId === s.source?.lineId)?.name || s.source.lineId }} · r{{ s.source.rev }}</summary>
            <ol><li v-for="id in s.source.objectIds" :key="id">{{ id }}</li></ol>
          </details>
          <small v-else>{{ team ? ' · 旧快照，未记录版本' : ' · 本机快照' }}</small>
        </div>
        <button class="btn" :disabled="busy" @click="revoke(s)">撤销分享</button>
      </div>
      <div v-if="!error && !history.length" class="empty">
        {{ busy ? '正在加载…' : '还没有分享记录' }}
      </div>
    </section>
    <SiteManager v-else-if="!team" />
  </div>
</template>
<style scoped>
.manager {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 540px;
  background: var(--bg);
  color: var(--text);
  border: 1px solid var(--line);
  border-radius: 12px;
  overflow: hidden;
}
.manager.site {
  overflow: auto;
}
.member, .shareCheck {
  padding: 12px 24px;
  border-bottom: 1px solid var(--line);
}
.member h2 { font-size: 16px; margin: 0; }
.member > .bar, .shareCheck .bar, .caption { flex-wrap: wrap; }
.shareCheck .field { width: auto; }
.member .sub, .shareCheck, details { font-size: 13px; }
details { overflow-wrap: anywhere; margin-top: 5px; }
summary { cursor: pointer; }
ol { max-height: 130px; overflow: auto; }
.shareCheck, .shareResult { max-height: 24vh; overflow: auto; }
.bar,
.actions,
.pick,
.caption,
label {
  display: flex;
  align-items: center;
  gap: 12px;
}
header,
.actions,
.warning,
.shareResult {
  padding: 14px 24px;
  border-bottom: 1px solid var(--line);
  flex-wrap: wrap;
}
header.bar {
  gap: 22px;
  padding-block: 0;
}
header button {
  color: var(--muted);
  height: 60px;
  border-bottom: 2px solid transparent;
}
header .chosen {
  color: var(--accent);
  border-color: currentColor;
  font-weight: 650;
}
h1 {
  font-size: 19px;
  margin: 0 8px 0 0;
}
.siteButton {
  margin-left: auto;
}
.actions .field {
  width: min(300px, 100%);
}
.shareResult,
.active {
  background: var(--light);
}
.shareResult input {
  flex: 1;
  min-width: 65px;
}
.shareResult small {
  display: block;
  margin-top: 6px;
}
.warning {
  color: var(--orange);
}
.split {
  display: grid;
  grid-template-columns: clamp(300px, 28vw, 405px) minmax(0, 1fr);
  flex: 1;
  min-height: 0;
}
aside {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border-right: 1px solid var(--line);
}
.controls {
  padding: 14px;
  display: grid;
  gap: 10px;
  border-bottom: 1px solid var(--line);
}
.controls .bar,
.caption {
  justify-content: space-between;
  font-size: 12px;
}
input[type='checkbox'] {
  flex: none;
  height: 15px;
  width: 15px;
  accent-color: var(--accent);
  cursor: pointer;
}
.manager input[type='checkbox']:is(:checked, :indeterminate) {
  background-color: var(--accent);
  border-color: var(--accent);
}
.manager .actions {
  margin: 0;
}
.items,
.preview,
.history {
  overflow: auto;
}
.items {
  padding: 6px;
}
.pick {
  border-radius: 7px;
  padding: 0 9px;
}
.pick:hover {
  background: var(--soft);
}
.pick button {
  display: block;
  flex: 1;
  min-width: 0;
  text-align: left;
  padding: 10px 0;
  color: var(--ink);
  font-weight: 550;
}
small {
  font-size: 12px;
  color: var(--muted);
  font-weight: 400;
}
.pick small {
  display: block;
  margin-top: 5px;
}
.preview,
.history {
  padding: 20px clamp(18px, 2.2vw, 42px);
}
.caption {
  color: var(--muted);
  margin-bottom: 20px;
}
b,
.caption b {
  color: var(--accent);
}
.entry {
  padding: 18px 0;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.entry h3 {
  margin: 0 0 5px;
}
@media (max-width: 800px) {
  .manager {
    min-height: 700px;
    flex: none;
  }
  .split {
    grid-template-columns: 1fr;
    grid-template-rows: 315px auto;
  }
  aside {
    border: 0;
    border-bottom: 1px solid var(--line);
  }
  .actions,
  header.bar {
    padding: 10px 12px;
    gap: 10px;
    font-size: 12px;
  }
  header button {
    height: 35px;
  }
  h1 {
    font-size: 16px;
  }
  .preview {
    overflow: visible;
  }
}
</style>
