<script setup lang="ts">
/**
 * 新建 / 编辑协议配置弹层（原型 launcher → newForm → commitForm 的弹层化合并）
 * 模式一：手动选协议 → 填表单（原有）
 * 模式二：点「从 cURL / 文件导入」→ 粘贴 / 选文件 / 拖拽 → 解析（实时格式识别、行内报错）
 *         → 多结果单选列表（可「全部导入」直接并入集合）→ 应用到表单继续编辑
 * 导入面板在 kind===HTTP 时完整可用；非 HTTP 协议导入结果只保留基础字段。
 * P1·07：按协议标注运行能力（可在网页运行 / 网页可编辑，桌面运行 / 仅可预览）；
 * gRPC 分字段（主机 / 端口 / TLS / 服务定义）拼出 grpc:// 或 grpcs:// 目标地址，
 * 不再与 HTTP 环境基址 {{baseUrl}} 拼接；桌面专属协议在网页端主按钮为「保存定义」。
 */
import { debugAddress } from '@/utils/debugAddress'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import { useApis, type CreatePayload } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import {
  defaults,
  groups,
  httpMethods,
  methods,
  protocols,
  protocolName,
  type ApiItem,
  type HttpMethod,
  type ProtoConfig,
  type ProtoKind,
} from '@/mocks/apis'
import { parseCurl, looksLikeCurl } from '@/formats/curl'
import { parsePostman, looksLikePostman } from '@/formats/postman'
import { parseHar, looksLikeHar } from '@/formats/har'
import { parseOpenApi } from '@/formats/openapi'

/** 编辑态种子（store.configure 注入） */
interface InitialForm {
  name: string
  endpoint: string
  verb: HttpMethod
  group: number
  auth: string
  config: ProtoConfig
}

const props = defineProps<{
  /** 协议种类；未给时先显示协议选择器 */
  kind?: ProtoKind
  /** 编辑协议配置模式 */
  editing?: boolean
  onlineFolders?: string[]
  startCurl?: boolean
  canName?: boolean
  initial?: InitialForm
  onReload?: () => Promise<string | undefined>
  onSubmit: (p: CreatePayload) => void | Promise<boolean | void>
}>()

const apis = useApis()
const project = useProject()
const session = useSession()
const ui = useUi()

/* ---------------- 原有状态 ---------------- */
const kind = ref<ProtoKind>(props.kind ?? 'HTTP')
const picked = ref(props.kind !== undefined)
const name = ref(props.initial?.name ?? '')
const endpoint = ref(props.initial?.endpoint ?? '')
const verb = ref<HttpMethod>(props.initial?.verb ?? 'GET')
const group = ref(props.initial?.group ?? 0)
const auth = ref(props.initial?.auth ?? '无需认证')
const warning = ref('')

/** 导入模式额外携带的 ApiItem 草稿（headers / body / params / token 等） */
const importedApi = ref<Partial<ApiItem> | null>(null)

/* ---------------- 协议配置字段 ---------------- */
function seed(k: ProtoKind): ProtoConfig {
  return { ...defaults[k as keyof typeof defaults], ...props.initial?.config }
}
const transport = ref(String(seed(kind.value).transport ?? ''))
const version = ref(String(seed(kind.value).version ?? ''))
const command = ref(String(seed(kind.value).command ?? ''))
const args = ref(String(seed(kind.value).args ?? ''))
const skill = ref(String(seed(kind.value).skill ?? ''))
const streaming = ref(seed(kind.value).streaming ?? true)
const retry = ref(String(seed(kind.value).retry ?? 3000))
const event = ref(String(seed(kind.value).event ?? ''))
const channel = ref(String(seed(kind.value).channel ?? ''))
const ioPath = ref(String(seed(kind.value).path ?? ''))
const encoding = ref(String(seed(kind.value).encoding ?? 'text'))
const service = ref(String(seed(kind.value).service ?? ''))
const rpc = ref(String(seed(kind.value).rpc ?? ''))

/** gRPC 分字段输入（P1·07）：主机 / 端口 / TLS / 服务定义；编辑态从既有 grpc(s):// 地址反解 */
const grpcInit = /^(grpcs?):\/\/([^:/]+):(\d{1,5})$/i.exec(props.initial?.endpoint ?? '')
const grpcHost = ref(grpcInit?.[2] ?? '')
const grpcPort = ref(grpcInit?.[3] ?? '')
const grpcTls = ref(grpcInit?.[1]?.toLowerCase() === 'grpcs')
const grpcProto = ref(String(seed(kind.value).proto ?? ''))

/** 从协议选择器选定协议：重置 kind 并按默认配置重播种字段 */
function pickKind(k: ProtoKind): void {
  kind.value = k
  picked.value = true
  const c = seed(k)
  transport.value = String(c.transport ?? '')
  version.value = String(c.version ?? '')
  command.value = String(c.command ?? '')
  args.value = String(c.args ?? '')
  skill.value = String(c.skill ?? '')
  streaming.value = c.streaming ?? true
  retry.value = String(c.retry ?? 3000)
  event.value = String(c.event ?? '')
  channel.value = String(c.channel ?? '')
  ioPath.value = String(c.path ?? '')
  encoding.value = String(c.encoding ?? 'text')
  service.value = String(c.service ?? '')
  rpc.value = String(c.rpc ?? '')
  grpcHost.value = ''
  grpcPort.value = ''
  grpcTls.value = false
  grpcProto.value = String(c.proto ?? '')
}

/** MCP stdio 传输 */
const std = computed(() => kind.value === 'MCP' && transport.value === 'stdio')

/* ---------------- 运行能力标注（P1·07；口径与 exec 域一致） ---------------- */
/** 桌面专属协议：依赖主进程原生网络栈（TCP / gRPC / Dubbo）或本地 Mock Server（Webhook） */
const DESKTOP_KINDS: ProtoKind[] = ['TCP', 'GRPC', 'DUBBO', 'WEBHOOK']
type RunCap = 'web' | 'desktop' | 'preview'
/** 运行能力：可在网页运行 / 网页可编辑，桌面运行 / 仅可预览（MCP stdio 当前版本无执行路径） */
function capOf(k: ProtoKind, stdio = false): RunCap {
  if (k === 'MCP' && stdio) return 'preview'
  return DESKTOP_KINDS.includes(k) ? 'desktop' : 'web'
}
const capLabel: Record<RunCap, string> = {
  web: '可在网页运行',
  desktop: '网页可编辑，桌面运行',
  preview: '仅可预览',
}
const desk = computed(() => session.device === 'desk')
/** 本设备能否创建后直接调试：网页端仅 web 能力协议，桌面端另含原生通道协议 */
const runnableHere = computed(() => {
  const cap = capOf(kind.value, std.value)
  return cap === 'web' || (cap === 'desktop' && desk.value)
})
/** 主按钮文案：确实会直接打开新对象调试才叫「创建并调试」，否则「保存定义」 */
const primaryLabel = computed(() => {
  if (props.editing) return props.onlineFolders ? '保存到项目' : '保存配置'
  if (!runnableHere.value) return '保存定义'
  return importedApi.value ? '创建并调试（含导入内容）' : '创建并调试'
})
/** gRPC 目标地址预览：由主机 / 端口 / TLS 拼出绝对地址（TLS 时 grpcs://），永不叠加 {{baseUrl}} */
const grpcTarget = computed(() => {
  const host = grpcHost.value.trim()
  const port = grpcPort.value.trim()
  return host && port ? `${grpcTls.value ? 'grpcs' : 'grpc'}://${host}:${port}` : ''
})

const transports = ['Streamable HTTP', 'stdio', 'HTTP + SSE']

// MCP：选 HTTP + SSE 传输时版本锁定 2024-11-05
watch(transport, (t) => {
  if (kind.value !== 'MCP') return
  if (t === 'HTTP + SSE') version.value = '2024-11-05'
  else if (version.value === '2024-11-05') version.value = '2026-07-28'
})

/** 地址栏提示 */
const endpointHint = computed(
  () =>
    ({
      MCP: 'https://api.example.com/mcp',
      A2A: 'https://agent.example.com/.well-known/agent-card.json',
      WS: 'wss://api.example.com/ws',
      SSE: 'https://api.example.com/events',
      SIO: 'https://api.example.com',
      WEBHOOK: '/hooks/order-created',
      TCP: 'tcp://127.0.0.1:9000',
      // gRPC 不再走通用地址栏（分字段输入），此条仅为保持映射键完整
      GRPC: 'grpc://127.0.0.1:50051',
      DUBBO: 'dubbo://127.0.0.1:2222',
      HTTP: '{{baseUrl}}/v1/orders',
    })[kind.value],
)
const endpointLabel = computed(
  () =>
    ({
      MCP: '服务端点',
      A2A: 'Agent Card 地址',
      WS: 'WebSocket 地址',
      SSE: '订阅地址',
      SIO: 'Socket.IO 服务地址',
      WEBHOOK: '监听路径（本地 Mock Server）',
      TCP: 'TCP 地址',
      GRPC: 'gRPC 目标地址（由主机 / 端口 / TLS 生成）',
      DUBBO: 'Dubbo 地址（host:port）',
      HTTP: '请求地址',
    })[kind.value],
)
const namePlaceholder = computed(() => `为 ${protocolName(kind.value)} 命名`)

/* ---------------- 导入模式状态 ---------------- */

const showImport = ref(!!props.startCurl)
const impText = ref('')
const impResults = ref<ApiItem[]>([])
const impPick = ref(0)
const impWarnings = ref<string[]>([])
const impError = ref('')
const dragOver = ref(false)
const source = useDataSource()
const platform = usePlatform()
const context = computed(() => JSON.stringify([source.mode.value, source.workspaceRoot.value,
  source.workspaceActiveCollectionId.value, platform.user?.userId, platform.projectId, platform.lineId]))
const initialContext = context.value
const changedContext = computed(() => initialContext !== context.value)
let generation = 0
const reading = ref(false)
const split = computed(() => kind.value === 'HTTP' ? debugAddress(endpoint.value) : undefined)
const preview = computed(() => {
  const url = split.value ?? debugAddress(importedApi.value?.url ?? '')
  if (!url) return undefined
  const query = [...url.query, ...(importedApi.value?.params ?? []).filter(row => row[2] === 'Query')]
  return { ...url, path: split.value?.path || endpoint.value, names: query.map(r => r[0]).join('、') }
})
const impFormat = ref<'auto' | 'curl' | 'postman' | 'har' | 'openapi'>(props.onlineFolders ? 'curl' : 'auto')

/** 当前选中待应用的解析结果 */
const impPreview = computed(() => impResults.value[impPick.value] ?? null)

/** 实时格式识别（徽标展示；未识别时解析按 cURL 兜底尝试） */
function invalidate() {
  generation++
  reading.value = false
  if (impResults.value.length || importedApi.value) impError.value = '输入已修改，请重新解析'
  impResults.value = []
  impPick.value = 0
  impWarnings.value = []
  importedApi.value = null
}
watch([impText, impFormat, context], invalidate, { flush: 'sync' })

const detected = computed(() => autoDetect(impText.value.trim()))

/** 自动识别文本格式 */
function autoDetect(text: string): string {
  if (!text.trim()) return ''
  if (looksLikeCurl(text)) return 'cURL'
  if (looksLikePostman(text)) return 'Postman Collection'
  if (looksLikeHar(text)) return 'HAR'
  // YAML OpenAPI（如 `openapi: 3.1.0` 开头）无法走 JSON 探测
  if (/^\s*openapi\s*:/m.test(text)) return 'OpenAPI 3.x'
  try {
    const j = JSON.parse(text)
    if (j && typeof j === 'object') {
      if ('openapi' in j) return 'OpenAPI 3.x'
      if ('_postman_id' in (j.info ?? {})) return 'Postman Collection'
      if ('log' in j) return 'HAR'
    }
  } catch {
    /* 不是 JSON */
  }
  return ''
}

/** 解析导入文本 → 结果列表 + 警告 + 行内错误（不再只吃第一个请求） */
function doParse(): void {
  if (changedContext.value || reading.value) return
  generation++
  impResults.value = []
  impPick.value = 0
  impWarnings.value = []
  impError.value = ''
  const text = impText.value.trim()
  if (!text) {
    impError.value = '请先粘贴内容或选择文件'
    return
  }

  if (props.onlineFolders && !looksLikeCurl(text)) {
    impError.value = '这里仅支持 cURL 命令，请检查文件内容'
    return
  }
  let fmt = impFormat.value
  if (fmt === 'auto') {
    const d = detected.value
    fmt =
      d === 'cURL'
        ? 'curl'
        : d === 'Postman Collection'
          ? 'postman'
          : d === 'HAR'
            ? 'har'
            : d === 'OpenAPI 3.x'
              ? 'openapi'
              : 'curl'
    if (d === '') impWarnings.value.push('未能自动识别格式，已按 cURL 语法尝试解析')
  }

  let result = { apis: [] as ApiItem[], warnings: [] as string[] }
  switch (fmt) {
    case 'curl':
      result = parseCurl(text)
      break
    case 'postman':
      result = parsePostman(text)
      break
    case 'har':
      result = parseHar(text)
      break
    case 'openapi':
      result = parseOpenApi(text)
      break
  }

  impWarnings.value.push(...result.warnings)
  if (!result.apis.length) {
    impError.value = '没有可导入的接口，请检查内容格式'
    return
  }
  impResults.value = result.apis
}

/** 读取导入文件（选文件与拖拽共用）：读取后自动解析，少一次点击 */
async function readImpFile(file: File): Promise<void> {
  invalidate()
  impText.value = ''
  const ticket = generation
  reading.value = true
  try {
    if (file.size > 20_000_000) throw new Error('文件超过 20 MB')
    const text = await file.text()
    if (ticket !== generation) return
    reading.value = false
    impText.value = text
    impResults.value = []
    impPick.value = 0
    impWarnings.value = []
    impError.value = ''
    doParse()
  } catch (err) {
    if (ticket !== generation) return
    reading.value = false
    impError.value = '读取失败：' + (err instanceof Error ? err.message : '未知错误')
  }
}

/** 选文件 */
async function onImpFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  input.value = ''
  await readImpFile(file)
}

/** 拖拽文件到导入区（取第一个文件） */
function onDrop(e: DragEvent): void {
  dragOver.value = false
  const file = e.dataTransfer?.files?.[0]
  if (file) void readImpFile(file)
}

function onDragover(e: DragEvent): void {
  e.preventDefault()
  dragOver.value = true
}

/** 清空导入内容（保留面板打开） */
function clearImport(): void {
  invalidate()
  impText.value = ''
  impResults.value = []
  impPick.value = 0
  impWarnings.value = []
  impError.value = ''
}

/** 取消导入面板（返回表单；粘贴内容与解析结果保留，便于再次进入） */
function cancelImport(): void {
  if (reading.value) invalidate()
  showImport.value = false
  impError.value = ''
}

/** 全部导入：解析结果直接并入集合（HAR / Postman / OpenAPI / 多条 cURL） */
function importAll(): void {
  const list = impResults.value
  if (!list.length || changedContext.value || props.onlineFolders) return
  const n = apis.importItems(list, 'merge')
  ui.closeModal()
  ui.toast(`已导入 ${n} 个接口 · 已存入本地`)
}

/** 把选中的解析结果应用到表单（填 name/endpoint/verb/auth + 保存 importedApi） */
function applyImport(): void {
  const api = impPreview.value
  if (!api || changedContext.value || reading.value) return
  // kind 切到 HTTP（curl/har/postman/openapi 都只产出 HTTP）
  kind.value = 'HTTP'
  picked.value = true
  // 填字段
  verb.value = (methods.includes(api.m) ? api.m : 'GET') as HttpMethod
  const path = api.url.split(/[?#]/)[0]!.replace(/^https?:\/\/[^/]+/i, '').replace(/^\{\{baseUrl\}\}/, '') || '/'
  if (/^https?:/i.test(api.url) && !debugAddress(api.url)) {
    impError.value = '请使用有效地址，用户名和密码请改在认证中填写'
    return
  }
  endpoint.value = props.onlineFolders ? path : api.url
  name.value = props.onlineFolders ? verb.value + ' ' + path : api.name || `${verb.value} ${api.url}`.slice(0, 40)
  auth.value = api.auth || '无需认证'
  // 保存完整草稿（headers / body / params / token 等）
  importedApi.value = {
    url: api.url,
    params: api.params,
    headers: api.headers,
    body: api.body,
    bodyType: api.bodyType,
    bodyFields: api.bodyFields,
    graphqlQuery: api.graphqlQuery,
    graphqlVars: api.graphqlVars,
    graphqlSchema: api.graphqlSchema,
    token: api.token,
    auth: api.auth,
    authConfig: api.authConfig,
    examples: api.examples,
  }
  // 关闭导入面板，回到编辑态
  showImport.value = false
  impError.value = ''
  ui.toast('已应用到表单，请核对请求地址')
}

/* ---------------- 校验与提交 ---------------- */

function error(id: string, msg: string): void {
  warning.value = msg
  document.getElementById(id)?.focus()
}

/** 组装协议配置 */
function buildConfig(): ProtoConfig {
  const conf: ProtoConfig = {}
  if (transport.value) conf.transport = transport.value
  if (version.value) conf.version = version.value
  if (kind.value === 'MCP' && transport.value === 'stdio') {
    conf.command = command.value.trim()
    conf.args = args.value.trim()
  }
  if (kind.value === 'A2A') {
    conf.streaming = streaming.value
    conf.skill = skill.value || '处理消息'
  }
  if (kind.value === 'SSE') {
    conf.retry = Number(retry.value) || 3000
    conf.event = event.value || 'message'
  }
  if (kind.value === 'WS') conf.channel = channel.value || 'default'
  if (kind.value === 'SIO') {
    conf.transport = transport.value || 'websocket'
    conf.path = ioPath.value.trim() || '/socket.io'
    conf.event = event.value || 'message'
  }
  if (kind.value === 'TCP') conf.encoding = encoding.value === 'hex' ? 'hex' : 'text'
  if (kind.value === 'GRPC' || kind.value === 'DUBBO') {
    conf.service = service.value.trim()
    conf.rpc = rpc.value.trim()
    if (kind.value === 'GRPC' && grpcProto.value.trim()) conf.proto = grpcProto.value.trim()
    if (kind.value === 'DUBBO') conf.args = args.value.trim() || '[{}]'
  }
  return conf
}

/** 校验并提交 */
const submitting = ref(false)
const review = ref('')
const canRetry = ref(false)
async function recheck() {
  if (!props.onReload || submitting.value || changedContext.value) return
  submitting.value = true
  try {
    review.value = await props.onReload() ?? ''
    warning.value = review.value ? '请核对当前项目版本和表单。' : '无法重新读取。请检查网络、权限或接口是否仍存在。'
  } finally {
    submitting.value = false
  }
}
async function submit() {
  if (submitting.value || review.value) return
  canRetry.value = false
  warning.value = ''
  if (!(props.onlineFolders && !props.canName) && !name.value.trim()) return error('dlgName', '请填写名称')
  if (changedContext.value || reading.value) return
  let address = endpoint.value.trim()
  let imported = importedApi.value ?? undefined
  if (split.value && !props.editing) {
    const { path, endpoint: url, query } = split.value
    address = props.onlineFolders ? path : url
    imported = { ...imported, url, params: [...query, ...(imported?.params ?? [])] }
  } else if (props.onlineFolders && split.value) {
    address = split.value.path
  } else if (imported && props.onlineFolders) {
    const url = debugAddress(imported.url ?? '')
    imported = { ...imported, url: (url?.origin ?? '{{baseUrl}}') + address.replace(/^\{\{baseUrl\}\}/, '') }
  } else if (imported) imported = { ...imported, url: address }
  if (props.onlineFolders && kind.value === 'HTTP') {
    if (!/^(?:\{\{baseUrl\}\})?\/(?!\/)[^?#\s]*$/.test(address))
      return error('dlgEndpoint','请填写接口路径，例如 /orders/{id}。域名和查询值在调试时填写。')
  } else if (std.value) {
    if (!command.value.trim()) return error('dlgCommand', '请填写本机程序别名')
    address = 'stdio://' + command.value.trim()
  } else if (kind.value === 'WEBHOOK') {
    // Webhook：本地 Mock Server 监听路径
    if (!address.startsWith('/')) return error('dlgEndpoint', '监听路径须以 / 开头（如 /hooks/order-created）')
  } else if (kind.value === 'GRPC') {
    // gRPC：主机 / 端口 / TLS 分字段拼出绝对目标（grpc:// 或 grpcs://），不再经 {{baseUrl}} 拼接（P1·07）
    const host = grpcHost.value.trim()
    const port = grpcPort.value.trim()
    if (!host) return error('dlgHost', '请填写主机（如 127.0.0.1）')
    if (!/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535)
      return error('dlgPort', '请填写 1-65535 之间的端口')
    address = `${grpcTls.value ? 'grpcs' : 'grpc'}://${host}:${port}`
  } else if (kind.value === 'TCP' || kind.value === 'DUBBO') {
    // TCP / Dubbo：host:port（保留协议前缀存为绝对地址，避免被误加 {{baseUrl}} 前缀）
    const raw = address.replace(/^(tcp|dubbo):\/\//, '')
    if (!/^\[?[\w.-]+\]?:(\d{1,5})$/.test(raw))
      return error('dlgEndpoint', '请输入 host:port 形式地址（如 127.0.0.1:9000）')
    address = (kind.value === 'TCP' ? 'tcp://' : 'dubbo://') + raw
  } else {
    try {
      let target = apis.resolve(address)
      if (kind.value === 'HTTP' && target.startsWith('/'))
        target = project.envVar('baseUrl') + target
      const u = new URL(target)
      const ok =
        kind.value === 'WS'
          ? ['ws:', 'wss:']
          : kind.value === 'SIO'
            ? ['https:', 'http:']
            : ['https:', 'http:']
      if (!ok.includes(u.protocol) || u.username || u.password) throw new Error()
    } catch {
      return error(
        'dlgEndpoint',
        kind.value === 'WS'
          ? '请输入 ws:// 或 wss:// 地址'
          : '请输入有效的 HTTP(S) 地址或 {{baseUrl}} 路径',
      )
    }
  }
  if (kind.value === 'SSE') {
    const n = Number(retry.value)
    if (!Number.isInteger(n) || n < 0 || n > 600000)
      return error('dlgRetry', '重连间隔应在 0 到 600000 ms 之间')
  }
  if (
    kind.value === 'MCP' &&
    version.value === '2024-11-05' &&
    transport.value === 'Streamable HTTP'
  )
    return error('dlgVersion', '此版本请使用 HTTP + SSE 或 stdio。')

  if (props.onlineFolders && kind.value !== 'HTTP' && /[?#]/.test(address))
    return error('dlgEndpoint', '请移除地址中的查询参数和片段，避免将私人信息保存到项目')
  submitting.value = true
  try {
    const ok = await props.onSubmit({
      kind: kind.value,
      name: name.value.trim(),
      endpoint: address,
      verb: kind.value === 'HTTP' ? verb.value : (kind.value as HttpMethod),
      group: group.value,
      auth: std.value ? '无需认证' : auth.value,
      config: buildConfig(),
      imported,
    })
    if (ok === false && !changedContext.value) {
      canRetry.value = true
      warning.value = (ui.message || '保存未完成') + '。表单已保留，请核对后重试。'
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <!-- 协议选择器（未指定 kind 且未进入导入步骤时先选） -->
  <div v-if="!picked && !showImport">
    <p class="pickerSub">选择要创建的类型，或从现有文件一键导入</p>
    <div class="pairs">
      <button
        v-for="(p, k) in protocols"
        :key="k"
        type="button"
        class="launchOption"
        @click="pickKind(k as ProtoKind)"
      >
        <span class="glyph" :style="{ '--tone': p[3] }"><AppIcon :name="p[0]" :size="18" /></span>
        <span
          ><strong>{{ p[1] }}</strong
          ><small>{{ p[2] }}</small
          ><small class="cap">{{ capLabel[capOf(k as ProtoKind)] }}</small></span
        >
      </button>
    </div>
    <div class="importAlt">
      <div class="divider"><i>或</i></div>
      <button type="button" class="importDrop" @click="showImport = true">
        <span class="glyph toneFlat"><AppIcon name="upload" :size="17" /></span>
        <span>
          <strong>从 cURL / 文件导入</strong>
          <small>粘贴命令、选择文件或直接拖拽进来 · 支持 Postman / HAR / OpenAPI</small>
        </span>
        <AppIcon class="goArrow" name="arrow-right" :size="15" />
      </button>
    </div>
  </div>

  <!-- 导入面板（选择屏 / 表单屏均可进入） -->
  <p v-if="changedContext" class="warning" role="alert">项目或分支已切换，请返回原项目或重新打开导入。</p>
  <div v-if="showImport" class="importPanel">
    <div class="importHead">
      <div class="row" style="gap: 8px">
        <h4 class="importTitle"><AppIcon name="upload" :size="14" />导入接口</h4>
        <span v-if="detected" class="tag small detectedTag">已识别 · {{ detected }}</span>
        <span v-else-if="impText" class="tag small">未识别 · 将按 cURL 尝试</span>
      </div>
      <button
        class="btn tiny"
        type="button"
        title="返回，粘贴内容与解析结果保留"
        @click="cancelImport"
      >
        返回
      </button>
    </div>

    <p v-if="onlineFolders" class="hint">项目只保存名称、方法、路径和参数名。完整请求仅用于本次调试。</p>
    <div class="row importBar">
      <select v-if="!onlineFolders" v-model="impFormat" class="field impFormat" aria-label="导入格式">
        <option value="auto">自动识别</option>
        <option value="curl">cURL 命令</option>
        <option value="postman">Postman Collection</option>
        <option value="har">HAR 导出</option>
        <option value="openapi">OpenAPI 3.x（JSON / YAML）</option>
      </select>
      <label class="btn tiny" style="cursor: pointer">
        <AppIcon name="file-search" :size="12" />选文件
        <input
          type="file"
          style="display: none"
          :accept="onlineFolders ? '.txt,.sh,.curl' : '.json,.yaml,.yml,.har,.txt,.sh,.curl'"
          @change="onImpFile"
        />
      </label>
      <button v-if="impText" type="button" class="btn tiny" @click="clearImport">清空</button>
      <span class="grow"></span>
      <button class="btn tiny primary" type="button" :disabled="reading || changedContext" @click="doParse">
        <AppIcon name="zap" :size="12" />解析
      </button>
    </div>

    <div
      class="dropzone"
      :class="{ over: dragOver }"
      @dragover="onDragover"
      @dragleave="dragOver = false"
      @drop.prevent="onDrop"
    >
      <textarea
        v-model="impText"
        class="editor"
        rows="7"
        spellcheck="false"
        :placeholder="onlineFolders ? '粘贴 cURL 命令…' : '粘贴 cURL 命令、Postman Collection JSON、HAR 导出或 OpenAPI（JSON / YAML）文档…'"
      ></textarea>
    </div>
    <p class="dropHint">
      <AppIcon name="download" :size="12" />{{ reading ? '正在读取文件…' : onlineFolders ? '可拖入 cURL 文本文件，读取后自动解析' : '可拖入 cURL、Postman、HAR 或 OpenAPI 文件，读取后自动解析' }}
    </p>

    <div v-if="impError" class="importError" role="alert">
      <AppIcon name="x" :size="13" />{{ impError }}
    </div>

    <div v-if="impWarnings.length" class="impWarnings">
      <span v-for="(w, i) in impWarnings" :key="i">· {{ w }}</span>
    </div>

    <!-- 解析出多个请求：单选列表 + 全部导入 -->
    <template v-if="impResults.length > 1">
      <div class="impListHead">
        <span>解析到 {{ impResults.length }} 个请求，点选一个应用到表单：</span>
        <button v-if="!onlineFolders" class="btn tiny" type="button" @click="importAll">
          <AppIcon name="download" :size="12" />全部导入（{{ impResults.length }}）
        </button>
      </div>
      <div class="impList">
        <button
          v-for="(a, i) in impResults"
          :key="i"
          type="button"
          class="impRow"
          :class="{ picked: impPick === i }"
          @click="impPick = i"
        >
          <MethodBadge :m="a.m" />
          <span class="cut rowName">{{ a.name || a.url }}</span>
          <span class="mute mono cut rowUrl">{{ a.url }}</span>
          <AppIcon v-if="impPick === i" name="check" :size="14" />
        </button>
      </div>
    </template>

    <!-- 选中项预览 + 应用 -->
    <template v-if="impPreview">
      <div class="impPreview">
        <MethodBadge :m="impPreview.m" />
        <span class="cut prevName">{{ impPreview.name }}</span>
        <span class="mute mono cut prevUrl">{{ impPreview.url }}</span>
        <span v-if="impPreview.headers?.length" class="tag small">
          {{ impPreview.headers.length }} header
        </span>
        <span v-if="impPreview.params?.length" class="tag small">
          {{ impPreview.params.length }} 参数
        </span>
        <span v-if="impPreview.body" class="tag small">body</span>
        <span v-if="impPreview.auth && impPreview.auth !== '无需认证'" class="tag small">
          {{ impPreview.auth }}
        </span>
      </div>
      <div class="row impActions">
        <button v-if="!onlineFolders && impResults.length > 1" class="btn" type="button" @click="importAll">
          全部导入
        </button>
        <button class="btn primary" type="button" @click="applyImport">
          <AppIcon name="arrow-right" :size="12" />应用到表单
        </button>
      </div>
    </template>
  </div>

  <!-- 表单（原有） -->
  <div v-if="picked && !showImport" class="protoForm">
    <label v-if="!onlineFolders || canName">
      {{ kind === 'A2A' ? '智能体名称' : kind === 'MCP' ? '服务名称' : '接口名称' }}
      <input id="dlgName" v-model="name" class="field" :placeholder="namePlaceholder" />
    </label>

    <p v-if="onlineFolders && kind !== 'HTTP'" class="hint">协议地址和配置将保存到项目，请勿填写凭据或私密参数。</p>
    <p v-else-if="onlineFolders" class="hint">{{ canName ? '名称、方法、路径和目录保存到团队项目。' : '你可修改请求方法、路径和目录。修改名称需要文档编辑权限。' }}调试值和凭据仅供自己使用。</p>
    <p v-else class="hint capHint">
      运行能力 · {{ capLabel[capOf(kind, std)] }}{{ editing ? '' : runnableHere ? ' · 创建后直接进入调试页' : ' · 网页端保存定义，桌面端打开调试' }}
    </p>

    <label v-if="kind === 'HTTP'">
      请求方法
      <select v-model="verb" class="field">
        <option v-for="m in httpMethods" :key="m" :value="m">{{ m }}</option>
      </select>
    </label>

    <template v-if="kind === 'MCP'">
      <label>
        传输方式
        <select id="dlgTransport" v-model="transport" class="field">
          <option v-for="t in transports" :key="t" :value="t">{{ t }}</option>
        </select>
      </label>
      <template v-if="std">
        <label>
          本机程序别名
          <input id="dlgCommand" v-model="command" class="field" placeholder="例如 order-mcp" />
        </label>
        <label>
          启动参数（可选）
          <input id="dlgArgs" v-model="args" class="field" placeholder="--stdio" />
        </label>
        <p class="hint">通过桌面端选择可信程序。演示仅记录配置，不会启动进程。</p>
      </template>
      <label>
        协议版本
        <select
          id="dlgVersion"
          v-model="version"
          class="field"
          :disabled="transport === 'HTTP + SSE'"
        >
          <option value="2026-07-28">2026-07-28</option>
          <option value="2025-11-25">2025-11-25</option>
          <option value="2024-11-05">2024-11-05</option>
        </select>
      </label>
    </template>

    <template v-if="kind === 'A2A'">
      <div class="pairs">
        <label>
          协议绑定
          <select v-model="transport" class="field">
            <option value="JSON-RPC">JSON-RPC</option>
            <option value="HTTP+JSON">HTTP+JSON</option>
          </select>
        </label>
        <label>
          协议版本
          <select v-model="version" class="field">
            <option value="1.0">1.0</option>
            <option value="0.3">0.3</option>
          </select>
        </label>
      </div>
      <label>
        主要技能（可选）
        <input v-model="skill" class="field" placeholder="例如 查询配送状态" />
      </label>
      <label class="row toggle"> <input v-model="streaming" type="checkbox" />支持流式任务 </label>
    </template>

    <template v-if="kind === 'SSE'">
      <div class="pairs">
        <label>
          订阅方法
          <select v-model="transport" class="field">
            <option value="GET">GET</option>
            <option value="POST">POST</option>
          </select>
        </label>
        <label>
          重连间隔（ms）
          <input id="dlgRetry" v-model="retry" class="field" />
        </label>
      </div>
      <label>
        事件名称
        <input v-model="event" class="field" placeholder="默认 message" />
      </label>
    </template>

    <label v-if="kind === 'WS'">
      订阅频道
      <input v-model="channel" class="field" placeholder="例如 orders.status" />
    </label>

    <template v-if="kind === 'SIO'">
      <div class="pairs">
        <label>
          底层传输
          <select v-model="transport" class="field">
            <option value="websocket">websocket 优先</option>
            <option value="polling">polling 回退</option>
          </select>
        </label>
        <label>
          服务端 path
          <input v-model="ioPath" class="field" placeholder="/socket.io" />
        </label>
      </div>
      <label>
        事件名称
        <input v-model="event" class="field" placeholder="默认 message" />
      </label>
    </template>

    <label v-if="kind === 'TCP'">
      消息编码
      <select v-model="encoding" class="field">
        <option value="text">文本（UTF-8）</option>
        <option value="hex">HEX（16 进制）</option>
      </select>
    </label>

    <template v-if="kind === 'GRPC'">
      <div class="pairs">
        <label>
          主机
          <input id="dlgHost" v-model="grpcHost" class="field" placeholder="127.0.0.1" />
        </label>
        <label>
          端口
          <input
            id="dlgPort"
            v-model="grpcPort"
            class="field"
            inputmode="numeric"
            placeholder="50051"
          />
        </label>
      </div>
      <label class="row toggle"> <input v-model="grpcTls" type="checkbox" />TLS（grpcs://） </label>
      <label>
        服务定义（.proto，可选）
        <textarea
          id="dlgProto"
          v-model="grpcProto"
          class="editor"
          rows="5"
          spellcheck="false"
          placeholder="粘贴 .proto 定义（syntax / package / service…）；创建后也可在「Proto 定义」页签继续编辑"
        ></textarea>
      </label>
      <p class="hint">
        目标地址 <b class="mono">{{ grpcTarget || 'grpc://主机:端口' }}</b>，由主机 / 端口 / TLS 生成，不与 HTTP 环境基址拼接。
      </p>
      <p v-if="!runnableHere" class="hint">
        网页端不发起 gRPC 网络调用：保存定义后在桌面端打开本条目，于「方法调用」页签经本地原生通道发起调用。
      </p>
    </template>

    <template v-if="kind === 'DUBBO'">
      <p class="hint">
        通过 Dubbo 2.x legacy Telnet 端口（默认 2222）泛化调用：创建后填服务全名与方法；不支持注册中心与 Hessian 协议直连。
      </p>
    </template>

    <template v-if="kind === 'WEBHOOK'">
      <p class="hint">
        创建后在「入站请求」页签启动本地 Mock Server（桌面端），外部按任意方法向监听路径发请求即被记录。
      </p>
    </template>

    <label v-if="!std && kind !== 'GRPC'">
      {{ onlineFolders && kind === 'HTTP' ? '接口路径' : endpointLabel }}
      <input id="dlgEndpoint" v-model="endpoint" class="field" :placeholder="onlineFolders && kind === 'HTTP' ? '/orders/{id}' : endpointHint"  />
    </label>

    <div v-if="preview" class="addressPreview" role="status">
      <strong>路径</strong><code>{{ preview.path }}</code>
      <strong>域名</strong><code>{{ preview.origin }}</code>
      <strong>Query</strong><code>{{ preview.names || '无' }}</code>
      <small v-if="onlineFolders">{{ editing ? '仅保存定义，地址与参数值留在当前调试中。' : '项目保存路径及参数名。域名、参数值和凭据仅用于本次调试，不修改环境。' }}</small>
      <small v-else>完整请求保存在本机集合，不修改环境。</small>
    </div>

    <div :class="{pairs:!onlineFolders}">
      <label v-if="!onlineFolders">
        认证方式
        <select v-model="auth" class="field" :disabled="std">
          <option value="继承集合">继承集合</option>
          <option value="无需认证">无需认证</option>
          <option value="Bearer Token">Bearer Token</option>
          <option value="Basic Auth">Basic Auth</option>
          <option value="API Key">API Key</option>
        </select>
      </label>
      <label>
        保存目录
        <select v-model.number="group" class="field">
          <option v-for="(g, gi) in onlineFolders ?? groups" :key="gi" :value="gi">{{ g }}</option>
        </select>
      </label>
    </div>

    <!-- 导入模式下已携带 headers/body/params/token 的提示 + 重新导入入口 -->
    <template v-if="importedApi">
      <div class="notice">
        <b>已从 cURL / HAR / Postman / OpenAPI 导入</b>
        <span v-if="importedApi.headers?.length">· {{ importedApi.headers.length }} 个 header</span>
        <span v-if="importedApi.params?.length">· {{ importedApi.params.length }} 个参数</span>
        <span v-if="importedApi.body">· 含请求体</span>
        <span v-if="importedApi.token">· 含 token</span>
        <span>（创建后可在接口页继续编辑）</span>
        <button
          v-if="!editing"
          class="btn tiny"
          type="button"
          title="回到导入面板，粘贴内容与解析结果保留"
          @click="showImport = true"
        >
          重新导入
        </button>
      </div>
    </template>

    <p v-if="warning" class="warning" role="alert">
      {{ warning }}
      <template v-if="review">
        {{ review }}
        <button type="button" class="link" @click="review = ''; warning = ''">已核对，继续编辑</button>
      </template>
      <button v-else-if="canRetry && onReload" type="button" class="link" :disabled="submitting || changedContext" @click="recheck">重新读取项目</button>
    </p>
  </div>

  <!-- 底部按钮区：选择屏只有「取消」（导入入口在选择屏内）；表单屏保留导入入口 -->
  <div class="actions">
    <button
      v-if="picked && !showImport && !editing && (!onlineFolders || kind === 'HTTP')"
      type="button"
      class="btn"
      :title="onlineFolders ? '导入 cURL' : '从 cURL / HAR / Postman / OpenAPI 导入'"
      @click="showImport = true"
    >
      <AppIcon name="upload" :size="14" />{{ onlineFolders ? "导入 cURL" : "导入 cURL / 文件" }}
    </button>
    <span v-else class="grow"></span>
    <button type="button" class="btn" @click="apis.closeAdd()">取消</button>
    <button v-if="picked && !showImport" type="button" class="btn primary" :disabled="changedContext || reading || submitting || !!review" @click="submit()">
      {{ submitting ? '正在保存…' : primaryLabel }}
    </button>
  </div>
</template>

<style scoped>
.addressPreview {display:grid;grid-template-columns:auto minmax(0,1fr);gap:6px 12px;background:var(--light);padding:12px;border-radius:8px;font-size:13px}
.addressPreview code {overflow-wrap:anywhere;white-space:normal}
.addressPreview small {grid-column:1/-1;color:var(--muted);font-size:12px}
/* ---------- 协议选择屏 ---------- */
.pickerSub {
  margin: 0 0 10px;
  font-size: 12px;
  color: var(--muted);
}
.pairs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 9px;
}
.launchOption {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 12px 13px;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: var(--bg);
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  transition:
    border-color 0.12s,
    background 0.12s,
    transform 0.12s;
}
.launchOption:hover {
  border-color: var(--solid);
  background: var(--soft);
  transform: translateY(-1px);
}
.launchOption:focus-visible {
  outline: 2px solid var(--solid);
  outline-offset: 2px;
}
/* 5 个协议卡片：第 5 张占满整行，避免右侧空位 */
.pairs .launchOption:last-child:nth-child(odd) {
  grid-column: 1 / -1;
}
.launchOption strong {
  display: block;
  font-size: 13.5px;
  color: var(--ink);
}
.launchOption small {
  display: block;
  font-size: 11.5px;
  color: var(--muted);
  margin-top: 2px;
}
/* 运行能力标注（P1·07）：可在网页运行 / 网页可编辑，桌面运行 / 仅可预览 */
.launchOption .cap {
  font-size: 10.5px;
  color: var(--accent);
  margin-top: 3px;
}

/* 选择屏底部的导入入口 */
.importAlt {
  margin-top: 2px;
}
.divider {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 12px 0 10px;
  color: var(--faint);
  font-size: 11.5px;
}
.divider::before,
.divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--line);
}
.importDrop {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 11px 13px;
  border: 1.5px dashed var(--edge);
  border-radius: 11px;
  background: var(--soft);
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  transition:
    border-color 0.12s,
    background 0.12s;
}
.importDrop:hover {
  border-color: var(--solid);
  background: var(--hover);
}
.importDrop:focus-visible {
  outline: 2px solid var(--solid);
  outline-offset: 2px;
}
.importDrop strong {
  display: block;
  font-size: 13px;
  color: var(--ink);
}
.importDrop small {
  display: block;
  font-size: 11.5px;
  color: var(--muted);
  margin-top: 2px;
}
.importDrop .goArrow {
  margin-left: auto;
  color: var(--faint);
}
.toneFlat {
  --tone: var(--solid);
  width: 34px;
  height: 34px;
}

/* ---------- 导入面板 ---------- */
.importPanel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  border-top: 1px solid var(--line);
  padding-top: 12px;
}
.importHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.importTitle {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
}
.detectedTag {
  color: var(--accent);
  background: var(--light);
}
.btn.tiny {
  font-size: 12px;
  padding: 4px 10px;
  height: auto;
}
.importBar {
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}
.impFormat {
  max-width: 220px;
}
.dropzone {
  border: 1.5px dashed var(--edge);
  border-radius: 10px;
  padding: 5px;
  background: var(--bg);
  transition:
    border-color 0.12s,
    background 0.12s;
}
.dropzone.over,
.dropzone:hover {
  border-color: var(--solid);
  background: var(--soft);
}
.dropzone .editor {
  border: 0;
  background: transparent;
  font-family: var(--mono);
  font-size: 12px;
  width: 100%;
}
.dropHint {
  margin: 2px 6px 0;
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--faint);
}
.importError {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 8px 11px;
  border: 1px solid var(--red);
  border-radius: 8px;
  color: var(--red);
  font-size: 12.5px;
}
.impWarnings {
  display: grid;
  gap: 2px;
  font-size: 12px;
  color: var(--muted);
}

/* 多结果单选列表 */
.impListHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  color: var(--muted);
}
.impList {
  display: grid;
  gap: 6px;
  max-height: 190px;
  overflow: auto;
  padding: 2px;
}
.impRow {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--bg);
  font: inherit;
  font-size: 12.5px;
  color: inherit;
  text-align: left;
  cursor: pointer;
  transition:
    border-color 0.12s,
    background 0.12s;
}
.impRow:hover {
  background: var(--hover);
}
.impRow.picked {
  border-color: var(--solid);
  background: var(--light);
}
.impRow .rowName {
  font-weight: 550;
  color: var(--ink);
  flex: 0 1 auto;
}
.impRow .rowUrl {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--muted);
  flex: 1 1 120px;
  text-align: right;
}
.impRow svg:last-child {
  color: var(--accent);
  flex-shrink: 0;
}

/* 选中项预览 */
.impPreview {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 11px;
  background: var(--soft);
  border-radius: 9px;
  flex-wrap: wrap;
}
.impPreview .prevName {
  font-weight: 550;
  color: var(--ink);
  max-width: 40%;
}
.impPreview .prevUrl {
  flex: 1 1 120px;
  min-width: 120px;
  font-size: 12px;
}
.impPreview .tag {
  flex-shrink: 0;
}
.impActions {
  justify-content: flex-end;
  gap: 8px;
  margin-top: 2px;
}

/* ---------- 表单屏 ---------- */
.protoForm {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.protoForm label {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.protoForm :is(.field, .hint, .toggle) {
  margin: 0;
}
.protoForm .toggle {
  flex-direction: row;
  align-items: center;
  gap: 8px;
}
.warning {
  margin: 0;
  color: var(--red);
}
.notice {
  padding: 8px 10px;
  background: var(--soft);
  border-radius: 8px;
  font-size: 12px;
  color: var(--muted);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.notice b {
  color: var(--text);
}
.notice .btn {
  margin-left: auto;
}
</style>
