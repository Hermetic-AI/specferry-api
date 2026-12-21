/**
 * 接口域 Mock 数据 · 原型 init()/data/defaults/protocols/toolInfo 的强类型移植
 * 真源：SpecFerry.html（只读参考 proto0.pretty.js L45-151 / L1467-1518 / L2438-2451）
 * 说明：本文件仅作首次运行的本地种子数据（Bruno 式 local-first，落盘见 src/storage/persist.ts）；
 * 全协议发送走真实执行引擎 src/exec/（浏览器直连/模拟执行/本地 Agent 三态，见 stores/apis.ts execMode）。
 */

/** HTTP 方法与特殊协议（原型 methods，特殊协议被视为"方法"参与 URL 拼装与徽标着色） */
export type HttpMethod =
  | 'GET'
  | 'POST'
  | 'PUT'
  | 'PATCH'
  | 'DELETE'
  | 'HEAD'
  | 'OPTIONS'
  | 'SSE'
  | 'WS'
  | 'MCP'
  | 'A2A'
  | 'SIO'
  | 'WEBHOOK'
  | 'TCP'
  | 'GRPC'
  | 'DUBBO'

/** 传统 HTTP 方法（方法下拉 / 新建表单使用） */
export const httpMethods: HttpMethod[] = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS']

/** 全部方法：7 种 HTTP + 9 种特殊协议 */
export const methods: HttpMethod[] = [
  ...httpMethods,
  'SSE',
  'WS',
  'MCP',
  'A2A',
  'SIO',
  'WEBHOOK',
  'TCP',
  'GRPC',
  'DUBBO',
]

/** 左侧目录分组（原型 groups，L51） */
export const groups: string[] = ['订单管理', '用户管理', '商品管理', 'AI 服务', '实时消息']

/** 参数 / 请求头行：[名称, 值, 位置, 说明, 禁用?]（off 真值 = 未启用，原型 r[4]） */
export type ParamRow = [name: string, value: string, at: string, note: string, off?: boolean]

/** 请求体类型（参考 Bruno：none/json/text/xml/form-urlencoded/multipart/binary/graphql） */
export type BodyType =
  | 'none'
  | 'json'
  | 'text'
  | 'xml'
  | 'form-urlencoded'
  | 'multipart'
  | 'binary'
  | 'graphql'

/** 请求体键值行：[名称, 值(文本值或本机文件路径), 类型, 说明, 禁用?, 稳定行ID?] */
export type BodyFieldRow = [
  name: string,
  value: string,
  kind: 'text' | 'file',
  note: string,
  off?: boolean,
  fieldId?: string,
]

/** 认证类型（继承集合 / 无需认证 / Bearer / Basic / API Key / JWT / OAuth2 / Digest） */
export type AuthType =
  | '继承集合'
  | '无需认证'
  | 'Bearer Token'
  | 'Basic Auth'
  | 'API Key'
  | 'JWT Bearer'
  | 'OAuth 2.0'
  | 'Digest Auth'

/** 认证配置（Basic / API Key / JWT / OAuth2 / Digest 的结构化字段；Bearer 复用 item.token） */
export interface AuthConfig {
  username?: string
  password?: string
  apiKeyName?: string
  apiKeyValue?: string
  apiKeyIn?: 'header' | 'query' | 'cookie'
  /** JWT Bearer：直接提供 JWT，或用 HS256 对 payload 签名 */
  jwtToken?: string
  jwtSecret?: string
  jwtPayload?: string
  /** OAuth 2.0：已获取的 Access Token 与 Token 类型（默认 Bearer） */
  oauth2Token?: string
  oauth2TokenType?: string
}

/** 变量行（集合 / 目录变量；兼容旧 ParamRow 元组加载时自动归一） */
export interface VariableRow {
  id?: string
  key: string
  value: string
  type?: 'string' | 'number' | 'secret'
  secret?: boolean
  enabled?: boolean
  note?: string
}

/** 请求默认配置（请求级 > 目录级 > 集合级 > 系统默认） */
export interface RequestDefaults {
  timeoutMs?: number
  followRedirects?: boolean
  maxRedirects?: number
  encodeUrl?: boolean
  defaultContentType?: string
}

/** 前置 / 后置操作块类型（Apifox 式可编排操作） */
export type ActionType = 'script' | 'wait' | 'setVar' | 'assert' | 'extract'

/** 前置 / 后置操作块 */
export interface ActionBlock {
  id: string
  type: ActionType
  enabled: boolean
  name?: string
  /** 脚本块 */
  script?: string
  /** 等待时间（ms） */
  ms?: number
  /** 设置变量（前置）/ 提取变量（后置）名称与目标 */
  key?: string
  value?: string
  target?: 'run' | 'env'
  /** 断言块（复用结构化断言规则） */
  rule?: AssertRule
  /** 提取变量块：来源 / 取法 / 表达式 / 数组解包 */
  extractSource?: 'json' | 'header' | 'status' | 'body'
  extractMode?: 'jsonPath' | 'regex' | 'whole'
  extractExpr?: string
  unpack?: boolean
}

/** 导入匹配唯一标识（目录/集合高级配置） */
export type MatchKey = 'methodPath' | 'operationId' | 'query' | 'body' | 'header'

/** 文档可见性（本地集合设置展示用） */
export type DocVisibility = 'shared' | 'private'

/** 结构化断言规则（执行引擎 + 脚本断言共同产出结果） */
export interface AssertRule {
  id: string
  type: 'status' | 'statusText' | 'time' | 'header' | 'jsonPath' | 'bodyContains' | 'bodyRegex'
  expr: string
  op: 'eq' | 'neq' | 'lt' | 'gt' | 'contains' | 'notContains' | 'matches' | 'exists' | 'notExists'
  expected: string
  enabled: boolean
  note?: string
}

/** 保存的响应示例（Mock 数据源 / 文档示例） */
export interface ResponseExample {
  id: string
  name: string
  status: number
  statusText: string
  headers: [string, string][]
  body: string
  sizeBytes: number
  elapsed: number
  savedAt: string
}

/** 目录级公共配置（覆盖 / 继承集合配置；未设置 auth 表示继续向父级 / 集合继承） */
export interface FolderConfig {
  headers?: ParamRow[]
  query?: ParamRow[]
  variables?: VariableRow[]
  auth?: AuthType
  token?: string
  authConfig?: AuthConfig
  requestDefaults?: RequestDefaults
  preActions?: ActionBlock[]
  postActions?: ActionBlock[]
  matchKey?: MatchKey
  visibility?: DocVisibility
}

/** 集合级配置（请求可继承：认证 / 公共请求头与查询参数 / 变量 / 前后置操作） */
export interface CollectionConfig {
  name: string
  description: string
  /** 集合级请求头（执行时合并到请求头，同名时请求优先） */
  headers: ParamRow[]
  /** 集合级公共 Query 参数（同名时请求级优先） */
  query: ParamRow[]
  /** 集合级变量（优先级低于环境变量） */
  variables: VariableRow[]
  auth: AuthType
  token: string
  authConfig: AuthConfig
  /** 请求默认配置（超时 / 重定向等） */
  requestDefaults: RequestDefaults
  /** 兼容旧版：集合前置 / 后置脚本（加载时迁移为脚本操作块） */
  pre: string
  post: string
  preActions: ActionBlock[]
  postActions: ActionBlock[]
  /** 集合级断言规则（每个请求都会执行） */
  assertRules: AssertRule[]
  /** 导入匹配唯一标识 */
  matchKey?: MatchKey
  /** 文档可见性 */
  visibility?: DocVisibility
  /** 空文件夹路径列表（`g/path`；请求推导出的目录不重复记录） */
  folders?: string[]
  /** 目录级公共配置：键为 `g/path` */
  folderConfigs?: Record<string, FolderConfig>
}

/** 协议种类（协议中心 / 目录树的协议归一，原型 proto()） */
export type ProtoKind = 'HTTP' | 'MCP' | 'A2A' | 'SSE' | 'WS' | 'SIO' | 'WEBHOOK' | 'TCP' | 'GRPC' | 'DUBBO'

/** 特殊协议配置（原型 defaults + cfg()，按协议部分生效） */
export interface ProtoConfig {
  transport?: string
  version?: string
  token?: string
  /** MCP stdio：本机程序别名 */
  command?: string
  /** MCP stdio：启动参数 */
  args?: string
  /** A2A：是否流式任务 */
  streaming?: boolean
  /** A2A：主要技能 */
  skill?: string
  /** SSE：事件名称 */
  event?: string
  /** SSE：重连间隔（ms） */
  retry?: number
  /** WS：订阅频道 */
  channel?: string
  /** Socket.IO：服务端 path（默认 /socket.io） */
  path?: string
  /** TCP：消息编码 text / hex */
  encoding?: string
  /** gRPC：.proto 定义内容（粘贴或导入） */
  proto?: string
  /** gRPC / Dubbo：全限定服务名 */
  service?: string
  /** gRPC / Dubbo：方法名 */
  rpc?: string
  /** gRPC：附加 metadata（JSON，键值对） */
  metadata?: string
  /** Dubbo 泛化：参数类型列表（逗号分隔，缺省由服务端推断） */
  paramTypes?: string
}

/** 接口条目（原型 init() 工厂产物 + data 的强类型化） */
export interface ApiItem {
  /** 分组下标（groups） */
  g: number
  /** 方法 / 协议 */
  m: HttpMethod
  name: string
  /** 支持 {{baseUrl}} / {{orderId}} 变量占位 */
  url: string
  params: ParamRow[]
  headers: ParamRow[]
  body: string
  auth: string
  token: string
  pre: string
  post: string
  assert: string
  /** 特殊协议配置（MCP/A2A/SSE/WS 有值；HTTP 为空） */
  config?: ProtoConfig | null
  /** 稳定 ID（工作区文件 / 导出 / 示例关联用；旧数据缺省时由 store 补） */
  id?: string
  /** OpenAPI 声明的操作标识，独立于对象 ID 与可编辑标题。 */
  operationId?: string
  /** 所属子目录路径（相对一级分组 g，如 '订单/查询'；空 = 直接挂在分组下） */
  folder?: string
  /** 请求体类型（缺省按 json 处理） */
  bodyType?: BodyType
  /** 表单 / multipart 键值行 */
  bodyFields?: BodyFieldRow[]
  /** GraphQL 查询与变量（bodyType === 'graphql' 时使用） */
  graphqlQuery?: string
  graphqlVars?: string
  /** GraphQL 本地 Schema（SDL 文本或 introspection JSON） */
  graphqlSchema?: string
  /** 认证结构化配置 */
  authConfig?: AuthConfig
  /** 请求级超时（毫秒；缺省 60000） */
  timeoutMs?: number
  /** 是否跟随重定向（缺省 true） */
  followRedirects?: boolean
  /** 结构化断言规则 */
  assertRules?: AssertRule[]
  /** 保存的响应示例 */
  examples?: ResponseExample[]
  /** 默认响应示例 ID（文档 / Markdown 默认使用；缺省取第一个） */
  defaultExampleId?: string
  /** 模型绑定：请求体模型 ID / 响应状态码 → 模型 ID */
  modelRefs?: {
    request?: string
    responses?: Record<string, string>
  }
  /** 接口说明（文档页 / 详情） */
  description?: string
  /** 导入的契约字段，与调试时填写的请求值分开。 */
  docSections?: import('@/utils/apiDocumentation').DocSection[]
  /** 团队项目从协作线快照读取接口地址，修改试调 URL 不改变文档。 */
  docEndpoint?: { method: HttpMethod; path: string }
  /** 按文档分组和字段路径保存的人工说明。 */
  fieldDescriptions?: Record<string, string>
  /** 有未保存修改 */
  dirty?: boolean
  /** 已存为 Mock 示例 */
  saved?: boolean
  /** 未发布的草稿条目（F08：状态从条目标记读取，不再按下标 ≥14 推断） */
  draft?: boolean
  /** WS / A2A 消息页草稿（原型 editor('message') 写入 item.message） */
  message?: string
  /** MCP 参数编辑器草稿：键 `${reqTab}_${tool}`（原型 item['args'+tab+'_'+tool]） */
  argsDraft?: Record<string, string>
  /** 快捷请求（Apifox 风格）：会话级临时标签页，不持久化；保存后转正为集合接口 */
  scratch?: boolean
}

/** 特殊协议的请求页签名（原型 special，L300）：页签文本 + 各自面板 */
export const specialTabs: Partial<Record<HttpMethod, string[]>> = {
  MCP: ['Tools', 'Resources', 'Prompts'],
  SSE: ['事件订阅', '请求头'],
  WS: ['消息', '握手参数'],
  A2A: ['发送消息', 'Agent Card'],
  SIO: ['消息', '连接参数'],
  WEBHOOK: ['入站请求', '触发说明'],
  TCP: ['消息', '连接参数'],
  GRPC: ['方法调用', 'Proto 定义'],
  DUBBO: ['泛化调用', '服务列表'],
}

/** 协议元数据：[图标, 名称, 描述, 主题色]（原型 protocols，L1467） */
export const protocols: Record<
  ProtoKind,
  [icon: string, name: string, desc: string, tone: string]
> = {
  HTTP: ['globe', 'HTTP 接口', 'REST 请求与响应', '#3868eb'],
  MCP: ['cable', 'MCP 服务', '工具、资源与提示词', '#7552dc'],
  A2A: ['bot', 'A2A 智能体', 'Agent Card 与任务', '#b24193'],
  SSE: ['radio', 'SSE 事件流', '服务端事件订阅', '#e1842b'],
  WS: ['unplug', 'WebSocket', '双向消息通道', '#1876ad'],
  SIO: ['zap', 'Socket.IO', '实时事件通道', '#0a8f4b'],
  WEBHOOK: ['activity', 'Webhook', '入站请求监听', '#8f5f0a'],
  TCP: ['terminal', 'TCP（Socket）', '原始 TCP 报文收发', '#4a5568'],
  GRPC: ['boxes', 'gRPC', 'Proto 服务调用', '#2b6cb0'],
  DUBBO: ['layers', 'Dubbo', 'Java RPC 泛化调用', '#c05621'],
}

/** 协议显示名（原型 protocolName：WS → WebSocket） */
export const protocolName = (k: string): string =>
  k === 'WS' ? 'WebSocket' : k === 'SIO' ? 'Socket.IO' : k === 'GRPC' ? 'gRPC' : k

/**
 * 树 / 标签里的名称展示（V06）：去掉与 MethodBadge 重复的自动方法前缀
 * （URL 自动命名的条目如 "POST {{baseUrl}}/v1/orders" 展示为 "{{baseUrl}}/v1/orders"），
 * 用户原名（不含方法前缀）保持原样；全称仍由 title / 键盘聚焦提示。
 */
export function displayName(m: string, name: string): string {
  return name.startsWith(m + ' ') ? name.slice(m.length + 1) : name
}

/** 协议归一：特殊协议取自身，其余归 HTTP（原型 proto(x)） */
export const protoOf = (m: HttpMethod): ProtoKind => (specialTabs[m] ? (m as ProtoKind) : 'HTTP')

/** 协议中心排序键（原型 inventory 排序） */
export const protoOrder: ProtoKind[] = ['MCP', 'A2A', 'GRPC', 'DUBBO', 'SIO', 'WEBHOOK', 'TCP', 'SSE', 'WS', 'HTTP']

/** MCP 三个页签各自的可选项（原型 tools，L306）：Tools / Resources / Prompts */
export const tools: string[][] = [
  ['find_order', 'list_orders'],
  ['orders://recent', 'orders://schema'],
  ['summarize_order', 'check_delivery'],
]

/** MCP 条目详情：[键, 标题, 参数键, 参数类型]（原型 toolInfo，L2438） */
export const toolInfo: [string, string, string, string][][] = [
  [
    ['find_order', '查询订单详情', 'orderId', 'string'],
    ['list_orders', '分页检索订单', 'page', 'integer'],
  ],
  [
    ['orders://recent', '最近订单', 'uri', 'string'],
    ['orders://schema', '订单数据结构', 'uri', 'string'],
  ],
  [
    ['summarize_order', '生成订单摘要', 'orderId', 'string'],
    ['check_delivery', '检查配送状态', 'orderId', 'string'],
  ],
]

/** MCP 工具/资源的默认参数 JSON（原型 snippetsForTool，L2939） */
export function snippetsForTool(t: number, i: number): string {
  const f = toolInfo[t]?.[i]
  // 真实发现的服务端工具可能超出内置演示模板范围，缺省给空参数对象
  if (!f) return '{}'
  return JSON.stringify(t === 1 ? { uri: f[0] } : { [f[2]]: f[2] === 'page' ? 1 : '{{orderId}}' })
}

/** 特殊协议默认配置（原型 defaults，L1489） */
export const defaults: Record<
  'MCP' | 'A2A' | 'SSE' | 'WS' | 'SIO' | 'WEBHOOK' | 'TCP' | 'GRPC' | 'DUBBO',
  ProtoConfig
> = {
  MCP: {
    transport: 'Streamable HTTP',
    version: '2026-07-28',
    token: 'Bearer Token',
    command: 'order-mcp',
    args: '--stdio',
  },
  A2A: {
    transport: 'JSON-RPC',
    version: '1.0',
    token: 'Bearer Token',
    streaming: true,
    skill: '查询售后进度',
  },
  SSE: {
    transport: 'GET',
    event: 'order.paid',
    retry: 3000,
    token: 'Bearer Token',
  },
  WS: {
    transport: 'WebSocket',
    channel: 'orders.status',
    token: 'Bearer Token',
  },
  SIO: {
    transport: 'websocket',
    path: '/socket.io',
    event: 'message',
    token: 'Bearer Token',
  },
  WEBHOOK: {
    transport: 'HTTP ANY',
  },
  TCP: {
    transport: 'TCP',
    encoding: 'text',
  },
  GRPC: {
    transport: 'gRPC',
    service: '',
    rpc: '',
    proto: '',
    metadata: '',
  },
  DUBBO: {
    transport: 'Telnet 泛化',
    version: '2.x（telnet 2222）',
    service: '',
    rpc: '',
    args: '[{}]',
  },
}

/** 通用默认请求头（原型 init()） */
const defaultHeaders = (): ParamRow[] => [
  ['Content-Type', 'application/json', 'Header', '请求格式'],
  ['Accept', 'application/json', 'Header', '响应格式'],
  ['X-Request-Id', '{{$uuid}}', 'Header', '追踪标识'],
  ['Accept-Language', 'zh-CN', 'Header', '语言区域'],
]

/** 默认请求体（原型 init()） */
const defaultBody = '{\n  "sku": "SF-0824",\n  "quantity": 2\n}'

/**
 * 接口条目工厂（原型 init()，L63）
 * 未显式给参数时：路径含 {{orderId}} 自动补 Path 参数，否则为空。
 */
export function createApi([g, m, name, path, params]: [
  number,
  HttpMethod,
  string,
  string,
  ParamRow[]?,
]): ApiItem {
  return {
    id: 'req-' + Math.random().toString(36).slice(2, 10),
    g,
    m,
    name,
    // 仅相对路径补 {{baseUrl}} 前缀；绝对地址（http://、wss:// 等）与已含 {{变量}} 的地址保持原样
    url: /^([a-z][a-z0-9+.-]*:\/\/|\{\{)/i.test(path) ? path : '{{baseUrl}}' + path,
    params:
      params ||
      (path.includes('{{orderId}}') ? [['orderId', '{{orderId}}', 'Path', '订单编号']] : []),
    headers: defaultHeaders(),
    body: defaultBody,
    bodyType: 'json',
    bodyFields: [],
    graphqlQuery: 'query {\n  orders {\n    orderId\n    status\n  }\n}',
    graphqlVars: '{}',
    auth: 'Bearer Token',
    authConfig: {},
    token: '{{accessToken}}',
    pre: 'setRun("traceId", $uuid)',
    post: 'setRun("id", jsonPath("$.data.orderId"))',
    assert: 'assertEq(status(), 200)',
    assertRules: [],
    examples: [],
    timeoutMs: 60_000,
    followRedirects: true,
  }
}

/** 新建的默认集合配置（集合设置页可改；请求可继承） */
export function createCollectionConfig(): CollectionConfig {
  return {
    name: '订单中心',
    description: '星河科技 · 订单服务接口集合',
    headers: [],
    query: [],
    variables: [],
    auth: '无需认证',
    token: '',
    authConfig: {},
    requestDefaults: {},
    pre: '',
    post: '',
    preActions: [],
    postActions: [],
    assertRules: [],
    matchKey: 'methodPath',
    visibility: 'shared',
    folders: [],
    folderConfigs: {},
  }
}

/** 14 个种子接口（原型 data，L88-122） */
export function createApis(): ApiItem[] {
  const list: ApiItem[] = [
    createApi([
      0,
      'GET',
      '获取订单详情',
      '/v1/orders/{{orderId}}',
      [
        ['orderId', '{{orderId}}', 'Path', '订单编号'],
        ['include', 'items,payment', 'Query', '关联数据'],
        ['locale', 'zh-CN', 'Query', '语言区域'],
      ],
    ]),
    createApi([0, 'POST', '创建订单', '/v1/orders']),
    createApi([
      0,
      'GET',
      '获取订单列表',
      '/v1/orders',
      [
        ['page', '1', 'Query', '当前页码'],
        ['limit', '20', 'Query', '每页数量'],
      ],
    ]),
    createApi([0, 'PUT', '更新订单', '/v1/orders/{{orderId}}']),
    createApi([0, 'DELETE', '删除订单', '/v1/orders/{{orderId}}']),
    createApi([1, 'POST', '用户登录', '/v1/auth/login']),
    createApi([1, 'GET', '获取用户信息', '/v1/users/me']),
    createApi([1, 'PATCH', '修改用户资料', '/v1/users/me']),
    createApi([2, 'GET', '商品列表', '/v1/products']),
    createApi([2, 'GET', '商品详情', '/v1/products/101']),
    createApi([3, 'SSE', '订单事件流', '/v1/orders/events']),
    // 本地示例地址：配合 `pnpm demo:mcp-a2a`（demo/local-mcp-a2a-demo.mjs）可直接连通调试
    createApi([3, 'MCP', '订单工具服务', 'http://127.0.0.1:39321/mcp']),
    createApi([3, 'A2A', '售后助手', 'http://127.0.0.1:39321/.well-known/agent-card.json']),
    createApi([4, 'WS', '实时通知', '/socket/notifications']),
  ]
  // 特殊协议挂默认配置（原型 L1516），WS 使用绝对 wss 地址（原型 L1517）
  for (const x of list)
    if (defaults[x.m as keyof typeof defaults])
      x.config = { ...defaults[x.m as keyof typeof defaults] }
  list[13]!.url = 'wss://dev.api.specferry.test/socket/notifications'
  return list
}
