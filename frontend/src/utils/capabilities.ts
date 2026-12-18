/**
 * 能力矩阵单一真源（F18）。
 *
 * 界面说明（设置页 / 关于弹层）与 README 的功能矩阵均以本注册表为准，避免"演示态 / 真实能力"
 * 文案跨版本漂移。每个平台状态取值：
 * - real    真实可用（可能受浏览器 CORS 等已知限制，说明中标注）
 * - sim     有限/演示态（非真实后端或真实执行）
 * - desktop 桌面专属（Web 端不可用，需 Electron 客户端）
 * - planned 尚未实现（不提供入口或明确标注未实现，不伪装成功）
 */
export type CapabilityPlatform = 'web' | 'desktop'
export type CapabilityState = 'real' | 'sim' | 'desktop' | 'planned'

export interface CapabilityEntry {
  id: string
  label: string
  description: string
  web: CapabilityState
  desktop: CapabilityState
  /** 补充边界说明（限制 / 前置条件 / 未实现原因） */
  note?: string
}

export const CAPABILITIES: readonly CapabilityEntry[] = [
  {
    id: 'http',
    label: 'HTTP 调试',
    description: '请求构造、变量解析、认证、断言、响应示例与历史',
    web: 'real',
    desktop: 'real',
    note: 'Web 端浏览器直连受 CORS 限制，可改用开发代理（仅 dev/preview）或模拟执行；桌面本地 Agent 走 Node 原生网络栈。',
  },
  {
    id: 'sse',
    label: 'SSE',
    description: '按 WHATWG 事件流算法实时解析服务端推送',
    web: 'real',
    desktop: 'real',
    note: 'Web 端受 CORS 限制；HTTP 接口返回 text/event-stream 时自动按 SSE 解析。',
  },
  {
    id: 'ws',
    label: 'WebSocket',
    description: '握手、收发消息与关闭时间线',
    web: 'real',
    desktop: 'real',
    note: 'Web 端使用浏览器原生 WebSocket，无法自定义握手头；桌面本地 Agent 支持自定义头 / 代理 / 自签证书。',
  },
  {
    id: 'socketio',
    label: 'Socket.IO',
    description: 'socket.io-client 直连，事件收发与空闲结束',
    web: 'real',
    desktop: 'real',
  },
  {
    id: 'mcp',
    label: 'MCP',
    description: 'tools/list 与 tools/call（Streamable HTTP JSON-RPC）',
    web: 'real',
    desktop: 'real',
    note: 'Web 端走浏览器 fetch，受目标服务 CORS 限制；桌面端经主进程 Node 原生通道（支持 TLS / 代理 / Cookie / 取消）。stdio 传输尚未实现。',
  },
  {
    id: 'a2a',
    label: 'A2A',
    description: 'Agent Card 发现与 message/send（即时 Message / Task）',
    web: 'real',
    desktop: 'real',
    note: 'Web 端走浏览器 fetch，受目标服务 CORS 限制；桌面端经主进程 Node 原生通道。',
  },
  {
    id: 'tcp',
    label: 'TCP',
    description: 'text / hex 原始 TCP 收发',
    web: 'desktop',
    desktop: 'real',
    note: '依赖桌面主进程原生 socket，Web 端不可用。',
  },
  {
    id: 'grpc',
    label: 'gRPC',
    description: '一元与服务端流（@grpc/grpc-js + proto-loader）',
    web: 'desktop',
    desktop: 'real',
    note: '依赖桌面主进程原生通道，Web 端不可用；TLS 按设置应用。',
  },
  {
    id: 'dubbo',
    label: 'Dubbo',
    description: 'Dubbo 2.x Telnet 泛化调用（ls / invoke）',
    web: 'desktop',
    desktop: 'real',
    note: '仅 Telnet 泛化调用，不含注册中心与 Hessian 直连；Web 端不可用。',
  },
  {
    id: 'webhook',
    label: 'Webhook / 入站请求',
    description: '本地 HTTP 监听与命中记录，触发后 200 应答',
    web: 'desktop',
    desktop: 'real',
    note: '复用桌面端 Mock Server 监听，Web 端不可用；模拟执行不会启动监听。',
  },
  {
    id: 'mock',
    label: '本地 Mock Server',
    description: '从接口示例生成路由、命中日志与可配端口',
    web: 'desktop',
    desktop: 'real',
    note: '仅桌面端提供本地监听服务；Web 端可用「模拟执行」但不启动本地端口。',
  },
  {
    id: 'simulator',
    label: '模拟执行',
    description: '无真实网络流量的确定性模拟响应',
    web: 'real',
    desktop: 'real',
    note: '明确标注为模拟结果，不冒充真实响应；无模拟器的协议会返回明确错误。',
  },
  {
    id: 'formats',
    label: '导入导出与代码生成',
    description: 'SpecFerry JSON / OpenAPI 3.1 / Postman v2.1 / cURL / HAR / Markdown / 多语言代码生成',
    web: 'real',
    desktop: 'real',
  },
  {
    id: 'scripts',
    label: '脚本与断言',
    description: '受限脚本解释器（无 eval）与结构化断言规则',
    web: 'real',
    desktop: 'real',
  },
  {
    id: 'test-runner',
    label: '集合/场景运行器',
    description: '顺序执行、断言汇总、JSON / JUnit 报告',
    web: 'real',
    desktop: 'real',
  },
  {
    id: 'workspace',
    label: '本地文件夹工作区',
    description: '打开本地目录、修改即写盘与外部变更监听',
    web: 'desktop',
    desktop: 'real',
    note: '浏览器无法直接访问本地文件夹，仅桌面端可用；Web 端数据保存在 localStorage / IndexedDB。',
  },
  {
    id: 'secrets',
    label: '密钥保护',
    description: 'safeStorage + SecretRef 保护认证/请求头/secret 变量',
    web: 'sim',
    desktop: 'real',
    note: 'Web 端本机数据为 localStorage 明文（不加密），仅提供导出/展示脱敏；桌面端 safeStorage 可用时落盘加密并保存 SecretRef，不可用时明确提示且不静默回退明文文件。',
  },
  {
    id: 'online-auth',
    label: '在线登录与项目上下文',
    description: '团队服务登录、项目/协作线选择、服务端 capabilities 权限',
    web: 'real',
    desktop: 'real',
    note: '网页端登录后使用在线项目。桌面端未登录时使用本地集合，登录后自动进入在线项目。',
  },
  {
    id: 'online-collab',
    label: '在线协作（快照/草稿/发布/文档）',
    description: '在线只读快照、在线编辑草稿与冲突处理、发布与回滚、文档站点',
    web: 'real',
    desktop: 'real',
    note: '读取需 contract.read，提交与导入需 contract.write，手写说明需 manual.write，发布与回滚需 docs.publish。提交失败保留本机草稿，导入冲突需重新预览。',
  },
  {
    id: 'git-sync',
    label: 'Git 双向同步',
    description: '绑定、同步计划、三方合并、apply 与 ack 回执（含中断恢复）',
    web: 'desktop',
    desktop: 'real',
    note: '需要桌面客户端与 Git、已授权工作区及后端同步服务；需 project.sync，Web 端可复制交接摘要，不操作本机 Git；离线演示明确标注演示且不伪造 ACK。',
  },
  {
    id: 'team-audit',
    label: '团队与审计',
    description: '成员、角色与审计日志真实管理',
    web: 'real',
    desktop: 'real',
    note: '添加已有账号与查看审计分别需要权限（member.manage / audit.read）；服务端未提供接口时明确提示“服务端尚未提供”，不回退演示数据；离线本地演示数据全部标注演示。',
  },
  {
    id: 'auto-update',
    label: '桌面自动更新',
    description: '安装包检查更新 / 下载 / 静默安装',
    web: 'planned',
    desktop: 'planned',
    note: '未实现自动更新（electron-builder publish=null），不提供"检查更新成功"的假入口；升级通过重新下载安装包覆盖安装。',
  },
] as const

const CAPABILITY_MAP = new Map(CAPABILITIES.map((item) => [item.id, item]))

const STATE_LABEL: Record<CapabilityState, string> = {
  real: '真实',
  sim: '有限/演示',
  desktop: '桌面专属',
  planned: '计划中',
}

/** 平台状态中文标签 */
export function capabilityLabel(state: CapabilityState): string {
  return STATE_LABEL[state]
}

export interface CapabilitySummaryRow {
  id: string
  label: string
  description: string
  state: CapabilityState
  stateLabel: string
  note: string
}

export function getCapability(id: string): CapabilityEntry | undefined {
  return CAPABILITY_MAP.get(id)
}

/** 按平台汇总全部能力（可选过滤） */
export function capabilitySummary(platform: CapabilityPlatform): CapabilitySummaryRow[]
export function capabilitySummary(id: string, platform: CapabilityPlatform): CapabilitySummaryRow | null
export function capabilitySummary(
  idOrPlatform: string,
  platform?: CapabilityPlatform,
): CapabilitySummaryRow[] | CapabilitySummaryRow | null {
  const rowOf = (entry: CapabilityEntry, p: CapabilityPlatform): CapabilitySummaryRow => {
    const state = p === 'web' ? entry.web : entry.desktop
    return {
      id: entry.id,
      label: entry.label,
      description: entry.description,
      state,
      stateLabel: capabilityLabel(state),
      note: entry.note ?? '',
    }
  }
  if (platform) {
    const entry = CAPABILITY_MAP.get(idOrPlatform)
    return entry ? rowOf(entry, platform) : null
  }
  const p: CapabilityPlatform = idOrPlatform === 'desktop' ? 'desktop' : 'web'
  return CAPABILITIES.map((entry) => rowOf(entry, p))
}
