<script setup lang="ts">
import { pendingNames } from '../models/sourcePlan'
import { bindSchema, responseCheck } from '../models/projectBindings'
import { generateSample } from '@/utils/endpointChecks'
import { dependencies } from '../models/references'
import { onlineActions, writing } from '@/composables/onlineActions'
/**
 * 接口调试台（原型 desktopRender() + request() + response() 的 1:1 移植，L311-603）
 * 结构：.tabstrip 多标签 → section.req（标题区 / UrlBar / 执行位置 / 请求页签 / 请求面板）→ section#response。
 * 发送走真实执行引擎（@/exec，store.send 分发）；本组件负责渲染与交互转接：
 * 执行位置选择（docs/02 §1 显式选择）、失败阶段卡、MCP tools/list、A2A Agent Card 拉取。
 * 阅读态（无 run 权限）由壳层改挂文档阅读视图（原型 useReader() 语义），不在本组件处理。
 */
import { computed, provide, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ApiOverview from './ApiOverview.vue'
import AssistantPanel from './AssistantPanel.vue'
import { debugAddress } from '@/utils/debugAddress'
import LeaveDraftDialog from '@/components/domain/LeaveDraftDialog.vue'
import ApiDocumentation from './ApiDocumentation.vue'
import ApiChecks from './ApiChecks.vue'
import { useEndpointActions } from '@/composables/useEndpointActions'
import { useApiNavigation } from '@/composables/useApiNavigation'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import UrlBar from '@/components/domain/UrlBar.vue'
import WorkbenchTabs from '@/components/domain/WorkbenchTabs.vue'
import RecentRequests from '@/components/domain/RecentRequests.vue'
import { useProject } from '@/stores/project'
import SendButton from '@/components/domain/SendButton.vue'
import ParamTable from '@/components/domain/ParamTable.vue'
import EditorField from '@/components/domain/EditorField.vue'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import StreamViewer from '@/components/domain/StreamViewer.vue'
import TimingChart from '@/components/domain/TimingChart.vue'
import CodeEditor from '@/components/domain/LazyCodeEditor.vue'
import DropdownMenu from '@/components/domain/DropdownMenu.vue'
import AuthConfigFields from '@/components/domain/AuthConfigFields.vue'
/* P0·02 / P1·05 / P1·08：数据层标签与分组工具（stores/apis.ts 只读调用，不修改数据层） */
import {
  useApis, useOnlineApis,
  assertGroupLabel,
  exampleSourceLabel,
  execModeLabel,
  inferRuleGroup,
  operatorLabel,
  ruleTypeLabel,
  type AssertRuleWithExt,
  type DryRunAssertionOutcome,
} from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { useSiteVersion } from '@/composables/useSiteVersion'
import { usePlatform } from '@/stores/platform'
import { useModels } from '@/stores/models'
import { useSession } from '@/stores/session'
import BaseUrlDialog from '@/views/envs/BaseUrlDialog.vue'
import { useWorkspace } from '@/stores/workspace'
import { useUi } from '@/stores/ui'
import { displayName, specialTabs, tools, type AuthConfig, type BodyType } from '@/mocks/apis'
import { fileKey, readFileBase64, setCachedFile } from '@/storage/filecache'
import type { ResolveResult } from '@/vars/resolve'
import { maskText } from '@/vars/mask'
import {
  parseGraphqlSchema,
  searchSchema,
  validateGqlQuery,
  type GqlSchema,
  type SchemaHit,
} from '@/utils/graphqlSchema'
import { openNewMenu } from '@/composables/useNewMenu'
import { EXEC_MODE_LABEL, execModeSupport, availableExecModes, type ExecMode } from '@/exec'
import { PHASE_ADVICE, type ExecPhase } from '@/exec/types'
import { parseJsonLoose, splitJsonParts, type JsonTextPart } from '@/utils/json'

import { useDefinitionDrafts } from '@/stores/definitionDrafts'
import DebugDivider from './DebugDivider.vue'
import { useMediaQuery } from '@vueuse/core'
import { onlineEditor } from '@/composables/useOnlineWorkbench'
const { canExportMarkdown, exportMarkdown } = useEndpointActions()
const { mode, openDetail, showList } = useApiNavigation()
const detailTabs = [['doc','文档'],['edit','编辑'],['debug','调试'],['cases','测试用例'],['mock','Mock']] as const
const team = useDataSource().mode.value === 'online'
provide(onlineEditor, team)
const apis = team ? useOnlineApis() : useApis()
const drafts = useDefinitionDrafts()
function closeDetail(index: number) {
  const id = apis.items[index]?.id
  if (!id) return
  const close = () => {
    const i = apis.items.findIndex(item => item.id === id)
    if (i < 0) return
    if (!team && apis.items[i]?.scratch) {
      const scope = drafts.scope
      ui.openModal({
        title:'快捷请求尚未保存', component:LeaveDraftDialog,
        props:{scratch:true, count:1, action:'关闭',
          onChoose:(choice:'edit'|'keep'|'discard')=>{
            ui.closeModal()
            if (drafts.scope !== scope || apis.items[i]?.id !== id) return
            if (choice === 'keep') return showList()
            if (choice === 'edit') return openDetail(i, 'debug')
            apis.discardScratch(id)
            if (!apis.items.length) showList()
          },
        },
      })
    } else if (apis.opened.length === 1) showList()
    else apis.closeTab(i)
  }
  drafts.guard(drafts.entries.has(drafts.key(id)) ? [id] : [], '关闭', close,
    () => openDetail(apis.items.findIndex(item => item.id === id), 'edit'))
}
const project = useProject()
const workspace = useWorkspace()
const saveDetails = ref(false)
const historyVisible = ref(false)
const showExecution = ref(false)
const requestHistory = ref<HTMLDialogElement>()
function showHistory() {
  historyVisible.value = true
  requestHistory.value?.showModal()
}
async function copyName() {
  try {
    await navigator.clipboard.writeText(x.value.name)
    ui.toast('已复制接口全名')
  } catch { ui.toast('无法访问剪贴板，请选中全名复制') }
}
const showSample = ref(false)
watch(() => apis.item().id, () => { showSample.value = false })
const dataSource = useDataSource()
const assistant = ref<InstanceType<typeof AssistantPanel>>()
const platform = usePlatform()
const { siteStatus } = useSiteVersion()
const localModels = team ? undefined : useModels()
const models = computed(() => localModels?.models ??
  dataSource.onlineObjects.value.filter(o => o.kind === 'schema'))
const session = useSession()
const ui = useUi()
/** 开发代理仅在 Vite dev / preview server 可用（构建产物无此中间件） */
const dev = import.meta.env.DEV

const emit = defineEmits<{
  'toggle-side': []
  read: []
  go: [target: string]
}>()

const x = computed(() => apis.item())
const cfg = computed(() => apis.cfg())
const isSpecial = computed(() => !!specialTabs[x.value.m])

/** 权限快捷量（原型 can('design') / can('run')） */
const designer = computed(() => session.can('design'))
const runner = computed(() => session.can('run'))

/** MCP 当前页签的工具列表：Tools 页签优先真实发现结果，未发现或其余页签回退内置工具名（原型 tools[reqTab]） */
const mcpTools = computed(() =>
  apis.reqTab === 0 && apis.mcpDiscovered ? apis.mcpDiscovered : (tools[apis.reqTab] ?? []),
)

/** MCP 发现徽标文本 */
const mcpBadge = computed(() =>
  apis.discovering
    ? '发现中…'
    : apis.mcpDiscovered
      ? '已发现 ' + apis.mcpDiscovered.length + ' 项'
      : '未发现 · 点刷新',
)

/** 执行失败（网络层，非 4xx/5xx）：正文区显示阶段错误卡；响应头/断言页签仍可查看 */
const hasFailure = computed(() => !!apis.liveRow && !apis.liveRow.ok && !!apis.liveError)
/** D06：按失败阶段给出针对性建议（无阶段信息时退回通用建议） */
const failAdvice = computed(() => {
  const p = apis.liveRow?.errorPhase as ExecPhase | undefined
  return p ? PHASE_ADVICE[p] ?? '' : '目标允许跨域后重试；或切到"模拟执行"验证流程。'
})

/** 存为示例只在真实响应可用（未发送 / 示例预览 / 无 HTTP 状态的网络失败禁用，A09） */
const canSaveExample = computed(
  () =>
    !!apis.liveRow &&
    !apis.liveRow.fromExample &&
    !!apis.liveRow.status &&
    apis.liveRow.status > 0,
)
/* P1·08：模拟响应判定（存示例弹层预览 / 按钮提示用） */
const liveSimulated = computed(() => {
  const l = apis.liveRow
  if (!l) return false
  return l.sim === true || l.execMode === 'sim'
})
/* P1·08：模拟响应可用时提示将标记为模拟生成 */
const saveExampleTitle = computed(() => {
  if (!canSaveExample.value) return '需先发送请求并收到 HTTP 响应，才能存为示例'
  return liveSimulated.value
    ? '把本次模拟响应保存为示例（将标记为模拟生成）'
    : '把最近一次真实响应保存为示例'
})

/* P0·02：断言结论与传输状态并列（第二个结论）；耗时徽章提示带执行方式中文 */
const elapsedTitle = computed(() => {
  const m = apis.liveRow?.execMode as ExecMode | undefined
  return m ? `显示或隐藏耗时分析 · 执行方式：${execModeLabel(m)}` : '显示或隐藏耗时分析'
})
/* P0·02：assert-fail 时的失败摘要（正文区上方固定显示，点击切回正文页签） */
const assertFailLines = computed(() =>
  apis.assertKind === 'assert-fail' ? apis.assertStats.failed : [],
)
/** 断言来源中文（P0·02：仅显示层，rule/script/pre → 规则/脚本/前置） */
function assertSourceLabel(s: string): string {
  return s === 'script' ? '脚本' : s === 'pre' ? '前置' : '规则'
}

/* P1·08：存为示例内联弹层（名称 / 设为默认 / 来源与状态预览） */
const showSaveExample = ref(false)
const exampleNameInput = ref('')
const exampleAsDefault = ref(false)
function openSaveExample(): void {
  if (!canSaveExample.value) return
  exampleNameInput.value = ''
  exampleAsDefault.value = false
  showSaveExample.value = true
}
function confirmSaveExample(): void {
  apis.markSaved({ name: exampleNameInput.value, isDefault: exampleAsDefault.value })
  showSaveExample.value = false
}
/* P1·08：弹层「来源与状态预览」行（来源 / 状态码 / 当前环境 / 采集时间） */
const saveExamplePreview = computed(() => {
  const l = apis.liveRow
  if (!l) return null
  return {
    source: exampleSourceLabel(liveSimulated.value ? 'simulated' : 'real'),
    status: l.status,
    envName: l.envName || '未记录',
    at: new Date().toLocaleString(),
  }
})

/* P1·05：断言规则按 basic / business 分组渲染（旧数据按形态推断；组间可折叠） */
interface RuleEntry {
  r: AssertRuleWithExt
  i: number
}
const basicOpen = ref(true)
const bizOpen = ref(true)
const ruleGroups = computed<{ basic: RuleEntry[]; business: RuleEntry[] }>(() => {
  const list = (x.value.assertRules ?? []) as AssertRuleWithExt[]
  const out: { basic: RuleEntry[]; business: RuleEntry[] } = { basic: [], business: [] }
  for (const [i, r] of list.entries())
    (inferRuleGroup(r) === 'basic' ? out.basic : out.business).push({ r, i })
  return out
})
/* P1·05：业务断言组 + 直接新增一条业务规则（jsonPath exists 形态） */
function addBusinessRule(): void {
  apis.addAssertRule({ type: 'jsonPath', expr: '', op: 'exists', expected: '', group: 'business' } as Partial<AssertRuleWithExt>)
}
/* P1·05：断言结果同样按分组显示（脚本 / 前置断言并入业务断言组） */
const assertResultGroups = computed(() => {
  const list = apis.assertionDetails
  return {
    basic: list.filter((a) => a.source !== 'script' && a.source !== 'pre' && a.group === 'basic'),
    business: list.filter(
      (a) => a.source === 'script' || a.source === 'pre' || a.group !== 'basic',
    ),
  }
})
/* P1·05：仅用当前响应试算（dryRunAssertions 纯计算，不发送 / 不写历史 / 不改 liveRow） */
const trials = new WeakMap<object, DryRunAssertionOutcome>()
const dryRunResult = ref<DryRunAssertionOutcome | null>(null)
watch(() => apis.liveRow, row => {
  dryRunResult.value = row ? trials.get(row) ?? null : null
})
function onDryRun(): void {
  dryRunResult.value = apis.dryRunAssertions()
  if (apis.liveRow) trials.set(apis.liveRow, dryRunResult.value)
}
function dismissTrial() {
  dryRunResult.value = null
  if (apis.liveRow) trials.delete(apis.liveRow)
}

/** 未发送时响应区展示内置示例数据，须明确标注来源（A08） */
const showSampleNotice = computed(() => !apis.liveRow && !apis.loading)

/** 切到 A2A"Agent Card"页签时自动真实拉取（已拉取过则复用） */
watch(
  [() => x.value.m, () => apis.reqTab],
  ([m, tab]) => {
    if (m === 'A2A' && tab === 1) apis.fetchCard()
  },
  { immediate: true },
)

/** 认证方式选项（继承集合 + 全部支持的认证类型） */
const authOptions = [
  '继承集合',
  '无需认证',
  'Bearer Token',
  'Basic Auth',
  'API Key',
  'JWT Bearer',
  'OAuth 2.0',
  'Digest Auth',
]

/** 当前认证方式与结构化配置 */
const authType = computed(() => (x.value.auth || '无需认证') as string)
const authCfg = computed(() => x.value.authConfig ?? {})

/** 请求体类型选项（对齐 Bruno） */
const bodyTypes: { value: BodyType; label: string }[] = [
  { value: 'none', label: '无' },
  { value: 'json', label: 'JSON' },
  { value: 'text', label: 'Text' },
  { value: 'xml', label: 'XML' },
  { value: 'form-urlencoded', label: 'x-www-form-urlencoded' },
  { value: 'multipart', label: 'multipart/form-data' },
  { value: 'binary', label: 'Binary（文件）' },
  { value: 'graphql', label: 'GraphQL' },
]
const bodyType = computed<BodyType>(() => x.value.bodyType ?? 'json')

/* P0·02：规则类型 / 运算符选项统一走数据层中文标签（ruleTypeLabel / operatorLabel），存储值不变 */
const ruleTypes = (
  [
    'status',
    'statusText',
    'time',
    'header',
    'jsonPath',
    'bodyContains',
    'bodyRegex',
  ] as const
).map((v) => ({ value: v, label: ruleTypeLabel(v) }))
const ruleOps = (
  [
    'eq',
    'neq',
    'lt',
    'gt',
    'contains',
    'notContains',
    'matches',
    'exists',
    'notExists',
  ] as const
).map((v) => ({ value: v, label: operatorLabel(v) }))

/** 请求体文件字段选择：捕获接口 ID 与行稳定 fieldId，异步读取完成后只写回原接口原行 */
function onPickBodyFile(e: Event, i: number): void {
  const inp = e.target as HTMLInputElement
  const file = inp.files?.[0]
  if (!file) return
  const target = x.value
  const itemId = target.id ?? 'item'
  const row = target.bodyFields?.[i]
  const fieldId = row?.[5] ?? ''
  const fieldName = row?.[0] || 'file'
  void readFileBase64(file)
    .then((b64) => {
      // 文件缓存按接口 ID + 行 fieldId 隔离；读取途中切换标签也不会写错接口
      setCachedFile(fileKey(itemId, fieldId || fieldName), {
        name: file.name,
        mime: file.type || 'application/octet-stream',
        base64: b64,
        size: file.size,
      })
      if (!apis.items.includes(target)) return
      if (row && target.bodyFields?.includes(row)) {
        ;(row as unknown as string[])[1] = 'file:' + file.name
        target.dirty = true
      } else if ((target.bodyType ?? 'json') === 'binary' && target.bodyFields?.[0]) {
        const r = target.bodyFields[0]
        ;(r as unknown as string[])[1] = 'file:' + file.name
        target.dirty = true
      }
    })
    .catch(() => undefined)
  inp.value = ''
}

/** 是否明示显示 URL 中的 secret 原值（默认掩码） */
const revealSecrets = ref(false)
const secretValues = computed(() => apis.secretValuesAt(apis.current))

/** 未解析原因中文标签 */
function reasonLabel(r?: string): string {
  if (r === 'cycle') return '循环引用'
  if (r === 'depth') return '超过嵌套上限'
  return '未定义'
}

interface FieldIssue {
  field: string
  raw: string
  name: string
  reason?: string
  chain?: string[]
}

/** 发送前变量检查：URL、启用参数、认证、请求头、正文（含表单 / GraphQL）与地址解析预览 */
const resolvePreview = computed(() => {
  const cur = x.value
  const issues: FieldIssue[] = []
  const used: { name: string; value: string; source: string; secret: boolean }[] = []
  const seen = new Set<string>()
  const hasVar = (s: unknown): boolean => typeof s === 'string' && s.includes('{{')
  const collect = (field: string, raw: string): ResolveResult => {
    const r = apis.resolveDetail(String(raw ?? ''))
    used.push(...r.used)
    for (const u of r.unresolved) {
      const sig = field + '|' + u.raw + '|' + (u.reason ?? '') + '|' + (u.chain?.join('>') ?? '')
      if (seen.has(sig)) continue
      seen.add(sig)
      issues.push({
        field,
        raw: u.raw,
        name: u.name,
        reason: u.reason,
        chain: u.chain,
      })
    }
    return r
  }
  collect('URL', cur.url || '')
  // 启用的参数（Path / Query / Cookie）
  for (const [k, v, at, , off] of cur.params) {
    if (off || !k) continue
    if (hasVar(k)) collect(`参数名（${at}）`, k)
    if (hasVar(v)) collect(`参数（${at}）${k}`, v)
  }
  // 请求头
  for (const [k, v, , , off] of cur.headers) {
    if (off || !k) continue
    if (hasVar(k)) collect('请求头名', k)
    if (hasVar(v)) collect(`请求头 ${k}`, v)
  }
  // 认证（生效配置，已含目录 / 集合继承解析）
  const effAuth = apis.effectiveAuthAt(apis.current)
  if (effAuth.type === 'Bearer Token') {
    if (hasVar(effAuth.token)) collect('认证 Bearer Token', effAuth.token)
  } else if (effAuth.type === 'Basic Auth') {
    if (hasVar(effAuth.cfg.username ?? '')) collect('认证 用户名', effAuth.cfg.username ?? '')
    if (hasVar(effAuth.cfg.password ?? '')) collect('认证 密码', effAuth.cfg.password ?? '')
  } else if (effAuth.type === 'API Key') {
    if (hasVar(effAuth.cfg.apiKeyName ?? '')) collect('认证 API Key 名称', effAuth.cfg.apiKeyName ?? '')
    if (hasVar(effAuth.cfg.apiKeyValue ?? '')) collect('认证 API Key 值', effAuth.cfg.apiKeyValue ?? '')
  } else if (effAuth.type === 'JWT Bearer') {
    if (hasVar(effAuth.cfg.jwtToken ?? '')) collect('认证 JWT Token', effAuth.cfg.jwtToken ?? '')
    if (hasVar(effAuth.cfg.jwtSecret ?? '')) collect('认证 JWT Secret', effAuth.cfg.jwtSecret ?? '')
    if (hasVar(effAuth.cfg.jwtPayload ?? '')) collect('认证 JWT Payload', effAuth.cfg.jwtPayload ?? '')
  } else if (effAuth.type === 'OAuth 2.0') {
    if (hasVar(effAuth.cfg.oauth2Token ?? ''))
      collect('认证 OAuth2 Access Token', effAuth.cfg.oauth2Token ?? '')
  } else if (effAuth.type === 'Digest Auth') {
    if (hasVar(effAuth.cfg.username ?? '')) collect('认证 Digest 用户名', effAuth.cfg.username ?? '')
    if (hasVar(effAuth.cfg.password ?? '')) collect('认证 Digest 密码', effAuth.cfg.password ?? '')
  }
  // 正文（JSON / Text / XML / 表单字段 / GraphQL）
  const bt = cur.bodyType ?? 'json'
  if (['json', 'text', 'xml'].includes(bt) && hasVar(cur.body)) collect('请求体', cur.body)
  for (const [k, v, kind, , off] of cur.bodyFields ?? []) {
    if (off || !k) continue
    if (kind === 'file' || String(v).startsWith('file:')) continue
    if (hasVar(k)) collect('正文表单字段名', k)
    if (hasVar(v)) collect(`正文表单字段 ${k}`, v)
  }
  if (bt === 'graphql') {
    if (hasVar(cur.graphqlQuery ?? '')) collect('GraphQL Query', cur.graphqlQuery ?? '')
    if (hasVar(cur.graphqlVars ?? '')) collect('GraphQL Variables', cur.graphqlVars ?? '')
  }
  // 请求体构造校验（GraphQL 变量格式错误 / 缺文件等）
  const kind = cur.m === 'SSE' ? ('sse' as const) : ('http' as const)
  const bodyError = apis.buildRequestAt(apis.current, kind).bodyError
  const anyVar = hasVar(cur.url) || used.length > 0
  if (!anyVar && !issues.length && !bodyError) return null
  return { unresolved: issues, used, bodyError: bodyError ?? '' }
})

/* P2·11：变量来源 / 未解析详情默认折叠（720p 布局压缩）；出现未解析警告时自动展开（警告必须显眼） */
const varsOpen = ref(false)
watch(
  () => resolvePreview.value?.unresolved.length ?? 0,
  (n) => {
    if (n > 0) varsOpen.value = true
  },
  { immediate: true },
)
const varsToggleText = computed(() =>
  varsOpen.value ? '收起详情' : '完整地址与变量',
)

/** 最终请求 URL（A12：与复制 / 代码生成同一构造链，含 Query；默认脱敏 secret 与 API Key） */
const finalUrlPreview = computed(() =>
  revealSecrets.value ? apis.buildUrlAt(apis.current) : apis.maskedUrlAt(apis.current),
)

/** 生效认证与来源（展示最终认证来源，显式“无需认证”始终生效） */
const effectiveAuth = computed(() => apis.effectiveAuthAt(apis.current))
const authSourceText = computed(() => apis.effectiveAuthAt(apis.current).source)
/** 生效公共配置摘要（供认证页提示继承来源） */
const effectiveCfg = computed(() => apis.effectiveConfigAt(apis.current))

function setItemAuthConfig(patch: Partial<AuthConfig>): void {
  apis.updateAuthConfig(patch)
}

/** 请求体构造校验错误（GraphQL 变量格式错误 / 缺文件等，阻止发送） */
const bodyErrorPreview = computed(() => {
  const cur = x.value
  const kind = cur.m === 'SSE' ? ('sse' as const) : ('http' as const)
  if (cur.m === 'SSE' && (apis.cfgAt(apis.current).transport ?? 'GET').toUpperCase() !== 'POST')
    return ''
  return apis.buildRequestAt(apis.current, kind).bodyError ?? ''
})

/* —— GraphQL 本地 Schema 浏览与补全（离线解析 SDL / introspection JSON） —— */
const gqlSchemaOpen = ref(false)
const gqlSchemaFilter = ref('')
const gqlParsed = computed(() => {
  const raw = x.value.graphqlSchema ?? ''
  if (!raw.trim()) return { schema: undefined as GqlSchema | undefined, error: '' }
  return parseGraphqlSchema(raw)
})
const gqlSchema = computed<GqlSchema | null>(() => gqlParsed.value.schema ?? null)
const gqlHits = computed<SchemaHit[]>(() => searchSchema(gqlSchema.value, gqlSchemaFilter.value))
const gqlErrors = computed<string[]>(() =>
  validateGqlQuery(gqlSchema.value, x.value.graphqlQuery ?? ''),
)
watch(
  () => x.value.id,
  () => {
    gqlSchemaFilter.value = ''
    gqlSchemaOpen.value = false
  },
)
watch(
  () => x.value.graphqlSchema,
  () => {
    gqlSchemaFilter.value = ''
  },
)
function onGqlSchemaFile(e: Event): void {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  void file
    .text()
    .then((text) => {
      const parsed = parseGraphqlSchema(text)
      if (parsed.error) {
        ui.toast('Schema 解析失败：' + parsed.error)
        return
      }
      apis.updateGraphql({ schema: text })
      ui.toast(`已导入本地 Schema：${parsed.schema?.types.length ?? 0} 个类型`)
    })
    .catch(() => ui.toast('读取 Schema 文件失败'))
  input.value = ''
}
function onClearGqlSchema(): void {
  apis.updateGraphql({ schema: '' })
  ui.toast('已清除该接口的本地 Schema')
}
function onUseSchemaHit(hit: SchemaHit): void {
  if (!designer.value) return
  if (hit.field) {
    const snippet = hit.field.args.length
      ? `${hit.field.name}(${hit.field.args.map((a) => a.name + ': ').join(', ')})`
      : hit.field.name
    const q = x.value.graphqlQuery ?? ''
    apis.updateGraphql({ query: (q ? q + '\n' : '') + snippet })
    ui.toast('已追加字段：' + hit.field.name)
  } else {
    gqlSchemaFilter.value = hit.typeName
  }
}

/** 响应体是否为可预览图片 */
const isImageResponse = computed(
  () => /^image\//i.test(apis.responseContentType) && !!apis.liveRow?.bodyBase64,
)
const mediaUrl = computed(() => {
  const base = apis.liveRow?.bodyBase64
  if (!base) return ''
  return `data:${apis.responseContentType || 'application/octet-stream'};base64,${base}`
})

/* P1·08：示例下拉项 = 名称 + 状态码 + 来源标（模拟生成）+ 默认标记；listExamples 内部用 exampleMetaOf 归一，旧数据兼容 */
const exampleItems = computed(() =>
  apis.listExamples().map((e) => ({
    key: 'ex:' + e.id,
    label:
      (e.isDefault ? '默认 · ' : '') +
      `${e.name} · ${e.status}` +
      (e.source === 'simulated' ? ' · 模拟生成' : ''),
  })),
)

/** 标题区状态（原型：dirty → 未保存；草稿（下标 ≥14）→ 草稿；否则已发布） */
const starred = computed(() => apis.stars.has(apis.current))
const starTitle = computed(() => (starred.value ? '取消收藏' : '收藏接口'))
/* P0·03：阅读按钮文案——默认「预览文档」；仅阅读权限（可读不可保存）时主操作显示「查看当前文档」 */
const readLabel = computed(() => {
  if (!apis.canAct('save')) return '查看当前文档'
  return (
    (
      ({ MCP: '服务详情', A2A: '智能体详情', SSE: '订阅详情', WS: '连接详情' }) as Record<
        string,
        string
      >
    )[x.value.m] ?? '预览文档'
  )
})

/** 更多操作菜单（原型 case more） */
const moreItems = computed(() =>
  [
    apis.canAct('rename') ? { key: 'rename', label: '重命名' } : undefined,
    apis.canAct('duplicate') ? { key: 'duplicate', label: '复制接口' } : undefined,
    session.can('design') ? { key: 'delete', label: '删除接口' } : undefined,
    apis.canAct('go:formats') ? { key: 'go:formats', label: '导入 / 导出' } : undefined,
  ].filter((v): v is { key: string; label: string } => !!v),
)

function onMore(k: string): void {
  if (k === 'rename') apis.promptRename()
  else if (k === 'duplicate') apis.duplicate()
  else if (k === 'delete') apis.deleteItem()
  else if (k === 'go:formats') emit('go', 'formats')
}

/** 响应格式菜单（原型 case format/pretty） */
const formatItems = computed(() => [
  { key: 'json', label: 'JSON', checked: apis.pretty },
  { key: 'text', label: 'Text', checked: !apis.pretty },
])

/** 响应对象（真实响应优先，未发送回退模拟示例；响应体 / JSON 视图共用） */
const savedExample = computed(() => {
  if (!team || !showSampleNotice.value) return ''
  const choices = x.value.docSections?.filter(s => s.title.startsWith('响应 ') && s.fields.length) ?? []
  const section = choices.find(s => s.title.startsWith('响应 ' + respBindStatus.value + ' · ')) ?? choices[0]
  return section ? generateSample(section.fields) : ''
})
const sampleObj = computed(() => team && showSampleNotice.value
  ? JSON.parse(savedExample.value || 'null') : apis.responseBody)
const rawText = computed(() => team && showSampleNotice.value ? savedExample.value : apis.responseRaw)

/** A2A Agent Card 结构化展示：合法 JSON 走 JsonViewer，否则回退原文 */
const agentCardJson = computed<unknown>(() => {
  const text = apis.agentCardText
  if (!text) return null
  const parsed = parseJsonLoose(text)
  return parsed.ok ? parsed.value : null
})

/* ---------------- 新增协议（Socket.IO / TCP / gRPC / Dubbo / Webhook） ---------------- */

/** gRPC：读取本机 .proto 文件内容填入 Proto 定义 */
const grpcFile = ref<HTMLInputElement | null>(null)
function grpcFilePick(): void {
  grpcFile.value?.click()
}
async function grpcFileRead(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  try {
    if (file.size > 5_000_000) throw new Error('Proto 文件超过 5 MB')
    const text = await file.text()
    apis.patchProtoConfig({ proto: text })
    ui.toast('已读入 ' + file.name + '（点击「解析服务列表」生成下拉）')
  } catch (err) {
    ui.toast('读取失败：' + (err instanceof Error ? err.message : '未知错误'))
  } finally {
    input.value = ''
  }
}

/** Webhook：当前接口的入站记录（routeId = webhook-{id}） */
const webhookHitList = computed(() => {
  const x = apis.item()
  return (x.id ? apis.webhookHits['webhook-' + x.id] : undefined) ?? []
})

/** 脚本日志分片：行内 JSON 走 JsonViewer 结构化展示，其余文本原样展示 */
const liveLogLines = computed<JsonTextPart[][]>(() =>
  (apis.liveRow?.logs ?? []).map((line) => splitJsonParts(line) ?? [{ text: line }]),
)

/* P1·05：从响应 JSON 查看器生成业务断言（原「生成断言」入口改走 addBusinessAssertions） */
function onJsonAssert(rule: {
  type: 'jsonPath'
  expr: string
  op: 'eq' | 'exists' | 'notExists'
  expected: string
  note: string
}): void {
  const s = apis.addBusinessAssertions([rule])
  if (!session.can('design')) return
  if (s.stopped.length) ui.toast('将停用基础检查：' + s.stopped.join('、'))
  else ui.toast(`已新增 ${s.added.length} 条规则`)
}

/* ---------------- 模型绑定（第 20 项：请求体 / 不同状态码响应绑定模型稳定 ID） ---------------- */
const respBindStatus = ref('200')
const boundStatusList = computed(() => Object.keys(x.value.modelRefs?.responses ?? {}))
const respModelId = computed(() => x.value.modelRefs?.responses?.[respBindStatus.value] ?? '')
const responseFields = computed(() => {
  const row = apis.liveRow
  if (!team || !row?.status || row.sim || row.fromExample || row.notSent || row.truncated ||
    row.bodyBase64 || row.sse || apis.loading) return ''
  return responseCheck(x.value, row.status, row.bodyText, dataSource.onlineObjects.value)
})
const statusOptions = computed<string[]>(() => {
  const set = new Set<string>(['200', '201', '204', '400', '401', '404', '500', respBindStatus.value])
  for (const ex of x.value.examples ?? []) set.add(String(ex.status))
  for (const k of boundStatusList.value) set.add(k)
  const live = apis.liveRow?.status
  if (live) set.add(String(live))
  return [...set].sort((a, b) => Number(a) - Number(b) || a.localeCompare(b))
})
const boundResponseSummary = computed(() =>
  boundStatusList.value
    .map((s) => `${s}→${models.value.find((m) => m.id === x.value.modelRefs?.responses?.[s])?.name ?? '（已删除模型）'}`)
    .join('，'),
)

function onBindModel(kind: 'request' | 'response', status: string, event: Event): void {
  const select = event.target as HTMLSelectElement
  const modelId = select.value
  if (!team) {
    apis.setModelRef(kind, status, modelId)
    if (designer.value) ui.toast(modelId ? '已绑定模型' : '已解除模型绑定')
    return
  }
  // Keep showing the last saved selection until the server snapshot confirms the write.
  select.value = kind === 'request' ? x.value.modelRefs?.request ?? '' : respModelId.value
  if (!designer.value || writing.value) return
  try {
    const change = bindSchema(dataSource.onlineObjects.value, x.value.id ?? '', kind, status, modelId)
    const model = models.value.find(m => m.id === modelId)
    const target = kind === 'request' ? '请求体' : '响应 ' + status
    const action = model ? '替换 JSON 结构为模型 ' + model.name : '移除 JSON 模型引用'
    if (window.confirm(`${x.value.name} · ${target}\n${action}，立即保存到 ${platform.currentLine?.name} r${dataSource.onlineRev.value}？`))
      void onlineActions().submit([change], '模型绑定已保存')
  } catch (e) {
    ui.toast(e instanceof Error ? e.message : '无法绑定模型')
  }
}

/* ---------------- D03 执行位置选择：按协议展示可用模式，不可用给原因 ---------------- */
const execModeOrder: ExecMode[] = ['browser', 'proxy', 'sim', 'agent']
const modeOptions = computed(() =>
  execModeOrder.map((m) => {
    const s = execModeSupport(apis.execKind, m)
    return {
      value: m,
      label: EXEC_MODE_LABEL[m],
      supported: s.supported,
      reason: s.reason,
    }
  }),
)
const modeSupport = computed(() => execModeSupport(apis.execKind, apis.execMode))
function switchToAvailableMode(): void {
  const first = availableExecModes(apis.execKind)[0]
  if (first) apis.setExecMode(first)
  else ui.toast('当前协议没有可用的执行位置')
}

/* ---------------- F14 完整下载 / F07 重定向链展示 ---------------- */
const isTruncated = computed(
  () => !!apis.liveRow && apis.liveRow.truncated && !apis.liveRow.fromExample,
)
const downloadState = computed(() => apis.fullDownload.requestId === apis.liveRow?.requestId
  ? apis.fullDownload : { status: 'idle', message: '' })
const redirectHops = computed(() => apis.liveRow?.redirects ?? [])
function maskRedirectUrl(u: string): string {
  return maskText(u, secretValues.value)
}
const maskedFinalUrl = computed(() => {
  const u = apis.liveRow?.finalUrl ?? ''
  return u ? maskText(u, secretValues.value) : ''
})

/* ---------------- W10 / F04 接口页本地与在线状态 ---------------- */
type DsMode = 'local' | 'online' | 'workspace'
type OnlineState = 'local-only' | 'unbound' | 'bound' | 'remote-updated' | 'pending'
interface OnlineStatusLike {
  state?: OnlineState
  label?: string
  onlineId?: string
  rev?: number
}
const dsMode = computed<DsMode>(() => (dataSource.mode?.value as DsMode) ?? 'local')
const onlineStatus = computed<OnlineStatusLike>(() => {
  const id = x.value.id
  if (!id) return { state: 'local-only', label: '仅本地' }
  try {
    return (dataSource.onlineStatusOf(id) as OnlineStatusLike | undefined) ?? {
      state: 'local-only',
      label: '仅本地',
    }
  } catch {
    return { state: 'local-only', label: '仅本地' }
  }
})
const teamVersion = computed(() => {
  if (!platform.isOnline) return '未获取'
  const status = onlineStatus.value
  if (status.state === 'unbound' || status.state === 'local-only') return '未绑定'
  const snapshot = dataSource.onlineSnapshot.value
  if (snapshot?.projectId !== platform.projectId || snapshot.lineId !== platform.lineId ||
      !status.onlineId || !dataSource.findOnlineById(status.onlineId) ||
      !['bound', 'remote-updated'].includes(status.state ?? '')) return '未获取'
  return '已提交 r' + snapshot.rev
})
const onlineBadge = computed(() => {
  const s = onlineStatus.value
  const state = s.state ?? 'local-only'
  const map: Record<string, string> = {
    'local-only': '仅本地',
    unbound: '仅本地',
    bound: '已绑定',
    'remote-updated': '线上有更新',
    pending: '待确认',
  }
  return { text: map[state] ?? s.label ?? '仅本地', state }
})
const onlineObjectId = computed(() => {
  const id = x.value.id ?? ''
  try {
    return onlineStatus.value.onlineId ?? (id ? dataSource.onlineIdFor(id) : undefined)
  } catch {
    return onlineStatus.value.onlineId
  }
})
const pendingModels = computed(() => {
  if (!team) return []
  const contract = dataSource.findOnlineById(x.value.id ?? '')?.raw.contract
  const missing = pendingNames(contract)
  const known = new Set(models.value.map(m => m.name))
  for (const name of dependencies(contract)) if (!known.has(name)) missing.add(name)
  return [...missing]
})
const returnTarget = computed(() => ({
  from: 'api', operation: x.value.id, project: platform.projectId, line: platform.lineId,
}))
const canViewOnlineDiff = computed(
  () =>
    ['bound', 'remote-updated', 'pending'].includes(onlineBadge.value.state) &&
    (!!onlineObjectId.value || dsMode.value === 'online'),
)
function viewOnlineDiff(): void {
  try {
    dataSource.openOnlineDiff(x.value.id ?? '', onlineObjectId.value)
  } catch {
    ui.toast('无法打开在线差异面板：请先在设置页连接在线协作线')
  }
}
import { HTTP_METHODS } from '@/utils/onlineEdit'
const canStage = computed(() => platform.isOnline && !!platform.lineId && !!x.value.id &&
  platform.can('contract.write') && HTTP_METHODS.some(method => method === x.value.m))
function goOnlinePanel(): void {
  if (!canStage.value) return
  void router.push({path:'/settings',query:{panel:'online',local:x.value.id,
    project:platform.projectId,line:platform.lineId,account:platform.user?.userId}})
}
const onlineContextText = computed(() => {
  const p = platform.currentProject
  const l = platform.currentLine
  if (!p) return ''
  return `${p.displayName}${l ? ' / ' + l.name + ' · rev ' + l.rev : ''}`
})
const onlineReadOnly = computed(
  () =>
    dsMode.value === 'online' &&
    platform.isOnline &&
    !(platform.can('contract.write') || platform.can('manual.write')),
)
const saveTargetText = computed(() => {
  if (workspace.needsInit) return '文件夹尚未初始化，当前保存到本地集合'
  if (dataSource.workspaceRoot.value) return '保存到工作区文件夹 · ' + dataSource.workspaceRoot.value + '（不会提交到团队）'
  if (dsMode.value === 'online' && platform.isOnline)
    return '保存在本地浏览器集合（不会隐式覆盖在线协作线）；提交到在线请走在线差异 / 协作线'

  return '保存在本地浏览器（specferry.workbench.v1）'
})
const savesToFolder = computed(() => !!dataSource.workspaceRoot.value && !workspace.needsInit)
const saveStatus = computed(() => {
  if (savesToFolder.value) {
    if (workspace.conflict) return '工作区冲突'
    if (workspace.lastSyncError) return '写入失败'
    if (workspace.syncing) return '写入中'
    if (workspace.dirty) return '未保存'
  } else if (apis.persistenceIssue) return apis.persistenceIssue === '写入失败' ? '保存失败' : apis.persistenceIssue
  if (x.value.dirty || x.value.scratch) return '未保存'
  return savesToFolder.value ? '已存工作区' : '已存本机'
})
function configureBaseUrl() {
  const url = x.value.url
  const resolved = apis.resolveDetail(url)
  let hint = ''
  if (resolved.used.some(v => v.name === 'baseUrl' && v.source === '运行变量')) {
    hint = '当前请求的 baseUrl 由运行变量覆盖，环境值暂不生效。'
  } else if (![...resolved.used, ...resolved.unresolved].some(v => v.name === 'baseUrl')) {
    hint = '当前地址未引用 baseUrl。可在地址栏中使用 {{baseUrl}}/path 引用前置 URL。'
  }
  ui.openModal('配置 baseUrl', BaseUrlDialog, { hint })
}
const targetHost = computed(() => {
  try { return new URL(apis.maskedUrlAt(apis.current)).host || '本地目标' }
  catch { return '主机待确认' }
})
watch(() => x.value.id, () => {
  revealSecrets.value = false
  saveDetails.value = false
  varsOpen.value = !!resolvePreview.value?.unresolved.length
})
watch(targetHost, (host, prior) => {
  if (host !== prior) varsOpen.value = true
})
watch(() => [resolvePreview.value?.bodyError, !modeSupport.value.supported], flags => {
  if (flags.some(Boolean)) varsOpen.value = true
}, { immediate: true })
watch(varsOpen, open => { if (!open) revealSecrets.value = false })
function onSaveClick(): void {
  if (team) return onlineActions().edit(x.value.id)
  if (onlineReadOnly.value) {
    ui.toast('当前在线身份为只读：已禁用本地写入口，请切换可写身份或退出在线模式')
    return
  }
  apis.save()
}

/* ---------------- P0·03 / P1·04：消费路由 query（returnRun=1 返回这次运行；item={itemId} 定位接口） ---------------- */
const route = useRoute()
const router = useRouter()
const returnRunNotice = ref(false)
/** 返回这次运行（P1·04 接收端）：回退到来源页（运行记录） */
function backToRun(): void {
  returnRunNotice.value = false
  router.back()
}
/** 挂载时消费跳转 query：item 定位接口、returnRun 显示返回提示，随后清除参数避免刷新复现 */
function consumeNavQuery(): void {
  const q: Record<string, unknown> = { ...route.query }
  const itemId = typeof q.item === 'string' ? q.item : ''
  const hasReturnRun = q.returnRun === '1'
  if (!itemId && !hasReturnRun) return
  if (itemId) {
    const idx = apis.items.findIndex((a) => a.id === itemId)
    if (idx >= 0) openDetail(idx, 'debug')
    else ui.toast('未找到跳转目标接口，已停留在当前接口')
  }
  if (hasReturnRun) { mode.value = 'debug'; returnRunNotice.value = true }
  delete q.item
  delete q.returnRun
  void router.replace({ path: route.path, query: q as never })
}

/* ---------------- 键盘与滚动（原型 keydown + send 完成后小屏滚动） ---------------- */
const expandButton = ref<HTMLButtonElement>()
let previousScroll = 0
watch(() => apis.full, (full) => {
  const content = document.getElementById('content')
  if (!content) return
  if (full) previousScroll = content.scrollTop
  void nextTick(() => {
    content.scrollTop = full ? 0 : previousScroll
    expandButton.value?.focus({ preventScroll: true })
  })
})

function onKey(e: KeyboardEvent): void {
  if (e.defaultPrevented || e.repeat || e.isComposing || e.keyCode === 229 ||
      ui.modal || ui.pop || document.querySelector('dialog[open], .inlineOverlay')) return
  if (mode.value === 'edit' && (e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's' && !ui.modal && !e.isComposing) {
    e.preventDefault()
    document.querySelector<HTMLButtonElement>('[data-save-document]')?.click()
    return
  }
  if (mode.value !== 'debug') return
  // 弹层打开时不处理（原型检查 #overlay 子节点）
  if (e.defaultPrevented || e.isComposing || ui.modal || ui.pop || showSaveExample.value || requestHistory.value?.open) return
  const mod = e.ctrlKey || e.metaKey
  if (mod && e.key === 'Enter') {
    if ((e.target as Element)?.closest?.('.cm-editor, .resbody, textarea')) return
    e.preventDefault()
    if (!apis.loading && apis.canAct('send')) apis.send()
  } else if (mod && e.key.toLowerCase() === 's') {
    e.preventDefault()
    onSaveClick()
  } else if (e.key === 'Escape') {
    if (apis.full) apis.toggleExpand()
    else if (mobile.value && responseOnly.value) backToRequest()
    else if (showExecution.value) showExecution.value = false
    else if (varsOpen.value) varsOpen.value = false
    else if (saveDetails.value) saveDetails.value = false
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKey)
  // V02：初次载入把活动标签滚入视野；窗口缩放后重测溢出态
  scrollActiveTab()
  window.addEventListener('resize', measureTabs)
  // P1·04 / P0·03：消费文档页 / 搜索 / 运行记录跳转 query
  consumeNavQuery()
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKey)
  window.removeEventListener('resize', measureTabs)
  apis.leave()
})

// V02：标签滚动区——初次载入、切换/增删标签、缩放窗口后把活动标签滚入视野；
// 溢出时显示「全部标签」下拉列表
const tabScroll = ref<HTMLElement | null>(null)
const tabOverflow = ref(false)
watch(mode, next => {
  if (next !== 'debug') apis.full = false
  scrollActiveTab()
  const el = document.getElementById('content')
  if(el) el.scrollTop = 0
})
watch(() => route.query.item, value => { if (value) consumeNavQuery() })
watch(() => apis.opened.length, count => { if (!count) showList() })

const compactHeight = ref(window.innerHeight < 600)
function measureTabs(): void {
  compactHeight.value = window.innerHeight < 600
  const el = tabScroll.value
  if (!el) return
  tabOverflow.value = el.scrollWidth > el.clientWidth + 1
}

function scrollActiveTab(): void {
  void nextTick(() => {
    measureTabs()
    tabScroll.value
      ?.querySelector('.tabWrap.active')
      ?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  })
}

/** 溢出列表：列出全部已打开标签，当前标签高亮 */
function openTabList(anchor: EventTarget | null | undefined): void {
  if (!(anchor instanceof Element)) return
  ui.openPop(
    apis.opened.map((i) => ({
      action: 'tab:' + i,
      label: displayName(apis.items[i]!.m, apis.items[i]!.name),
      icon: undefined,
      active: i === apis.current,
    })),
    anchor,
    {
      onAction: (a) => {
        const i = Number(a.split(':')[1])
        if (Number.isInteger(i)) openDetail(i)
      },
    },
  )
}

// 切换标签时让活动标签滚入视野（原型 originalOpen）
watch(() => [apis.current, apis.opened.length] as const, scrollActiveTab)

const splitPercent = ref<number | null>(null)
const mobile = useMediaQuery('(max-width: 767px)')
const responseOnly = ref(false)
const mobileBack = ref<HTMLButtonElement>()
function viewResponse() {
  responseOnly.value = true
  void nextTick(() => mobileBack.value?.focus({preventScroll:true}))
}
function backToRequest() {
  responseOnly.value = false
  void nextTick(() => document.querySelector<HTMLElement>('.req .address')?.focus({preventScroll:true}))
}
watch([mode, () => x.value.id], () => { responseOnly.value = false })
watch([() => apis.liveRow, mobile], ([row], [previous]) => {
  if (!row || row === previous) return
  if (!resolvePreview.value?.unresolved.length) varsOpen.value = false
  saveDetails.value = false
  revealSecrets.value = false
  showExecution.value = false
  if (mobile.value && mode.value === 'debug') viewResponse()
  void nextTick(() => {
    const body = document.getElementById('response-panel')
    if (body) body.scrollTop = 0
  })
})
const httpTone = computed(() => {
  const r = apis.liveRow
  if (!r || r.fromExample) return 'sampleBadge'
  if (!r.ok || r.status >= 500) return 'failBadge'
  if (r.status >= 400) return 'warnBadge'
  if (r.sim || r.status >= 300) return 'sampleBadge'
  return 'passBadge'
})
const transport = computed(() => {
  const r = apis.liveRow
  if (!r || r.fromExample) return '示例预览 · 未发送'
  if (r.notSent) return '未发送'
  if (r.sim) return '未联网'
  return r.status ? '已收到响应' : '未收到响应'
})
const addressParts = computed(() => debugAddress(apis.maskedUrlAt(apis.current)))
const querySources = computed(() => {
  const groups = new Map<string, number>()
  for (const row of apis.effectiveQueryRowsAt(apis.current))
    groups.set(row.source, (groups.get(row.source) ?? 0) + 1)
  return [...groups].map(([k, n]) => k + ' ' + n).join('、')
})
</script>

<template>
  <AssistantPanel v-if="team && platform.can('contract.read') && dataSource.onlineSnapshot.value" ref="assistant" />
  <ApiOverview v-if="mode === 'list'" @ask="assistant?.open()" />
  <template v-else>
  <!-- 多标签（原型 .tabstrip；V02：目录/新建/溢出列表固定，仅中部标签滚动） -->
  <div class="row tabstrip">
    <button
      v-if="apis.canAct('sidebar')"
      type="button"
      class="icon onlySmall"
      title="目录"
      aria-label="目录"
      @click="emit('toggle-side')"
    >
      <AppIcon name="panel-left" :size="16" />
    </button>
    <div ref="tabScroll" class="tabScroll">
      <div
        v-for="i in apis.opened"
        :key="apis.items[i]!.id"
        class="tabWrap"
        :class="{ active: i === apis.current }"
      >
        <button type="button" :title="apis.items[i]!.name" @click="openDetail(i)">
          <span v-if="drafts.entries.has(drafts.key(apis.items[i]!.id))" class="draftDot" title="定义未保存" aria-label="定义未保存">●</span>
          <MethodBadge :m="apis.items[i]!.m" /><span class="cut">{{
            displayName(apis.items[i]!.m, apis.items[i]!.name)
          }}</span>
        </button>
        <button
          v-if="apis.canAct('close:' + i)"
          type="button"
          class="icon"
          title="关闭标签"
          aria-label="关闭标签"
          @click="closeDetail(i)"
        >
          <AppIcon name="x" :size="14" />
        </button>
      </div>
    </div>
    <button
      v-if="tabOverflow"
      type="button"
      class="icon"
      title="全部标签"
      aria-label="全部标签"
      @click="openTabList($event.currentTarget)"
    >
      <AppIcon name="ellipsis" :size="16" />
    </button>
    <button
      v-if="apis.canAct('add')"
      type="button"
      class="icon"
      title="新建（HTTP / 快捷请求 / WebSocket / MCP / 文档 / 目录 / 导入…）"
      aria-label="新建"
      @click="openNewMenu($event.currentTarget)"
    >
      <AppIcon name="plus" :size="18" />
    </button>
    <span class="grow"></span>
    <button
      v-if="apis.canAct('sidebar')"
      type="button"
      class="icon mid"
      title="显示或隐藏目录"
      aria-label="显示或隐藏目录"
      @click="emit('toggle-side')"
    >
      <AppIcon name="panel-left" :size="16" />
    </button>
  </div>

  <nav class="endpointNav" aria-label="接口详情">
    <button class="backList" aria-label="返回接口列表" title="返回接口列表" @click="showList">
      <AppIcon name="chevron-left" :size="17" />
    </button>
    <button v-for="[target, label] in detailTabs" :key="target" :aria-current="mode === target ? 'page' : undefined"
      @click="mode = target">{{ label }}</button>
    <span class="grow"></span>
    <span v-if="team && dataSource.onlineSnapshot.value" class="mute desk cut" :title="x.id">
      {{ platform.currentLine?.name }} · r{{ dataSource.onlineRev.value }}
    </span>
    <button v-if="assistant && mode === 'doc' && x.id && !isSpecial" class="downloadDoc"
      title="问这个接口" aria-label="问这个接口" @click="assistant.open(x.id)">
      <AppIcon name="bot" :size="16"/><span>问这个接口</span>
    </button>
    <button v-if="mode === 'doc' && canExportMarkdown" class="downloadDoc" title="导出 Markdown" aria-label="导出 Markdown" @click="exportMarkdown(x)">
      <AppIcon name="download" :size="15"/><span>导出 Markdown</span>
    </button>
    <button v-if="mode === 'doc' && runner" class="quickDebug" @click="mode='debug'"><AppIcon name="play" :size="13"/>去调试</button>
  </nav>
  <div v-if="team && pendingModels.length" class="notice" role="status">
    待补充模型 · {{ pendingModels.join('、') }}
    <RouterLink v-if="designer" class="link" :to="{ path: '/formats', query: { ...returnTarget, target: 'online', source: 'code' } }">补充源码</RouterLink>
    <span v-else>请联系项目编辑者补充</span>
  </div>
  <ApiDocumentation v-if="mode === 'doc' || mode === 'edit'" :key="drafts.key(x.id)" :item="x" :editing="mode === 'edit'" @edit="mode='edit'" @saved="mode='doc'"/>
  <ApiChecks v-else-if="mode === 'cases' || mode === 'mock'" :key="'checks-'+x.id" :item="x" :tab="mode" @debug="mode='debug'"/>
  <template v-else>
  <!-- 请求区（原型 section.req） -->
  <div class="debugPane" :class="{ expanded: apis.full, mobile, responseOnly }">
  <section class="req" :class="{ manualSplit: splitPercent && !mobile }"
    :style="splitPercent && !mobile ? { height: splitPercent + '%' } : {}">
    <div class="spread title">
      <div class="row">
        <h1 class="cut" :title="x.name">{{ x.name }}</h1>
        <button
          v-if="apis.canAct('star')"
          type="button"
          class="icon"
          :class="{ orange: starred }"
          :title="starTitle"
          :aria-label="starTitle"
          @click="apis.star()"
        >
          <AppIcon name="star" :size="17" />
        </button>
      </div>
      <div class="row">
        <span v-if="team" class="mute debugScope" :title="platform.currentProject?.displayName">{{ platform.can('contract.write') ? platform.currentProject?.displayName + ' · 参数值仅本次调试' : '只读 · 无接口定义写入权限' }}</span>
        <button v-else
          class="plain stateControl" aria-live="polite" type="button" :aria-expanded="saveDetails" aria-controls="save-details"
          @click="saveDetails = !saveDetails">
          <span :class="{ warn: /失败|冲突|未保存/.test(saveStatus) }">{{ saveStatus }}</span>
          <AppIcon name="chevron-down" :size="13" />
        </button>
        <button
          v-if="!team && apis.canAct('read')" 
          type="button"
          class="plain"
          :title="readLabel"
          @click="emit('read')"
        >
          <AppIcon name="book-open" :size="15" /><span class="desk">{{ readLabel }}</span>
        </button>
        <button
          v-if="team ? platform.can('contract.write') : apis.canAct('save')"
          type="button"
          class="btn"
          :disabled="onlineReadOnly"
          :title="team ? '保存名称、方法、路径和目录到团队项目。调试值和凭据不提交' : saveTargetText"
          @click="onSaveClick()"
        >
          <AppIcon name="save" :size="16" />{{ team ? '保存接口定义' : '保存' }}
        </button>
        <DropdownMenu v-if="!team && apis.canAct('more')" :items="moreItems" @select="onMore">
          <button type="button" class="icon" title="更多操作" aria-label="更多操作">
            <AppIcon name="ellipsis" :size="16" />
          </button>
        </DropdownMenu>
      </div>
    </div>

    <div v-if="!team" v-show="saveDetails" id="save-details" class="saveDetails">
      <div><strong>{{ x.name }}</strong> <button class="link" @click="copyName">复制全名</button></div>
      <div>{{ saveTargetText }}</div>
      <div v-if="savesToFolder">{{ workspace.lastSyncError || saveStatus }}</div>
      <div v-if="platform.isOnline">{{ onlineContextText }} · 成员文档请在文档管理中核对发布版本</div>
      <div class="row">
        <span v-if="isSpecial && cfg.transport" class="tag">{{ cfg.transport }}</span>
        <span class="dimState">团队版本 · {{ teamVersion }}</span>
        <span class="dimState">成员文档 · {{ onlineBadge.state === 'bound' || onlineBadge.state === 'remote-updated' ? siteStatus + '（未核对本接口）' : '本接口尚未核对' }}</span>
        <!-- W10：接口本地 / 在线状态徽标 -->
        <span
          class="badge dsBadge"
          :class="'st-' + onlineBadge.state"
          :title="
            onlineBadge.state === 'local-only' || onlineBadge.state === 'unbound'
              ? '仅保存在本机，未绑定在线对象'
              : '在线对象状态：' + onlineBadge.text
          "
        >
          <i class="dot"></i>{{ onlineBadge.text }}
        </span>
        <button
          v-if="canViewOnlineDiff"
          type="button"
          class="plain onlineAct"
          title="打开当前接口本地与在线对象的差异面板"
          @click="viewOnlineDiff"
        >
          查看在线差异
        </button>
        <button
          v-if="canStage"
          type="button"
          class="plain onlineAct"
          title="先对比本机接口与目标对象，再加入草稿。提交需另行确认"
          @click="goOnlinePanel"
        >
          将本地修改加入团队草稿
        </button>
        <button v-else-if="!platform.isOnline" class="link" @click="router.push('/login')">登录并连接团队</button>
        <button v-else-if="!canViewOnlineDiff" class="link" @click="router.push('/settings')">查看项目与绑定</button>
      </div>
    </div>
    <div v-if="apis.persistenceIssue && !savesToFolder && !ui.modal" class="notice" role="alert">
      {{ apis.persistenceIssue }}，本地修改仍保留在编辑器中。
      <button v-if="apis.unresolved" class="link" @click="apis.reopenConflict()">处理冲突</button>
      <button v-else class="link" @click="onSaveClick">重试保存</button>
    </div>
    <!-- P1·04：从运行记录跳转而来（接收端）：顶部提示 + 返回这次运行 -->
    <div v-if="returnRunNotice" class="notice returnRunBar">
      你从运行记录跳转而来
      <button type="button" class="link" @click="backToRun">返回这次运行</button>
    </div>

    <div v-if="apis.lastDeleted" class="notice">
      已删除接口「{{ apis.lastDeleted.name }}」
      <button type="button" class="link" @click="apis.undoDelete()">撤销删除</button>
    </div>

    <!-- F02：SecretRef 缺失 / 不可用提示 -->
    <div v-if="apis.secretRefNotice" class="notice secretNotice">
      <b>密钥引用提示</b>
      {{ apis.secretRefNotice }}
      <button type="button" class="link" @click="apis.secretRefNotice = ''">知道了</button>
    </div>

    <div class="row urlrow">
      <UrlBar @paste="varsOpen = true" />
      <button type="button" class="btn executionSummary" :aria-expanded="showExecution"
        aria-controls="execution" @click="showExecution = !showExecution">
        {{ apis.envRow[0] }} · {{ execModeLabel(apis.execMode) }}
        <AppIcon name="chevron-down" :size="14" />
      </button>
      <div id="execution" class="execution" :class="{ visible: showExecution }">
      <select
        class="field environment"
        aria-label="请求环境"
        :value="project.envIndex"
        @change="project.setEnvIndex(Number(($event.target as HTMLSelectElement).value))"
      >
        <option v-for="(env, i) in project.envs" :key="env.id" :value="i">{{ env.name }}</option>
      </select>
      <select
        class="field execmode"
        aria-label="执行位置"
        title="执行位置：按当前协议展示可用模式；不可用模式给出原因（模拟执行绝不发起真实网络）"
        :value="apis.execMode"
        @change="apis.setExecMode(($event.target as HTMLSelectElement).value as ExecMode)"
      >
        <option
          v-for="m in modeOptions"
          :key="m.value"
          :value="m.value"
          :disabled="!m.supported"
          :title="m.supported ? undefined : m.reason"
        >
          {{ m.label }}{{ m.supported ? '' : '（不可用：' + (m.reason ?? '不支持') + '）' }}
        </option>
      </select>
      </div>
      <SendButton />
    </div>
    <div v-if="!modeSupport.supported && apis.execKind !== 'webhook'" class="notice modeWarn">
      <b>执行位置不可用：</b>{{ modeSupport.reason ?? '当前协议不支持所选执行位置' }}
      <button type="button" class="link" @click="switchToAvailableMode">切换到可用执行位置</button>
    </div>
    <div v-else-if="apis.execKind === 'webhook'" class="notice modeHint">
      Webhook 是入站协议：请在「入站请求」页签启动本地 Mock Server 监听；模拟执行不会启动监听，也不会发起真实网络。
    </div>
    <div
      v-else-if="apis.execMode === 'sim' && (apis.execKind === 'mcp' || apis.execKind === 'a2a')"
      class="notice modeHint"
    >
      模拟执行（{{ apis.execKind.toUpperCase() }}）：返回内置模拟结果，不发起任何网络连接；真实服务请切换
      {{ dev ? '开发代理 / 浏览器直连 / 本地 Agent' : '浏览器直连 / 本地 Agent' }}（桌面本地 Agent 走原生网络通道，不受浏览器 CORS 限制）。
    </div>

    <!-- P2·11：地址块压缩（720p）——最终 URL 常显一行；变量解析预览 / 未解析详情折叠进「查看变量来源」 -->
    <div class="resolveHint hostLine">
      <AppIcon name="link" :size="14" />
      <code class="cut" :title="targetHost">{{ targetHost }}</code>
      <button v-if="mobile && apis.liveRow" class="link" @click="viewResponse">查看响应</button>
      <button v-if="session.permitted('saveEnv')" type="button" class="link configureBase"
        :title="'配置' + apis.envRow[0] + '的前置 URL'" @click="configureBaseUrl">
        <AppIcon name="pencil" :size="13" />配置 baseUrl
      </button>
      <button type="button" class="link varsToggle" :aria-expanded="varsOpen"
        :class="{ warn: resolvePreview?.unresolved.length }" @click="varsOpen = !varsOpen">
        {{ varsToggleText }}<template v-if="resolvePreview?.unresolved.length">（未解析 {{ resolvePreview.unresolved.length }}）</template>
      </button>
      <button class="link historyOpener" type="button" @click="showHistory">
        <AppIcon name="clock-3" :size="14" /> 历史
      </button>
    </div>
    <!-- P2·11：变量来源折叠区（默认收起；有未解析警告时由 watch 自动展开） -->
    <div v-if="varsOpen" class="resolveHint varsDetail">
      <AppIcon name="code" :size="13" />
      <code>最终 URL　{{ finalUrlPreview }}</code>
      <span v-if="addressParts" class="mute addressParts">
        域名 {{ addressParts.origin }} · 路径 {{ addressParts.path }} · Query {{ addressParts.query.map(r => r[0]).join('、') || '无' }}
        <template v-if="team">。保存接口定义只更新名称、方法、路径和目录。调试值和凭据不提交，本机用例单独保存。</template>
        <template v-else>。{{ saveTargetText }}</template>
      </span>
      <span v-if="secretValues.length" class="mute">{{ revealSecrets ? '正在显示密钥' : '密钥已掩码' }}</span>
      <span v-if="querySources" class="mute">Query · {{ querySources }}。地址栏在前，同层按顺序保留，接口同名参数覆盖目录和集合。</span>
      <template v-if="resolvePreview">
      <button
        v-if="secretValues.length"
        type="button"
        class="link"
        :title="revealSecrets ? '隐藏密钥原值' : '临时显示解析后的密钥原值'"
        @click="revealSecrets = !revealSecrets"
      >
        {{ revealSecrets ? '隐藏密钥' : '显示密钥原值' }}
      </button>
      <span v-if="resolvePreview.unresolved.length" class="warn">
        未解析（{{ resolvePreview.unresolved.length }}）：
        <template v-for="(u, ui) in resolvePreview.unresolved" :key="ui">
          {{ ui ? '；' : '' }}{{ u.field }} → {{ u.raw }}
          <template v-if="u.reason">（{{ reasonLabel(u.reason) }}）</template>
          <template v-if="u.chain && u.chain.length">（{{ u.chain.join(' → ') }}）</template>
        </template>
      </span>
      <span v-if="resolvePreview.used.length" class="mute">
        变量来源：{{ [...new Set(resolvePreview.used.map(u => u.name + ' · ' + u.source))].join('，') }}
      </span>
    </template>
    </div>
    <div v-if="resolvePreview?.bodyError" class="notice">
      <b>请求体校验未通过（发送将被阻止）</b>
      {{ resolvePreview.bodyError }}
    </div>

    <dialog ref="requestHistory" @close="historyVisible = false" class="requestHistory" aria-label="请求历史" @click.self="requestHistory?.close()">
      <div>
        <div class="spread"><h2>请求历史</h2><button class="btn small" @click="requestHistory?.close()">关闭</button></div>
        <RecentRequests v-if="historyVisible" @dismiss="requestHistory?.close()" />
      </div>
    </dialog>

    <!-- 请求页签（原型 tabs(special[x.m] || [...], reqTab, 'req', ...)） -->
    <div class="tabs">
      <WorkbenchTabs panel="request" label="请求" :tabs="apis.reqTabDefs"
        :active="apis.reqTab" @select="apis.setReqTab" />
      <span class="grow"></span>
      <span v-if="apis.reqTabExtra.tag" class="tag">{{ apis.reqTabExtra.tag }}</span>
      <button
        v-else-if="apis.reqTabExtra.batch && apis.canAct('batch')"
        type="button"
        class="wide"
        @click="apis.promptBatch()"
      >
        <AppIcon name="list-plus" :size="15" />批量编辑
      </button>
    </div>

    <!-- 请求面板（原型 request()） -->
    <div class="reqbody" id="request" role="tabpanel" tabindex="0"
      :aria-labelledby="'request-tab-' + apis.reqTab">
      <!-- MCP：工具面板 + 参数编辑器（刷新 = 真实 tools/list） -->
      <template v-if="x.m === 'MCP'">
        <div class="row">
          <select
            class="field"
            style="width: 40%"
            aria-label="MCP 工具"
            @change="apis.setTool(($event.target as HTMLSelectElement).selectedIndex)"
          >
            <option v-for="(t, i) in mcpTools" :key="t" :value="t" :selected="i === apis.tool">
              {{ t }}
            </option>
          </select>
          <span class="badge">{{ mcpBadge }}</span>
          <button
            v-if="apis.canAct('discover')"
            type="button"
            class="icon link"
            :disabled="apis.discovering"
            title="向服务端发送 tools/list（initialize → 发现工具）"
            @click="apis.discover()"
          >
            <AppIcon name="refresh-cw" :size="14" />刷新
          </button>
        </div>
        <EditorField :k="apis.argsKey()" label="MCP 参数" :disabled="!runner" />
      </template>

      <!-- A2A：Agent Card（真实拉取 /.well-known/agent-card.json） -->
      <template v-else-if="x.m === 'A2A' && apis.reqTab === 1">
        <div class="row">
          <button
            type="button"
            class="icon link"
            :disabled="apis.cardLoading"
            title="GET /.well-known/agent-card.json"
            @click="apis.fetchCard(true)"
          >
            <!-- prettier-ignore -->
            <AppIcon name="refresh-cw" :size="14"/>{{
              apis.cardLoading ? '拉取中…' : '拉取 / 刷新 Agent Card'
            }}
          </button>
        </div>
        <JsonViewer v-if="agentCardJson" :value="agentCardJson" />
        <pre v-else class="raw">{{
          apis.agentCardText || '尚未拉取 Agent Card（点击上方按钮，或切回"发送消息"直接发送）'
        }}</pre>
      </template>

      <!-- A2A / WS：消息编辑 -->
      <EditorField
        v-else-if="(x.m === 'A2A' || x.m === 'WS') && apis.reqTab === 0"
        k="message"
        label="消息内容"
        :disabled="!runner"
      />

      <!-- SSE：订阅说明 -->
      <template v-else-if="x.m === 'SSE' && apis.reqTab === 0">
        <span class="badge">{{ cfg.transport }}</span>　<code>Accept: text/event-stream</code>
        <div class="notice">订阅订单状态更新，按事件 ID 记录每一帧的到达时间与内容。</div>
      </template>

      <!-- Socket.IO / TCP / gRPC / Dubbo：消息编辑（首条消息 / 调用消息） -->
      <EditorField
        v-else-if="['SIO', 'TCP', 'GRPC', 'DUBBO'].includes(x.m) && apis.reqTab === 0"
        k="message"
        :label="x.m === 'GRPC' ? '请求消息（JSON）' : x.m === 'DUBBO' ? '泛化参数（JSON 数组）' : '消息内容'"
        :disabled="!runner"
      />

      <!-- Socket.IO：连接参数 -->
      <template v-else-if="x.m === 'SIO' && apis.reqTab === 1">
        <label class="row" style="gap: 8px">
          <span style="min-width: 90px">服务端 path</span>
          <input
            class="field mono"
            :value="cfg.path ?? '/socket.io'"
            :disabled="!designer"
            @change="apis.patchProtoConfig({ path: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <label class="row" style="gap: 8px">
          <span style="min-width: 90px">事件名称</span>
          <input
            class="field mono"
            :value="cfg.event ?? 'message'"
            :disabled="!designer"
            @change="apis.patchProtoConfig({ event: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <div class="notice">
          底层传输 {{ cfg.transport === 'polling' ? 'polling 回退' : 'websocket 优先' }}；发送后 15s
          无新事件即认为本次调试完成（可再次发送）。
        </div>
      </template>

      <!-- TCP：连接参数 -->
      <template v-else-if="x.m === 'TCP' && apis.reqTab === 1">
        <label class="row" style="gap: 8px">
          <span style="min-width: 90px">消息编码</span>
          <select
            class="field"
            :disabled="!designer"
            :value="cfg.encoding === 'hex' ? 'hex' : 'text'"
            @change="apis.patchProtoConfig({ encoding: ($event.target as HTMLSelectElement).value })"
          >
            <option value="text">文本（UTF-8）</option>
            <option value="hex">HEX（16 进制，收发一致）</option>
          </select>
        </label>
        <div class="notice">
          地址 {{ x.url }}；发送 = 建连并发出首条消息，连接保留可继续收发；停止 / 断开走同一按钮。
        </div>
      </template>

      <!-- gRPC：方法调用 -->
      <template v-else-if="x.m === 'GRPC' && apis.reqTab === 0">
        <div class="row" style="gap: 8px">
          <select
            class="field"
            style="width: 46%"
            aria-label="gRPC 服务"
            :disabled="!apis.grpcServices.length"
            :value="cfg.service ?? ''"
            @change="
              apis.patchProtoConfig({
                service: ($event.target as HTMLSelectElement).value,
                rpc: apis.grpcServices.find((s) => s.service === ($event.target as HTMLSelectElement).value)?.methods[0]?.name,
              })
            "
          >
            <option v-if="!apis.grpcServices.length" value="">（先在「Proto 定义」解析服务）</option>
            <option v-for="s in apis.grpcServices" :key="s.service" :value="s.service">
              {{ s.service }}
            </option>
          </select>
          <select
            class="field"
            style="width: 40%"
            aria-label="gRPC 方法"
            :disabled="!apis.grpcServices.length"
            :value="cfg.rpc ?? ''"
            @change="apis.patchProtoConfig({ rpc: ($event.target as HTMLSelectElement).value })"
          >
            <option
              v-for="m in apis.grpcServices.find((s) => s.service === cfg.service)?.methods ?? []"
              :key="m.name"
              :value="m.name"
            >
              {{ m.name }}{{ m.responseStream ? '（流式）' : '' }}
            </option>
          </select>
        </div>
        <div v-if="cfg.service && cfg.rpc" class="row" style="gap: 6px">
          <span class="badge mono">{{ cfg.service }}/{{ cfg.rpc }}</span>
        </div>
        <div class="notice">
          地址 {{ x.url }}（host:port，无需 TLS）；「发送」执行调用，server streaming 按帧展示。
        </div>
      </template>

      <!-- gRPC：Proto 定义 -->
      <template v-else-if="x.m === 'GRPC' && apis.reqTab === 1">
        <div class="row" style="gap: 8px">
          <button type="button" class="icon link" :disabled="!designer" @click="grpcFilePick">
            <AppIcon name="file-search" :size="14" />选择 .proto 文件
          </button>
          <button
            type="button"
            class="icon link"
            :disabled="!designer"
            title="解析 Proto → 服务与方法列表"
            @click="apis.grpcListServices()"
          >
            <AppIcon name="scan" :size="14" />解析服务列表
          </button>
        </div>
        <textarea
          class="editor mono"
          rows="10"
          spellcheck="false"
          placeholder="粘贴 .proto 定义（syntax / package / service…）"
          :value="cfg.proto ?? ''"
          :disabled="!designer"
          @change="apis.patchProtoConfig({ proto: ($event.target as HTMLTextAreaElement).value })"
        ></textarea>
        <div v-if="apis.grpcServices.length" class="notice">
          <div v-for="s in apis.grpcServices" :key="s.service" class="mono">
            {{ s.service }} · {{ s.methods.length }} 方法
          </div>
        </div>
        <input
          ref="grpcFile"
          type="file"
          accept=".proto"
          style="display: none"
          @change="grpcFileRead"
        />
      </template>

      <!-- Dubbo：泛化调用 -->
      <template v-else-if="x.m === 'DUBBO' && apis.reqTab === 1">
        <div class="row" style="gap: 8px">
          <button
            type="button"
            class="icon link"
            :disabled="apis.loading"
            title="向 Telnet 端口发送 ls 列出服务"
            @click="apis.dubboList()"
          >
            <AppIcon name="list" :size="14" />执行 ls（服务列表）
          </button>
        </div>
        <div class="notice">
          走 Dubbo 2.x legacy Telnet 端口（默认 2222）：<code>invoke 服务全名.方法(参数JSON)</code>；
          不支持注册中心发现与 Hessian 协议直连。服务全名与方法在「泛化调用」页签填写。
        </div>
      </template>

      <!-- Webhook：入站请求 -->
      <template v-else-if="x.m === 'WEBHOOK' && apis.reqTab === 0">
        <div class="row" style="gap: 8px">
          <button
            type="button"
            class="icon link"
            :disabled="apis.loading"
            title="启动本地 Mock Server 并注册全部 Webhook 监听"
            @click="apis.send()"
          >
            <AppIcon name="radio" :size="14" />启动 / 确认监听
          </button>
          <button
            v-if="webhookHitList.length"
            type="button"
            class="icon link"
            @click="apis.clearWebhookHits(x.id)"
          >
            <AppIcon name="trash-2" :size="14" />清空记录
          </button>
        </div>
        <div class="notice mono">监听路径：{{ x.url }}（任意方法）</div>
        <div v-if="webhookHitList.length" class="hitList">
          <div v-for="(h, i) in webhookHitList" :key="i" class="hitRow">
            <div class="row" style="gap: 8px">
              <span class="badge">{{ h.method }}</span>
              <span class="mono">{{ h.path }}</span>
              <span class="mute">{{ h.time }}</span>
            </div>
            <div v-if="h.headers.length" class="mute mono small">
              {{ h.headers.map(([k, v]) => k + ': ' + v).join('　') }}
            </div>
            <pre v-if="h.body" class="raw">{{ h.body }}</pre>
          </div>
        </div>
        <div v-else class="notice">暂无入站请求：启动监听后，向上方地址发送任意请求即可被记录。</div>
      </template>

      <!-- Webhook：触发说明 -->
      <template v-else-if="x.m === 'WEBHOOK' && apis.reqTab === 1">
        <div class="notice">
          Webhook 是入站协议：本地 Mock Server（桌面端 127.0.0.1:4010）按监听路径接收外部请求，
          记录方法 / 头 / 体并以 200 应答。「测试」页启动集合 Mock 时会一并注册全部 Webhook 条目。
        </div>
      </template>

      <!-- 参数 / 请求头表格 -->
      <ParamTable
        v-else-if="apis.reqTab < 2"
        :rows="apis.reqTab === 0 ? x.params : x.headers"
        :mode="apis.reqTab === 0 ? 'params' : 'headers'"
        :editable="designer"
        @cell="(i, j, v) => apis.updateCell(i, j, v)"
        @toggle="(idx, on) => apis.toggleRows(idx, on)"
        @add="apis.addRow()"
        @remove="(i) => apis.delRow(i)"
      />

      <!-- 认证 -->
      <template v-else-if="apis.reqTab === 2">
        <div class="row" style="align-items: flex-start; flex-wrap: wrap">
          <select
            class="field"
            style="width: 220px"
            aria-label="认证方式"
            :disabled="!designer"
            :value="authType"
            @change="apis.updateEditor('auth', ($event.target as HTMLSelectElement).value)"
          >
            <option v-for="a in authOptions" :key="a" :value="a">
              {{ a }}
            </option>
          </select>
          <div class="grow" style="min-width: 300px">
            <AuthConfigFields
              v-if="authType !== '继承集合'"
              :auth="authType"
              :token="x.token"
              :config="authCfg"
              :disabled="!designer"
              @update:auth="apis.updateEditor('auth', $event)"
              @update:token="apis.updateEditor('token', $event)"
              @update:config="setItemAuthConfig"
            />
          </div>
        </div>
        <p class="notice">
          实际生效：<b>{{ effectiveAuth.type }}</b> · 来源：{{ authSourceText }}
          <template v-if="authType === '继承集合'">
            （继承集合认证：{{ apis.collection.auth || '无需认证' }}，在「集合设置」或目录配置中修改）
          </template>
          <template v-else-if="authType === '无需认证'">
            （显式关闭认证：不会自动注入任何凭据，即使集合配置了认证）
          </template>
        </p>
        <p class="notice">
          生效公共配置：{{ effectiveCfg.headers.length }} 个请求头 · {{ effectiveCfg.query.length }} 个 Query ·
          {{ effectiveCfg.variables.length }} 个变量 · 超时 {{ effectiveCfg.defaults.timeoutMs }}ms
          （可在「集合设置 / 目录设置」查看逐项来源）
        </p>
        <p v-if="authType !== '继承集合' && authType !== '无需认证'" class="notice">
          请使用环境变量引用（如 <code v-pre>{{accessToken}}</code> /
          <code v-pre>{{secret:apiKey}}</code>），避免把真实凭据写进集合文件。
        </p>
      </template>

      <!-- 请求体（结构化：类型 / 编辑器 / 表单字段 / GraphQL / 选项） -->
      <template v-else-if="apis.reqTab === 3">
        <div class="row" style="margin-bottom: 8px">
          <select
            class="field"
            style="width: 220px"
            aria-label="请求体类型"
            :disabled="!designer"
            :value="bodyType"
            @change="apis.setBodyType(($event.target as HTMLSelectElement).value as BodyType)"
          >
            <option v-for="t in bodyTypes" :key="t.value" :value="t.value">{{ t.label }}</option>
          </select>
          <span class="grow"></span>
          <label class="inlineOpt">
            请求体模型
            <select
              class="field"
              style="width: 130px"
              :disabled="!designer || (team && (writing || !models.length))"
              aria-label="请求体绑定模型"
              :value="x.modelRefs?.request ?? ''"
              @change="onBindModel('request', '', $event)"
            >
              <option value="">{{ team && !models.length ? '暂无模型' : '不绑定' }}</option>
              <option v-for="m in models" :key="m.id" :value="m.id">{{ m.name }}</option>
            </select>
          </label>
          <RouterLink v-if="team && x.modelRefs?.request" class="link" :to="{ path: '/models', query: { ...returnTarget, id: x.modelRefs.request } }">查看模型</RouterLink>
          <template v-if="team && designer && !models.length">
            <RouterLink class="link" :to="{ path: '/models', query: { ...returnTarget, tool: 'create' } }">新建模型</RouterLink>
            <RouterLink class="link" :to="{ path: '/models', query: { ...returnTarget, tool: 'sample' } }">从示例提取</RouterLink>
          </template>
          <label class="inlineOpt">
            超时(ms)
            <input
              class="field"
              type="number"
              style="width: 100px"
              :disabled="!designer"
              :value="x.timeoutMs ?? 60000"
              @change="
                apis.updateRequestOption({
                  timeoutMs: Number(($event.target as HTMLInputElement).value),
                })
              "
            />
          </label>
          <label class="inlineOpt">
            <input
              type="checkbox"
              :checked="x.followRedirects !== false"
              :disabled="!designer"
              @change="
                apis.updateRequestOption({
                  followRedirects: ($event.target as HTMLInputElement).checked,
                })
              "
            />跟随重定向
          </label>
        </div>

        <p v-if="bodyErrorPreview" class="notice">
          <b>请求体校验未通过（发送将被阻止）</b>
          {{ bodyErrorPreview }}
        </p>

        <div v-if="bodyType === 'none'" class="notice">该请求不携带请求体。</div>
        <EditorField
          v-else-if="['json', 'text', 'xml'].includes(bodyType)"
          k="body"
          label="请求体"
          :disabled="!designer"
          :min-height="220"
        />

        <!-- 表单 / multipart -->
        <template v-else-if="bodyType === 'form-urlencoded' || bodyType === 'multipart'">
          <div class="tablebox">
            <table class="params">
              <thead>
                <tr>
                  <th>启用</th>
                  <th>字段名</th>
                  <th>{{ bodyType === 'multipart' ? '值 / 文件' : '值' }}</th>
                  <th v-if="bodyType === 'multipart'">类型</th>
                  <th>说明</th>
                  <th>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加字段"
                      @click="apis.addBodyField()"
                    >
                      <AppIcon name="plus" :size="15" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, bi) in x.bodyFields ?? []" :key="bi">
                  <td>
                    <input
                      type="checkbox"
                      :checked="!r[4]"
                      :disabled="!designer"
                      @change="
                        apis.toggleBodyField(bi, ($event.target as HTMLInputElement).checked)
                      "
                    />
                  </td>
                  <td>
                    <input
                      type="text"
                      class="mono"
                      placeholder="字段名"
                      :value="r[0]"
                      :disabled="!designer"
                      @input="
                        apis.updateBodyField(bi, 0, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <div class="row">
                      <input
                        type="text"
                        class="mono"
                        :placeholder="
                          bodyType === 'multipart' && r[2] === 'file'
                            ? '本机路径，或点击右侧选择文件'
                            : '值'
                        "
                        :value="r[1]"
                        :disabled="!designer"
                        @input="
                          apis.updateBodyField(bi, 1, ($event.target as HTMLInputElement).value)
                        "
                      />
                      <label
                        v-if="bodyType === 'multipart' && r[2] === 'file' && designer"
                        class="btn small fileBtn"
                        title="选择文件"
                      >
                        <AppIcon name="upload" :size="13" />
                        <input
                          type="file"
                          hidden
                          @change="onPickBodyFile($event, bi)"
                        />
                      </label>
                    </div>
                  </td>
                  <td v-if="bodyType === 'multipart'">
                    <select
                      :value="r[2]"
                      :disabled="!designer"
                      @change="
                        apis.updateBodyField(bi, 2, ($event.target as HTMLSelectElement).value)
                      "
                    >
                      <option value="text">Text</option>
                      <option value="file">File</option>
                    </select>
                  </td>
                  <td>
                    <input
                      type="text"
                      placeholder="说明"
                      :value="r[3]"
                      :disabled="!designer"
                      @input="
                        apis.updateBodyField(bi, 3, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除字段"
                      @click="apis.delBodyField(bi)"
                    >
                      <AppIcon name="trash-2" :size="14" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!(x.bodyFields ?? []).length">
                  <td :colspan="bodyType === 'multipart' ? 6 : 5" class="mute">
                    还没有字段，点击右上角 + 添加
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- binary 文件 -->
        <template v-else-if="bodyType === 'binary'">
          <div class="row">
            <input
              class="field mono"
              aria-label="二进制文件路径"
              placeholder="本机文件路径，或点击右侧选择文件（网页端选择后会话内有效）"
              :value="x.bodyFields?.[0]?.[1] ?? ''"
              :disabled="!designer"
              @input="apis.updateBodyField(0, 1, ($event.target as HTMLInputElement).value)"
            />
            <label v-if="designer" class="btn small fileBtn" title="选择文件">
              <AppIcon name="upload" :size="14" />选择文件
              <input type="file" hidden @change="onPickBodyFile($event, 0)" />
            </label>
          </div>
        </template>

        <!-- GraphQL -->
        <template v-else-if="bodyType === 'graphql'">
          <div class="subLabel">Query</div>
          <CodeEditor
            :model-value="x.graphqlQuery ?? ''"
            language="text"
            :readonly="!designer"
            :min-height="180"
            aria-label="GraphQL 查询"
            @update:model-value="(v) => apis.updateGraphql({ query: v })"
          />
          <div class="subLabel" style="margin-top: 10px">Variables（JSON）</div>
          <CodeEditor
            :model-value="x.graphqlVars ?? '{}'"
            language="json"
            :readonly="!designer"
            :min-height="110"
            aria-label="GraphQL 变量"
            @update:model-value="(v) => apis.updateGraphql({ vars: v })"
          />

          <div class="row" style="margin-top: 12px; flex-wrap: wrap; gap: 8px">
            <span class="subLabel" style="margin: 0">本地 Schema（离线浏览 / 补全）</span>
            <label v-if="designer" class="btn small" title="导入 SDL 或 introspection JSON（仅本地解析）">
              <AppIcon name="upload" :size="13" />导入 Schema
              <input
                type="file"
                hidden
                accept=".graphql,.gql,.txt,.json"
                @change="onGqlSchemaFile"
              />
            </label>
            <button
              v-if="designer && x.graphqlSchema"
              type="button"
              class="btn small"
              @click="onClearGqlSchema"
            >
              清除 Schema
            </button>
            <button
              v-if="gqlSchema"
              type="button"
              class="btn small"
              @click="gqlSchemaOpen = !gqlSchemaOpen"
            >
              {{ gqlSchemaOpen ? '收起类型浏览' : `浏览 / 检索类型（${gqlSchema.types.length}）` }}
            </button>
            <span v-if="x.graphqlSchema && gqlParsed.error" class="warn">
              Schema 解析失败：{{ gqlParsed.error }}
            </span>
            <span v-else-if="gqlSchema" class="mute">
              来源：{{ gqlSchema.source === 'sdl' ? 'SDL' : 'introspection JSON' }}
            </span>
          </div>
          <div v-if="gqlSchema && gqlSchemaOpen" class="codebox" style="margin-top: 8px">
            <input
              v-model="gqlSchemaFilter"
              class="field"
              placeholder="搜索类型 / 字段 / 参数（如 orderId）"
            />
            <table v-if="gqlHits.length" class="params">
              <thead>
                <tr>
                  <th>类型</th>
                  <th>类别</th>
                  <th>字段 / 参数</th>
                  <th>返回类型</th>
                  <th></th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(h, hi) in gqlHits.slice(0, 60)" :key="hi">
                  <td class="mono">{{ h.typeName }}</td>
                  <td class="mute">{{ h.kind }}</td>
                  <td class="mono">
                    <template v-if="h.field">
                      {{ h.field.name }}<template v-if="h.field.args.length">({{ h.field.args.map((a) => a.name + ': ' + a.type).join(', ') }})</template>
                    </template>
                    <span v-else class="mute">—</span>
                  </td>
                  <td class="mono">{{ h.field?.type ?? '' }}</td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="link"
                      :title="h.field ? '追加该字段到 Query 末尾' : '按该类型名筛选'"
                      @click="onUseSchemaHit(h)"
                    >
                      {{ h.field ? '追加' : '筛选' }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
            <p v-else class="sub" style="padding: 8px">没有匹配的类型或字段</p>
          </div>
          <div v-if="gqlErrors.length" class="notice">
            <b>未知字段（对照本地 Schema）</b>
            <div v-for="e in gqlErrors" :key="e" class="mute mono">{{ e }}</div>
          </div>
        </template>
      </template>

      <!-- 脚本：前置 / 后置 -->
      <template v-else-if="apis.reqTab === 4">
        <div class="segment">
          <button
            v-for="(s, i) in ['前置脚本', '后置脚本']"
            :key="s"
            type="button"
            :class="{ active: apis.scriptTab === i }"
            @click="apis.setScriptTab(i)"
          >
            {{ s }}
          </button>
        </div>
        <p class="notice">
          受限脚本（无 eval，支持 let/const/if、模板字符串）：<code>setRun('k', v)</code>
          <code>setEnv('k', v)</code> <code>getEnv('k')</code> <code>assertEq(a, b, msg)</code>
          <code>status()</code> <code>json()</code> <code>jsonPath('$.a.b')</code>
          <code>header('x')</code> <code>log(...)</code>
        </p>
        <EditorField :k="apis.scriptTab ? 'post' : 'pre'" label="脚本" :disabled="!designer" :min-height="220" />
      </template>

      <!-- 断言：结构化规则 + 脚本断言（P1·05：按基础检查 / 业务断言分组，组间可折叠） -->
      <template v-else>
        <!-- P1·05：断言页签工具区——试算入口 + 基础检查接管提示 -->
        <div class="row ruleTools">
          <button
            type="button"
            class="btn small"
            title="用最近一次响应试算全部启用规则（不发送请求、不写历史、不改变状态）"
            @click="onDryRun"
          >
            <AppIcon name="flask-conical" :size="14" />仅用当前响应试算
          </button>
          <span v-if="apis.basicChecksDisabled" class="mute">
            基础检查已由业务断言接管（响应区「断言结果」页签可恢复）
          </span>
        </div>
        <div class="tablebox">
          <table class="params">
            <thead>
              <tr>
                <th>启用</th>
                <th>类型</th>
                <th>表达式 / 名称</th>
                <th>运算符</th>
                <th>期望值</th>
                <th>说明</th>
                <th>
                  <button
                    v-if="designer"
                    type="button"
                    class="icon"
                    title="添加基础检查（状态码 / 耗时形态）"
                    @click="apis.addAssertRule()"
                  >
                    <AppIcon name="plus" :size="15" />
                  </button>
                </th>
              </tr>
            </thead>
            <!-- P1·05：基础检查组 -->
            <tbody>
              <tr class="groupRow">
                <td colspan="7">
                  <button type="button" class="link groupToggle" @click="basicOpen = !basicOpen">
                    <AppIcon :name="basicOpen ? 'chevron-down' : 'chevron-right'" :size="13" />
                    {{ assertGroupLabel('basic') }}（{{ ruleGroups.basic.length }}）
                  </button>
                </td>
              </tr>
              <template v-if="basicOpen">
                <tr v-for="e in ruleGroups.basic" :key="e.r.id">
                  <td>
                    <input
                      type="checkbox"
                      :checked="e.r.enabled !== false"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          enabled: ($event.target as HTMLInputElement).checked,
                        })
                      "
                    />
                  </td>
                  <td>
                    <select
                      :value="e.r.type"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          type: ($event.target as HTMLSelectElement).value as typeof e.r.type,
                        })
                      "
                    >
                      <option v-for="t in ruleTypes" :key="t.value" :value="t.value">
                        {{ t.label }}
                      </option>
                    </select>
                  </td>
                  <td>
                    <input
                      type="text"
                      class="mono"
                      placeholder="如 data.orderId / X-Trace-Id"
                      :value="e.r.expr"
                      :disabled="!designer || e.r.type === 'status' || e.r.type === 'time'"
                      @input="
                        apis.updateAssertRule(e.i, {
                          expr: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <select
                      :value="e.r.op"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          op: ($event.target as HTMLSelectElement).value as typeof e.r.op,
                        })
                      "
                    >
                      <option v-for="o in ruleOps" :key="o.value" :value="o.value">
                        {{ o.label }}
                      </option>
                    </select>
                  </td>
                  <td>
                    <input
                      type="text"
                      class="mono"
                      :value="e.r.expected"
                      :disabled="!designer || e.r.op === 'exists'"
                      @input="
                        apis.updateAssertRule(e.i, {
                          expected: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <input
                      type="text"
                      placeholder="说明"
                      :value="e.r.note ?? ''"
                      :disabled="!designer"
                      @input="
                        apis.updateAssertRule(e.i, {
                          note: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除断言"
                      @click="apis.delAssertRule(e.i)"
                    >
                      <AppIcon name="trash-2" :size="14" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!ruleGroups.basic.length">
                  <td colspan="7" class="mute">暂无基础检查规则（默认内置状态码 / 耗时 / 非空检查）</td>
                </tr>
              </template>
            </tbody>
            <!-- P1·05：业务断言组 -->
            <tbody>
              <tr class="groupRow">
                <td colspan="7">
                  <span class="row" style="gap: 8px">
                    <button type="button" class="link groupToggle" @click="bizOpen = !bizOpen">
                      <AppIcon :name="bizOpen ? 'chevron-down' : 'chevron-right'" :size="13" />
                      {{ assertGroupLabel('business') }}（{{ ruleGroups.business.length }}）
                    </button>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加业务断言（JSON Path 形态）"
                      @click="addBusinessRule"
                    >
                      <AppIcon name="plus" :size="15" />
                    </button>
                  </span>
                </td>
              </tr>
              <template v-if="bizOpen">
                <tr v-for="e in ruleGroups.business" :key="e.r.id">
                  <td>
                    <input
                      type="checkbox"
                      :checked="e.r.enabled !== false"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          enabled: ($event.target as HTMLInputElement).checked,
                        })
                      "
                    />
                  </td>
                  <td>
                    <select
                      :value="e.r.type"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          type: ($event.target as HTMLSelectElement).value as typeof e.r.type,
                        })
                      "
                    >
                      <option v-for="t in ruleTypes" :key="t.value" :value="t.value">
                        {{ t.label }}
                      </option>
                    </select>
                  </td>
                  <td>
                    <input
                      type="text"
                      class="mono"
                      placeholder="如 data.orderId / X-Trace-Id"
                      :value="e.r.expr"
                      :disabled="!designer || e.r.type === 'status' || e.r.type === 'time'"
                      @input="
                        apis.updateAssertRule(e.i, {
                          expr: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <select
                      :value="e.r.op"
                      :disabled="!designer"
                      @change="
                        apis.updateAssertRule(e.i, {
                          op: ($event.target as HTMLSelectElement).value as typeof e.r.op,
                        })
                      "
                    >
                      <option v-for="o in ruleOps" :key="o.value" :value="o.value">
                        {{ o.label }}
                      </option>
                    </select>
                  </td>
                  <td>
                    <input
                      type="text"
                      class="mono"
                      :value="e.r.expected"
                      :disabled="!designer || e.r.op === 'exists'"
                      @input="
                        apis.updateAssertRule(e.i, {
                          expected: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <input
                      type="text"
                      placeholder="说明"
                      :value="e.r.note ?? ''"
                      :disabled="!designer"
                      @input="
                        apis.updateAssertRule(e.i, {
                          note: ($event.target as HTMLInputElement).value,
                        })
                      "
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除断言"
                      @click="apis.delAssertRule(e.i)"
                    >
                      <AppIcon name="trash-2" :size="14" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!ruleGroups.business.length">
                  <td colspan="7" class="mute">
                    暂无业务断言：可在响应正文查看器选中路径点「生成断言」，或点组标题右侧 + 添加
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
        </div>
        <!-- P1·05：试算结果（只读列表；不发送请求 / 不写历史 / 不改任何状态） -->
        <div v-if="dryRunResult" class="tablebox dryRunBox">
          <div class="spread dryRunHead">
            <b>试算 · 不发送请求</b>
            <button type="button" class="link" @click="dismissTrial">收起试算结果</button>
          </div>
          <p class="mute dryRunNote">试算通过不代表真实执行：仅按最近一次响应对当前启用规则求值。</p>
          <p v-if="dryRunResult.warning" class="warn">{{ dryRunResult.warning }}</p>
          <table v-else class="params">
            <thead>
              <tr>
                <th>断言</th>
                <th>结果</th>
                <th>说明</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(a, ai) in dryRunResult.results" :key="ai">
                <td>{{ a.name }}</td>
                <td>
                  <span class="badge" :class="{ passBadge: a.pass, failBadge: !a.pass }">
                    {{ a.pass ? '通过' : '未通过' }}
                  </span>
                </td>
                <td class="mute">{{ a.detail ?? '' }}</td>
              </tr>
              <tr v-if="!dryRunResult.results.length">
                <td colspan="3" class="mute">没有可试算的启用规则</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="subLabel" style="margin-top: 12px">脚本断言（JavaScript）</div>
        <EditorField k="assert" label="断言脚本" :disabled="!designer" :min-height="130" />
      </template>
    </div>
  </section>

  <!-- 响应区（原型 section#response.col.res + response()） -->
  <DebugDivider v-show="!mobile && !apis.full" @resize="splitPercent = $event" />
  <section id="response" class="col res">
    <div v-if="mobile && responseOnly && !apis.full" class="mobileReturn row">
      <button class="btn" ref="mobileBack" @click="backToRequest"><AppIcon name="chevron-left" :size="14"/>返回请求</button>
      <span class="cut grow">{{ x.name }}</span>
      <SendButton />
    </div>
    <div class="spread reshead">
      <div class="row">
        <h2>响应</h2>
        <!-- V03：运行中 / 未发送 / 成功 / 失败 / 示例五态用不同图标与颜色区分（深浅主题各自变量） -->
        <span v-if="apis.loading" class="badge loadBadge">
          <AppIcon name="activity" :size="14" />运行中
        </span>
        <span v-else-if="!apis.liveRow" class="badge idleBadge">未发送</span>
        <template v-else>
          <span class="badge" :class="httpTone" role="status">
            <AppIcon v-if="httpTone === 'passBadge'" name="circle-check" :size="14" />
            {{ apis.statusBadge }}
          </span>
          <span class="transport">{{ transport }}</span>
          <span v-if="apis.responseMasked" class="transport" title="正文已隐藏敏感值，断言和原文件下载仍使用原文">已脱敏</span>
        </template>
        <span v-show="compactHeight && showSampleNotice" id="idle-target"></span>
        <span v-if="apis.liveRow && !apis.liveRow.fromExample" class="responseSource">
          {{ apis.liveRow.envName || '未记录环境' }} ·
          {{ apis.liveRow.execMode ? execModeLabel(apis.liveRow.execMode) : '未记录执行位置' }}
        </span>
        <!-- P0·02：断言结论徽章（传输状态旁的第二结论；未发送 / 运行中不显示） -->
        <span
          v-if="apis.liveRow && !apis.loading"
          class="badge assertBadge"
          :class="'ak-' + apis.assertKind"
          :title="'断言结论：' + apis.assertSummary"
        >{{ apis.liveRow.fromExample || !apis.liveRow.status || apis.liveRow.notSent ? '未执行断言' : apis.assertSummary.replace(/^模拟 · /, '') }}</span>
        <button
          v-if="!apis.streamResponse && (apis.loading || apis.liveRow)"
          type="button"
          class="metric"
          :title="elapsedTitle"
          @click="apis.toggleTiming()"
        >
          <AppIcon name="clock-3" :size="14" />{{ apis.elapsed }} ms
        </button>
        <span v-else-if="!apis.streamResponse && !compactHeight" class="metric">
          <AppIcon name="clock-3" :size="14" />—
        </span>
        <span
          v-else-if="apis.liveRow || apis.loading"
          class="metric liveElapsed"
          :title="apis.loading ? '实时耗时（接收中）' : '总耗时'"
        >
          <AppIcon name="clock-3" :size="14" />{{ apis.elapsed }} ms
        </span>
        <span v-if="!showSampleNotice || !compactHeight" class="metric"><AppIcon name="database" :size="14" />{{ apis.sizeLabel }}</span>
      </div>
      <div class="row tools">
        <DropdownMenu
          v-if="exampleItems.length"
          :items="exampleItems"
          @select="(k) => apis.previewExample(k.slice(3))"
        >
          <button type="button" class="plain" title="查看保存的响应示例">
            <AppIcon name="book-open" :size="15" />示例
            <em>{{ exampleItems.length }}</em>
          </button>
        </DropdownMenu>
        <button
          v-if="apis.canAct('example')"
          type="button"
          class="plain"
          :title="saveExampleTitle"
          :disabled="!canSaveExample"
          @click="openSaveExample"
        >
          <AppIcon name="bookmark-plus" :size="15" /><span class="desk">存为示例</span>
        </button>
        <button
          v-if="!apis.streamResponse && (apis.liveRow || apis.loading)"
          type="button"
          class="icon"
          :class="{ accent: apis.timing }"
          title="耗时分析"
          aria-label="耗时分析"
          @click="apis.toggleTiming()"
        >
          <AppIcon name="chart-no-axes-column" :size="16" />
        </button>
        <button
          v-if="apis.canAct('expand')"
          type="button"
          class="icon"
          ref="expandButton"
          :aria-expanded="apis.full"
          :title="apis.full ? '还原响应' : '展开响应'"
          :aria-label="apis.full ? '还原响应' : '展开响应'"
          @click="apis.toggleExpand()"
        >
          <AppIcon :name="apis.full ? 'minimize-2' : 'maximize-2'" :size="16" />
        </button>
      </div>
    </div>

    <!-- P0·02：assert-fail 失败摘要条（固定显示在响应正文区上方，点击切回正文页签；运行中隐藏） -->
    <div
      v-if="!apis.loading && assertFailLines.length"
      class="notice assertFailBar"
      role="button"
      tabindex="0"
      title="点击切换到响应正文页签"
      @click="apis.setResTab(0)"
      @keydown.enter="apis.setResTab(0)"
    >
      <b>断言失败（{{ assertFailLines.length }}）</b>
      <span v-for="(f, fi) in assertFailLines" :key="fi" class="failLine">{{ f }}</span>
    </div>

    <div class="resbody">
      <div class="col responseView">
        <div class="tabs">
          <WorkbenchTabs panel="response-panel" label="响应" :tabs="apis.resTabDefs"
            :active="apis.resTab" @select="apis.setResTab" />
          <span class="grow"></span>
          <div class="row tools">
            <DropdownMenu
              v-if="!apis.resTab && !apis.streamResponse && apis.canAct('format')"
              :items="formatItems"
              @select="(k) => apis.setPretty(k === 'json')"
            >
              <button type="button" class="extra" title="显示格式">
                <AppIcon name="braces" :size="14" />{{ apis.pretty ? 'JSON' : 'Text' }}
                <AppIcon name="chevron-down" :size="12" />
              </button>
            </DropdownMenu>
            <span class="line extra"></span>
            <button
              v-if="apis.canAct('copy')"
              type="button"
              class="icon"
              title="复制响应"
              aria-label="复制响应"
              @click="apis.copyResponse()"
            >
              <AppIcon name="copy" :size="15" />
            </button>
            <button
              v-if="apis.canAct('download')"
              type="button"
              class="icon"
              :title="isTruncated ? '下载响应预览（仅保存已收到的部分）' : '下载响应'"
              :aria-label="isTruncated ? '下载响应预览' : '下载响应'"
              @click="apis.downloadResponse()"
            >
              <AppIcon name="download" :size="15" />
            </button>
          </div>
        </div>

        <details class="responseModels">
          <summary>响应模型 · {{ boundStatusList.length ? boundResponseSummary : '未绑定' }}</summary>
          <p v-if="responseFields" role="status">{{ responseFields }}</p>
          <div class="row" style="gap: 6px; padding: 4px 2px; flex-wrap: wrap">
          <select
            class="field"
            style="width: 88px"
            aria-label="响应绑定状态码"
            :value="respBindStatus"
            @change="respBindStatus = ($event.target as HTMLSelectElement).value"
          >
            <option v-for="s in statusOptions" :key="s" :value="s">{{ s }}</option>
          </select>
          <select
            class="field"
            style="width: 140px"
            :disabled="!designer || (team && (writing || !models.length))"
            aria-label="响应绑定模型"
            :value="respModelId"
            @change="onBindModel('response', respBindStatus, $event)"
          >
            <option value="">{{ team && !models.length ? '暂无模型' : '不绑定' }}</option>
            <option v-for="m in models" :key="m.id" :value="m.id">{{ m.name }}</option>
          </select>
          <RouterLink v-if="team && respModelId" class="link" :to="{ path: '/models', query: { ...returnTarget, id: respModelId } }">查看模型</RouterLink>
          <RouterLink v-if="team && designer && !models.length" class="link" :to="{ path: '/models', query: { ...returnTarget, tool: 'create' } }">新建模型</RouterLink>
          <span v-if="boundStatusList.length" class="mute">已绑定：{{ boundResponseSummary }}</span>
        </div>

        </details>
        <div v-if="(x.examples ?? []).length" class="exampleBar">
          <span class="mute">已保存示例：</span>
          <span v-for="ex in x.examples" :key="ex.id" class="exampleChip">
            <button type="button" class="link" @click="apis.previewExample(ex.id)">
              {{ ex.name }}
            </button>
            <span v-if="x.defaultExampleId === ex.id" class="tag" title="默认示例（文档 / 导出优先使用）">
              默认
            </span>
            <button
              v-else-if="designer"
              type="button"
              class="icon"
              title="设为默认示例"
              @click="apis.setDefaultExample(ex.id)"
            >
              <AppIcon name="star" :size="12" />
            </button>
            <button
              type="button"
              class="icon"
              title="删除示例"
              @click="apis.removeExample(ex.id)"
            >
              <AppIcon name="x" :size="12" />
            </button>
          </span>
        </div>
        <!-- F07 / D09：重定向中间跳转链与最终响应区分展示 -->
        <div v-if="redirectHops.length" class="notice redirectBar">
          <b>重定向链（{{ redirectHops.length }} 跳中间 3xx）</b>
          <span v-for="(h, i) in redirectHops" :key="i" class="hop">
            <span class="hopStatus">{{ h.status }}</span>
            <code>{{ h.method }} {{ maskRedirectUrl(h.url) }}</code>
            <span v-if="h.location" class="mute">→ {{ maskRedirectUrl(h.location) }}</span>
            <span v-if="h.removedHeaders?.length" class="mute">
              · 已移除 {{ h.removedHeaders.join(', ') }}
            </span>
          </span>
          <span v-if="maskedFinalUrl" class="mute">最终响应：{{ maskedFinalUrl }}</span>
        </div>

        <!-- F14：响应被截断时显示完整下载入口（独立通道，不写入响应快照 / 历史） -->
        <div v-if="isTruncated && !apis.streamResponse" class="notice dlFullBar">
          <b>响应正文已超过预览上限并截断</b>
          <span class="mute">
            下载响应预览只保存已收到的部分。{{ apis.downloadBlockReason }}
          </span>
          <button
            type="button"
            class="btn small"
            :disabled="!!apis.downloadBlockReason || apis.fullDownload.status === 'running'"
            @click="apis.downloadFullResponse()"
          >
            <AppIcon name="download" :size="13" />{{
              downloadState.status === 'running' ? '重新请求中…' : '重新请求完整内容'
            }}
          </button>
          <span
            v-if="downloadState.message"
            class="dlState"
            :class="{ dlErr: downloadState.status === 'error', dlOk: downloadState.status === 'done' }"
          >
            {{ downloadState.message }}
          </span>
        </div>

        <!-- A08：未发送时明确标注示例数据来源；流式协议没有真实事件时显示空态说明 -->
        <Teleport v-if="showSampleNotice" :disabled="!compactHeight" to="#idle-target" defer>
        <div class="notice sampleNotice">
          <template v-if="apis.stream || apis.streamResponse">发送或订阅后，事件流将在此显示。</template>
          <template v-else>
            发送后可查看实际响应。
            <button v-if="!team || savedExample" class="link" type="button" :aria-expanded="showSample" aria-controls="response-panel"
              @click="showSample = !showSample">{{ showSample ? '收起' : '查看' }}{{ team ? '定义示例' : '内置示例' }}</button>
          </template>
        </div>
        </Teleport>
        <div class="codebox" role="tabpanel" id="response-panel" tabindex="0"
          :aria-labelledby="'response-panel-tab-' + apis.resTab">
          <template v-if="!showSampleNotice || showSample">
          <div v-if="apis.loading && !apis.streamResponse" class="empty">请求中…</div>
          <!-- 响应头（失败时仍可查看已收到的头） -->
          <div v-else-if="apis.resTab === 1" class="tablebox">
            <table>
              <thead>
                <tr>
                  <th>响应头</th>
                  <th>值</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="[k, v] in apis.responseHeaders" :key="k">
                  <td>{{ k }}</td>
                  <td>{{ v }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <!-- Cookies -->
          <div v-else-if="apis.resTab === 2" class="tablebox">
            <table>
              <thead>
                <tr>
                  <th>名称</th>
                  <th>值</th>
                  <th>属性</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="c in apis.responseCookies" :key="c.name">
                  <td>{{ c.name }}</td>
                  <td class="mono">{{ c.value }}</td>
                  <td class="mute">{{ c.attrs }}</td>
                </tr>
                <tr v-if="!apis.responseCookies.length">
                  <td colspan="3" class="mute">本次响应未设置 Cookie</td>
                </tr>
              </tbody>
            </table>
          </div>
          <!-- 断言结果 -->
          <div v-else-if="apis.resTab === 3" class="tablebox">
            <!-- P1·05：基础检查被业务断言接管说明条 + 恢复入口 -->
            <div v-if="apis.basicChecksDisabled" class="notice basicTakenOver">
              基础检查已由业务断言接管（状态码 / 耗时 / 非空不再单独执行）
              <button type="button" class="link" @click="apis.restoreBasicChecks()">
                恢复基础检查
              </button>
            </div>
            <div v-if="apis.liveRow?.scriptError" class="notice failcard">
              <strong>脚本错误</strong>
              <p>{{ apis.liveRow.scriptError }}</p>
            </div>
            <div
              v-if="liveLogLines.length"
              class="scriptLogs"
            >
              <b>脚本日志</b>
              <div v-for="(parts, li) in liveLogLines" :key="li" class="logLine">
                <template v-for="(part, pi) in parts" :key="pi">
                  <JsonViewer v-if="part.json !== undefined" :value="part.json" />
                  <pre v-else class="logText">{{ part.text }}</pre>
                </template>
              </div>
            </div>
            <table>
              <thead>
                <tr>
                  <th>断言</th>
                  <th>结果</th>
                  <th>说明</th>
                  <th>来源</th>
                </tr>
              </thead>
              <!-- P1·05：结果同样按基础检查 / 业务断言分组显示 -->
              <tbody>
                <tr class="groupRow">
                  <td colspan="4">
                    <button type="button" class="link groupToggle" @click="basicOpen = !basicOpen">
                      <AppIcon :name="basicOpen ? 'chevron-down' : 'chevron-right'" :size="13" />
                      {{ assertGroupLabel('basic') }}（{{ assertResultGroups.basic.length }}）
                    </button>
                  </td>
                </tr>
                <template v-if="basicOpen">
                  <tr v-for="(a, ai) in assertResultGroups.basic" :key="'b' + ai">
                    <td>
                      {{ a.name }}
                      <span v-if="a.stale" class="tag staleTag" title="规则在本次执行后修改过，结果基于上次规则">基于上次规则</span>
                    </td>
                    <td>
                      <span class="badge" :class="{ passBadge: a.pass, failBadge: !a.pass }">
                        {{ a.pass ? '通过' : '未通过' }}
                      </span>
                    </td>
                    <td class="mute">{{ a.detail ?? '' }}</td>
                    <td class="mute">{{ assertSourceLabel(a.source) }}</td>
                  </tr>
                  <tr v-if="!assertResultGroups.basic.length">
                    <td colspan="4" class="mute">无基础检查结果（未发送，或已由业务断言接管）</td>
                  </tr>
                </template>
              </tbody>
              <tbody>
                <tr class="groupRow">
                  <td colspan="4">
                    <button type="button" class="link groupToggle" @click="bizOpen = !bizOpen">
                      <AppIcon :name="bizOpen ? 'chevron-down' : 'chevron-right'" :size="13" />
                      {{ assertGroupLabel('business') }}（{{ assertResultGroups.business.length }}）
                    </button>
                  </td>
                </tr>
                <template v-if="bizOpen">
                  <tr v-for="(a, ai) in assertResultGroups.business" :key="'z' + ai">
                    <td>
                      {{ a.name }}
                      <span v-if="a.stale" class="tag staleTag" title="规则在本次执行后修改过，结果基于上次规则">基于上次规则</span>
                    </td>
                    <td>
                      <span class="badge" :class="{ passBadge: a.pass, failBadge: !a.pass }">
                        {{ a.pass ? '通过' : '未通过' }}
                      </span>
                    </td>
                    <td class="mute">{{ a.detail ?? '' }}</td>
                    <td class="mute">{{ assertSourceLabel(a.source) }}</td>
                  </tr>
                  <tr v-if="!assertResultGroups.business.length">
                    <td colspan="4" class="mute">无业务断言结果（未配置或未执行）</td>
                  </tr>
                </template>
              </tbody>
            </table>
          </div>
          <!-- 执行失败（网络 / CORS / 超时 / 取消），docs/02 §1 要求标注失败阶段 + 建议，不静默换路 -->
          <!-- 流式协议已收到帧时优先展示时间线，帧为空才显示失败卡 -->
          <div
            v-else-if="hasFailure && apis.resTab === 0 && (!apis.streamResponse || !apis.streamFrames.length)"
            class="notice failcard"
          >
            <strong>{{ apis.liveErrorPhase || '请求失败' }}</strong>
            <p>{{ apis.liveError }}</p>
            <p class="mute">建议：{{ failAdvice }}</p>
          </div>
          <!-- 原始 -->
          <pre v-else-if="apis.resTab === 4" class="raw">{{ rawText }}</pre>
          <!-- 事件流（SSE / WS / A2A；HTTP 响应自动识别为 SSE 时同样实时展示） -->
          <StreamViewer
            v-else-if="apis.streamResponse"
            :frames="apis.streamFrames"
            :sse="x.m === 'SSE' || !!apis.liveRow?.sse"
            :streaming="apis.loading"
            :truncated="isTruncated"
            :download-state="downloadState"
            :download-block-reason="apis.downloadBlockReason"
            @download="apis.downloadFullResponse()"
          />
          <!-- 响应体：图片预览 / JSON pretty / 纯文本 -->
          <div v-else-if="isImageResponse" class="imgPreview">
            <img :src="mediaUrl" alt="响应图片预览" />
          </div>
          <JsonViewer
            v-else-if="apis.pretty"
            :value="sampleObj"
            :assertable="designer"
            @assert="onJsonAssert"
          />
          <pre v-else class="raw">{{ rawText }}</pre>
          </template>
        </div>
      </div>

      <TimingChart
        v-if="apis.timing && !apis.streamResponse && (apis.liveRow || apis.loading)"
        :elapsed="apis.elapsed"
        :segments="apis.timingSegments"
        @collapse="apis.toggleTiming()"
      />
    </div>
  </section>

  </div>
  <!-- P1·08：存为示例内联弹层（不新建组件文件；v-if 控制的覆盖层） -->
  <div
    v-if="showSaveExample"
    class="inlineOverlay"
    @click.self="showSaveExample = false"
    @keydown.esc.stop.prevent="showSaveExample = false"
  >
    <div class="dialog saveDialog" role="dialog" aria-modal="true" aria-label="存为响应示例">
      <div class="spread">
        <h2>存为响应示例</h2>
        <button type="button" class="icon" title="关闭" aria-label="关闭" @click="showSaveExample = false">
          <AppIcon name="x" :size="16" />
        </button>
      </div>
      <p v-if="liveSimulated" class="notice">本次响应来自模拟执行，示例将标记为模拟生成。</p>
      <label class="saveField">
        <span class="subLabel">示例名称</span>
        <input
          v-model="exampleNameInput"
          class="field"
          type="text"
          placeholder="业务化命名，如：已支付订单 · 含商品与支付信息"
          aria-label="示例名称"
        />
      </label>
      <label class="inlineOpt">
        <input v-model="exampleAsDefault" type="checkbox" />设为默认示例（文档 / 导出优先使用）
      </label>
      <!-- P1·08：来源与状态预览（只读行） -->
      <div v-if="saveExamplePreview" class="savePreview">
        <span class="mute">来源与状态预览：</span>
        <span class="tag">{{ saveExamplePreview.source }}</span>
        <span class="tag">HTTP {{ saveExamplePreview.status }}</span>
        <span class="tag">环境：{{ saveExamplePreview.envName }}</span>
        <span class="tag">采集：{{ saveExamplePreview.at }}</span>
      </div>
      <div class="actions">
        <button type="button" class="btn" @click="showSaveExample = false">取消</button>
        <button type="button" class="btn" @click="confirmSaveExample">保存示例</button>
      </div>
    </div>
  </div>
  </template>
  </template>
</template>

<!-- 样式缺口：执行位置下拉紧凑宽度（全局 .field 为 100% 块宽）+ 失败阶段卡红色强调 -->
<style scoped>
.endpointNav { display:flex; flex:none; align-items:center; gap:22px; padding:0 var(--pad); height:45px; border-bottom:1px solid var(--line); overflow-x:auto; }
.endpointNav button { display:flex; align-items:center; gap:4px; white-space:nowrap; color:var(--text); height:100%; padding:0 2px; border-bottom:2px solid transparent; }
.endpointNav button[aria-current], .endpointNav button:hover { color:var(--accent); }
.endpointNav button[aria-current] { border-color:var(--accent);font-weight:650; }
.endpointNav .backList {
  justify-content: center;
  color: var(--muted);
  border: 0;
  border-radius: 6px;
  flex: none;
  width: 28px;
  height: 28px;
  margin-inline: -6px -8px;
}
.endpointNav .backList:hover, .endpointNav .backList:focus-visible {
  background: var(--soft);
  color: var(--ink);
}
.endpointNav .quickDebug {height:28px;padding:0 12px;background:var(--light);color:var(--accent);border-radius:6px;border:0}
@media(max-height:680px){.endpointNav{height:36px}}
@media(max-width:760px){.endpointNav{gap:13px}.endpointNav .downloadDoc span,.endpointNav .quickDebug{display:none}}

.executionSummary { display: none; }
.execution {
  display: flex;
  align-items: center;
  border: 1px solid var(--edge);
  border-radius: 8px;
  height: 44px;
}
.execution .field {
  width: clamp(108px, 9vw, 136px);
  font-size: 13px;
  border: none;
  background-color: transparent;
  padding-inline: 8px;
  min-width: 0;
  text-overflow: ellipsis;
}
.execution .execmode { border-left: 1px solid var(--line); border-radius: 0; }
.responseSource { color: var(--ink); font-size: 13px; overflow-wrap: anywhere; }
.reshead, .reshead > .row, .title, .title > .row { flex-wrap: wrap; }
.reshead { height: auto; min-height: 54px; padding-block: 6px; gap: 6px; }
.reshead > .row { gap: 6px 12px; }
.title { gap: 8px; }
.title h1:focus { outline: 2px solid var(--accent); }
.sampleNotice .link { min-height: 28px; }
@media (max-width: 760px) {
  .sampleNotice .link { min-height: 40px; }
}
.failcard strong {
  color: var(--red);
}
.failcard p {
  margin: 6px 0 0;
}
.resolveHint {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 4px 10px 8px;
  font-size: 12px;
}
.resolveHint code {
  word-break: break-all;
}
.resolveHint .warn {
  color: var(--orange, #d97706);
}
.inlineOpt {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  white-space: nowrap;
}
.subLabel {
  font-size: 12px;
  color: var(--mute);
  margin-bottom: 4px;
}
.fileBtn {
  cursor: pointer;
}
.exampleBar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 6px 10px;
  font-size: 12px;
  border-bottom: 1px solid var(--edge);
}
.exampleChip {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 1px 4px;
  border-radius: 5px;
  background: var(--hover, rgba(127, 127, 127, 0.1));
}
.scriptLogs {
  padding: 8px 10px;
  font-size: 12px;
  border-bottom: 1px solid var(--edge);
  overflow-x: auto;
}
.scriptLogs pre {
  margin: 2px 0;
  white-space: pre-wrap;
  word-break: break-all;
}
.logLine {
  margin: 2px 0;
}
.logLine :deep(.code) {
  padding: 4px 0;
  font-size: 12px;
}
.logLine :deep(.jsonPlain) {
  padding: 4px 0;
  font-size: 12px;
}
.passBadge {
  color: var(--green, #16a34a);
}
.loadBadge {
  color: var(--accent, #2563eb);
}
.idleBadge {
  color: var(--muted, #6b7280);
}
.failBadge {
  color: var(--red, #dc2626);
}
.sampleBadge {
  color: var(--orange, #d97706);
}
.sampleNotice {
  color: var(--text);
}
.imgPreview {
  padding: 12px;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  overflow: auto;
  max-height: 100%;
}
.imgPreview img {
  max-width: 100%;
  height: auto;
  border-radius: 6px;
}
/* W10 / F04：本地 / 在线状态徽标与在线上下文 */
.dsBadge.st-bound {
  color: var(--green, #16a34a);
}
.dsBadge.st-remote-updated {
  color: var(--orange, #d97706);
}
.dsBadge.st-pending {
  color: var(--accent, #2563eb);
}
.dsBadge.st-local-only,
.dsBadge.st-unbound {
  color: var(--muted, #6b7280);
}
.onlineAct {
  font-size: 12px;
  color: var(--accent, #2563eb);
}
.secretNotice,
.modeWarn,
.modeHint,
.redirectBar,
.dlFullBar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
}
.modeWarn {
  color: var(--red, #dc2626);
}
.modeHint {
  color: var(--orange, #d97706);
}
.secretNotice {
  color: var(--orange, #d97706);
}
/* F07：重定向链 */
.redirectBar .hop {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 6px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--bg);
  font-size: 11px;
  max-width: 100%;
  overflow: hidden;
}
.redirectBar .hopStatus {
  font-weight: 600;
  color: var(--orange, #d97706);
}
.redirectBar code {
  font-family: var(--mono);
  word-break: break-all;
}
/* F14：完整下载状态 */
.dlFullBar .dlState {
  color: var(--muted, #6b7280);
}
.dlFullBar .dlState.dlErr {
  color: var(--red, #dc2626);
}
.dlFullBar .dlState.dlOk {
  color: var(--green, #16a34a);
}
/* P0·02：断言结论徽章（pass 绿 / assert-fail 橙 / unchecked 灰 / net-fail 红 / sim 紫） */
.assertBadge {
  font-weight: 500;
}
.assertBadge.ak-pass {
  color: var(--green, #16a34a);
}
.assertBadge.ak-assert-fail {
  color: var(--orange, #d97706);
}
.assertBadge.ak-unchecked {
  color: var(--muted, #6b7280);
}
.assertBadge.ak-net-fail {
  color: var(--red, #dc2626);
}
.assertBadge.ak-sim {
  color: var(--purple, #8341c6);
}
/* P0·02：断言失败摘要条（点击切回正文页签） */
.assertFailBar {
  cursor: pointer;
  color: var(--orange, #d97706);
  margin: 0 var(--pad, 16px) 8px;
}
.assertFailBar .failLine {
  display: block;
}
/* P1·05：断言规则 / 结果分组与试算区 */
.ruleTools {
  gap: 10px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.groupRow td {
  padding-block: 4px;
}
.groupToggle {
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.staleTag {
  margin-left: 6px;
  color: var(--orange, #d97706);
}
.dryRunBox {
  margin-top: 10px;
}
.dryRunHead {
  align-items: center;
  margin-bottom: 4px;
}
.dryRunNote {
  margin: 4px 0 8px;
}
.basicTakenOver {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
/* P0·03：团队版本 / 成员文档低调文本（完整说明放 title） */
.dimState {
  font-size: 12px;
  color: var(--muted, #6b7280);
  white-space: nowrap;
}
/* P1·04：返回这次运行提示条 */
.returnRunBar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
/* P1·08：存为示例内联弹层 */
.inlineOverlay {
  position: fixed;
  inset: 0;
  background: #0b153455;
  z-index: 50;
  display: grid;
  place-items: center;
  backdrop-filter: blur(3px);
  padding: 15px;
}
.saveDialog {
  width: min(460px, 94vw);
}
.saveField {
  display: block;
  margin: 6px 0 10px;
}
.savePreview {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 10px;
  font-size: 12px;
}
/* P2·11：地址块变量来源折叠按钮（有未解析警告时高亮） */
.varsToggle.warn {
  color: var(--orange, #d97706);
}
.varsDetail code {
  word-break: break-all;
}
.reshead > .row { min-width:0; flex-wrap:wrap; }
.req { container-type:inline-size; padding-block:14px 10px; min-width:0; }
.req .title { display:grid; grid-template-columns:minmax(0,1fr) auto; margin-bottom:10px; }
.req .title > .row { min-width:0; flex-wrap:nowrap; }
.title h1 { flex:0 1 auto; }
.stateControl { font-size:13px; background:var(--soft); border-radius:6px; }
.stateControl .warn { color:var(--orange); }
.saveDetails, .varsDetail { background:var(--soft); padding:12px; border-radius:8px; overflow-wrap:anywhere; line-height:1.7; }
.saveDetails { margin-bottom:12px; }
.saveDetails .row { flex-wrap:wrap; }
.hostLine { gap:8px; padding:5px 0 0; font-size:13px; color:var(--muted); }
.hostLine .cut { min-width:0; flex:0 1 auto; max-width:55%; }
.hostLine .link { min-height:30px; }
.hostLine .configureBase { padding:0 8px; gap:5px; background:var(--light); border-radius:6px; font-weight:600; }
.hostLine .configureBase:hover { box-shadow:inset 0 0 0 1px var(--accent); }
.historyOpener { margin-left:auto; }
.varsDetail code { flex:1 0 90%; white-space:pre-wrap; }
.requestHistory { margin:0 0 0 auto; width:min(480px,100%); height:100dvh; max-height:100dvh; max-width:100%; border:0; background:var(--bg); color:var(--ink); padding:0; }
.requestHistory::backdrop { background:rgb(18 31 54 / 32%); }
.requestHistory > div { min-height:100%; padding:20px; }
.sampleNotice { margin-block:4px; padding:6px 12px; color:var(--muted); }
.responseView:has(.sampleNotice) .responseModels { order:1; }
.responseView:has(.sampleNotice) .codebox { order:2; }
@container (width < 540px) { .req .reqbody { height:165px; } }
@media (max-height:599px) {
  .req { padding-block:8px; }
  .req .title { margin-bottom:6px; }
  .req .reqbody { margin-top:5px; }
  .reshead .sampleNotice { margin:0; padding:0; background:transparent; }
  .reshead { min-height:44px; padding-block:4px; }
}
@media (max-height:500px) {
  .req .reqbody { height:96px; }
  .req > .tabs { height:36px; }
}
.responseModels { font-size:13px; color:var(--muted); margin-block:4px; }
.responseModels summary { cursor:pointer; padding-block:4px; }
.reqbody { resize:vertical; max-height:60dvh; height:clamp(130px,20vh,255px); min-height:84px; }
@container (width < 680px) {
  .req .title { grid-template-columns:minmax(0,1fr); gap:4px; }
  .req .title > .row:last-child { justify-content:flex-end; }
  .stateControl { margin-right:auto; }
  .urlrow { flex-wrap:wrap; gap:6px; }
  .urlrow :deep(.url) { flex-basis:100%; }
  .executionSummary { display:inline-flex; min-height:44px; flex:1; white-space:normal; }
  .execution { display:none; flex-basis:100%; min-width:0; order:3; }
  .execution.visible { display:flex; }
  .execution .field { width:50%; height:100%; }
  .hostLine .cut { flex:1; max-width:none; }
  .hostLine .link { min-height:40px; }
}
@container (width < 510px) {
  .hostLine:has(.configureBase) { row-gap:0; }
  .hostLine:has(.configureBase) .cut { flex-basis:calc(100% - 158px); }
  .hostLine .varsToggle { white-space:normal; text-align:left; }
}
.resbody {
  gap: 14px;
  padding-bottom: 12px;
}
.draftDot {color:var(--orange);font-size:10px}
.debugPane {display:flex;flex-direction:column;flex:1;min-height:0;min-width:0}
.debugPane .req {padding-block:8px 0;max-height:65%;overflow:auto;display:flex;flex-direction:column}
.debugPane .req > :not(.reqbody){flex-shrink:0}
.debugPane .req .title {margin-bottom:6px}
.debugPane .req .reqbody{resize:none;height:auto;max-height:23vh;min-height:62px;margin-top:4px}
.debugPane .req.manualSplit {max-height:none}
.debugPane .manualSplit .reqbody {max-height:none;flex:1}
.debugPane .req > .tabs {height:36px;margin-top:0}
.debugScope {overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:180px}
.debugPane .res {border:0;min-height:0;overflow:auto;flex:1}
.debugPane.expanded .req {display:none}
.debugPane .reshead {min-height:40px;height:auto;gap:6px;padding-block:4px;flex-wrap:wrap}
.debugPane .reshead > .row {gap:5px 10px}
.debugPane .reshead > .tools {margin-left:auto;gap:4px}
.transport {font-size:12px;color:var(--muted)}
.warnBadge {color:var(--orange)}
.debugPane .responseView > .tabs {height:34px;min-height:34px;margin-bottom:3px}
.debugPane .responseModels {order:3;flex:none;margin-block:0}
.debugPane .resbody {padding-bottom:4px}
.debugPane .codebox {min-height:76px}
.debugPane .assertFailBar {display:flex;gap:8px;padding:4px 10px;margin-block:0;max-height:64px;overflow:auto;flex:none}
.debugPane .assertFailBar b {white-space:nowrap}
.debugPane .assertFailBar .failLine {margin:0}
.debugPane .varsDetail {padding:6px 10px}
.addressParts {overflow-wrap:anywhere}
@media (min-width:768px) and (max-height:830px) {
  .debugPane:not(.expanded) .req:not(.manualSplit){max-height:44%}
  .debugPane .req .reqbody {max-height:132px}
  .debugPane .req .reqbody:focus-within {flex-shrink:0}
  .debugPane .reshead .tools {gap:2px}
  .debugPane .req:has(.varsDetail, .stateControl[aria-expanded=true], > .notice, .reqbody:focus-within):not(.manualSplit){max-height:70%}
  .debugPane .req.manualSplit .reqbody {max-height:none}
  .debugPane .req .urlrow :deep(.url),.debugPane .req .urlrow :deep(.send > button) {height:38px}
  .debugPane .hostLine {padding:0}
  .debugPane .req .title {margin-bottom:4px}
  .debugPane .reshead .desk {display:none}
  .debugPane .reshead > .row {gap:4px 7px}
  .debugPane .reshead .badge {padding:3px 5px}
  .debugPane .reshead h2 {font-size:14px}
  .debugPane .responseView :deep(.jsonBar) {padding-block:2px;gap:6px}
  .debugPane .responseView :deep(.jsonRow) {line-height:20px}
}
.debugPane.mobile .req {max-height:none;flex:1;overflow:auto;padding-bottom:8px}
.debugPane.mobile .req .reqbody {height:auto;max-height:none;flex:1;min-height:175px}
.debugPane.mobile.responseOnly .req,.debugPane.mobile:not(.responseOnly,.expanded) .res {display:none}
.mobileReturn {padding:6px var(--pad);gap:8px;border-bottom:1px solid var(--line)}
.mobileReturn .btn {min-height:40px}
.debugPane.mobile .res {overflow:auto}
.debugPane.mobile .resbody {flex:1;min-height:260px}
.debugPane.mobile .responseView {flex:1;min-height:215px}
.debugPane.mobile .codebox {max-height:none}
.debugPane.mobile .reshead > .row {gap:4px 8px}
.debugPane.mobile .reshead .tools {margin-left:0}
.debugPane.mobile .reshead .tools > button {min-height:36px;min-width:36px}
.debugPane.mobile .responseView :deep(.jsonBar) {gap:4px 12px}
.debugPane.mobile .responseView :deep(.jsonBar .link) {min-height:36px}
.debugPane.mobile .responseView :deep(.jsonBar input) {height:34px}
.debugPane.mobile .responseView :deep(.jsonPath) {min-width:96px;flex:1 1 156px}
.debugPane.mobile .responseView :deep(.jsonFilter) {width:120px}
.debugPane.mobile .req .title > .row:last-child {justify-content:space-between}
.debugPane.mobile .req .title h1 {min-width:0}
</style>
