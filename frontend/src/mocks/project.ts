/**
 * 协作域模拟数据（原型 SpecFerry.html / proto0.pretty.js 的 envs、members、audit、
 * formats、roles、models、同步/测试静态文案等段落的 1:1 移植）。
 * 本文件只是只读种子；运行时可变副本由 @/stores/project 的 useProject() 持有。
 */

/** 演示数据标记：本文件全部为演示种子；未登录（本地模式）的视图据此显式标注「演示」 */
export const IS_DEMO = true

/** 环境：[名称, baseUrl, 示例订单号]（原型 45-50 行 envs；v1 遗留形状，仅兼容迁移） */
export type EnvTuple = [name: string, url: string, orderId: string]

/** 变量行（任意键值，可标记 secret；secret 只在界面掩码显示，导出时脱敏） */
export interface EnvVar {
  key: string
  value: string
  secret?: boolean
  enabled?: boolean
  note?: string
}

/** 环境（v2：任意变量集合；兼容旧三元组） */
export interface Environment {
  id: string
  name: string
  vars: EnvVar[]
}

/** 成员：[姓名, 邮箱, 角色]（原型 605-610 行 members） */
export type MemberTuple = [name: string, email: string, role: string]

/** 同步冲突解决的选择（原型 conflict 变量：'' / '本地' / 'Web'） */
export type ConflictPick = '' | '本地' | 'Web'

/** 数据模型字段：[字段名称, 类型, 说明] */
export type ModelField = [name: string, type: string, desc: string]

/** 测试场景步骤：接口索引 + 断言脚本（原型 [1, 0, 10] 三步编排） */
export interface ScenarioStep {
  apiIndex: number
  script: string
}

/* ------------------------------------------------------------------ */
/* 环境（原型 45-50 行）                                                */
/* ------------------------------------------------------------------ */
export const ENV_SEED: EnvTuple[] = [
  ['开发环境', 'https://dev.api.specferry.test', 'ORD-20261216-001'],
  ['测试环境', 'https://qa.api.specferry.test', 'ORD-QA-208'],
  ['生产环境', 'https://api.specferry.test', 'ORD-PROD-001'],
  ['本地环境', 'http://localhost:8080', 'ORD-LOCAL-01'],
]

/** 由旧三元组生成 v2 环境（保留 baseUrl / orderId / accessToken 三个种子变量） */
export function envFromTuple(t: EnvTuple, i = 0): Environment {
  return {
    id: 'env-' + i + '-' + Math.random().toString(36).slice(2, 7),
    name: t[0],
    vars: [
      { key: 'baseUrl', value: t[1], note: '目标服务地址' },
      { key: 'orderId', value: t[2], note: '示例订单号' },
      { key: 'accessToken', value: 'demo-access-token', secret: true, note: '本机密钥（不导出）' },
    ],
  }
}

/** v2 环境种子（含任意变量示例） */
export function createEnvSeed(): Environment[] {
  const list = ENV_SEED.map((t, i) => envFromTuple(t, i))
  // 开发环境附送演示变量：展示任意键值 / 密钥变量能力
  list[0]!.vars.push(
    { key: 'apiKey', value: 'sk-demo-api-key', secret: true, note: 'API Key 示例' },
    { key: 'userId', value: 'U-10086', note: '示例用户 ID' },
  )
  return list
}

/** 全局变量种子（跨环境共享的低优先级变量） */
export const GLOBAL_VARS_SEED: EnvVar[] = [
  { key: 'client', value: 'specferry-workbench', note: '客户端标识' },
  { key: 'locale', value: 'zh-CN', note: '默认语言' },
]

/* ------------------------------------------------------------------ */
/* 团队 / 审计（原型 605-615 行）                                       */
/* ------------------------------------------------------------------ */
export const MEMBERS_SEED: MemberTuple[] = [
  ['林舟', 'lin@specferry.test', '管理员'],
  ['苏晴', 'su@specferry.test', '开发者'],
  ['许言', 'yan@specferry.test', '测试者'],
  ['陈可', 'ke@specferry.test', '文档编辑'],
]

export const AUDIT_SEED: string[] = [
  '林舟 · 发布了订单服务文档 v1.3',
  '许言 · 执行了下单回归测试',
  '苏晴 · 同步了接口定义',
]

/* ------------------------------------------------------------------ */
/* 格式 / 角色（原型 626-637 行）                                       */
/* ------------------------------------------------------------------ */
/** 导入导出文件格式，索引与原型 importFormat 对齐（6 = cURL，8 = SpecFerry JSON） */
export const FORMATS = [
  'OpenAPI 3.x',
  'Swagger 2.0',
  'Postman',
  'Apifox',
  'YApi',
  'HAR',
  'cURL',
  'Bruno',
  'SpecFerry JSON',
] as const

/** 项目角色真源在 @/stores/session（roles）；此处不重复定义 */

/** 角色权限矩阵：[角色, 编辑接口, 调试, 发布文档, 管理成员]（团队页第二个页签） */
export const ROLE_MATRIX: string[][] = [
  ['管理员', '✓', '✓', '✓', '✓'],
  ['开发者', '✓', '✓', '—', '—'],
  ['测试者', '—', '✓', '—', '—'],
  ['文档编辑', '—', '—', '✓', '—'],
  ['只读访客', '—', '—', '—', '—'],
]

/* ------------------------------------------------------------------ */
/* 接口说明文案（原型 2276-2305 行 httpDesc + summary 的协议分支）        */
/* ------------------------------------------------------------------ */
/** HTTP 接口默认说明，按接口索引对齐（原型 httpDesc，索引 0-9） */
export const HTTP_DESC: string[] = [
  '根据订单编号查询订单状态、金额及关联的商品和支付信息。',
  '提交商品编号与数量，创建订单并返回订单编号。',
  '按页查询当前账户下的订单。',
  '使用订单编号修改指定订单的商品信息。',
  '删除指定编号的订单。',
  '验证用户身份，获取会话信息。',
  '查询当前登录用户的个人资料。',
  '更新当前用户的基本资料。',
  '列出当前可用商品。',
  '查询指定商品的价格与名称。',
]

/** 特殊协议的默认说明（MCP transport 取原型 cfg 默认值 Streamable HTTP） */
export const SPECIAL_DESC: Record<string, string> = {
  MCP: '通过 Streamable HTTP 连接服务，发现并调用工具、读取资源或获取提示词。',
  A2A: '读取 Agent Card，查看智能体技能、通信方式和任务生命周期。',
  SSE: '订阅服务端推送的事件，按帧读取事件名称、编号和数据。',
  WS: '通过 WebSocket 建立双向连接，发送订阅消息并接收实时通知。',
}

/* ------------------------------------------------------------------ */
/* 自动化测试（原型 708-737 行 test 分支）                              */
/* ------------------------------------------------------------------ */
/** 订单全流程场景三步：创建订单 → 查询订单 → 订单事件流 */
export const SCENARIO_STEPS: ScenarioStep[] = [
  { apiIndex: 1, script: 'orderId ← $.data.orderId' },
  { apiIndex: 0, script: 'assertEq(status(), 200)' },
  { apiIndex: 10, script: 'event == order.paid' },
]

/* ------------------------------------------------------------------ */
/* 版本与同步（原型 739-797 行 sync 分支 + resolve 弹窗）                */
/* ------------------------------------------------------------------ */
/** 待同步变更表：[文件, 来源, 状态]，conflict 行随 conflict 状态变化 */
export const CHANGE_ROWS: [file: string, source: string, kind: 'conflict' | 'upload' | 'pull'][] = [
  ['get-order.yaml', '本地与 Web', 'conflict'],
  ['create-order.yaml', '本地', 'upload'],
  ['get-order.md', 'Web', 'pull'],
]

/** 代码扫描结构差异表：[来源, 字段, 变更] */
export const SCAN_DIFF_ROWS: [source: string, field: string, kind: 'add' | 'keep'][] = [
  ['OrderView', 'deliveryDate', 'add'],
  ['人工说明', 'get-order.md', 'keep'],
]

/** 冲突解决弹窗的三段路径（原型 resolve 弹窗） */
export const CONFLICT_BASELINE = '/v1/orders/{{orderId}}'
export const CONFLICT_LOCAL = '/v2/orders/{{orderId}}'
export const CONFLICT_WEB = '/internal/orders/{{orderId}}'

/** 同步采用 Web / 本地后 get-order 的新路径前缀（原型 sync 分支） */
export const SYNC_PREFIX: Record<'本地' | 'Web', string> = {
  本地: '/v2',
  Web: '/internal',
}

/* ------------------------------------------------------------------ */
/* 数据模型（原型 862-894 行 models 分支）                              */
/* ------------------------------------------------------------------ */
export const MODEL_SCHEMAS: { name: string; fields: ModelField[] }[] = [
  {
    name: 'Order',
    fields: [
      ['orderId', 'string', '订单编号'],
      ['status', 'string', '订单状态'],
      ['items', 'array', '订单明细'],
      ['amount', 'number', '订单金额'],
    ],
  },
  {
    name: 'Payment',
    fields: [
      ['method', 'string', '支付渠道'],
      ['paid', 'boolean', '已支付'],
    ],
  },
  {
    name: 'User',
    fields: [
      ['userId', 'string', '用户 ID'],
      ['nickname', 'string', '昵称'],
    ],
  },
]

/** 接受扫描提案后 Order 追加的字段（原型 applied 分支） */
export const MODEL_DELIVERY_FIELD: ModelField = ['deliveryDate', 'date', '预计送达日期']

/* ------------------------------------------------------------------ */
/* 设置页（原型 902-921 行 settings 分支）                              */
/* ------------------------------------------------------------------ */
/** 关于演示弹窗文案（原型 action "demo"） */
export const DEMO_TEXT =
  '当前为本地交互原型。请求、代码扫描、同步、发布和邀请均使用演示数据。修改只保留到本次页面刷新。'

/* ------------------------------------------------------------------ */
/* 共享小工具                                                          */
/* ------------------------------------------------------------------ */
/** 请求方法展示文本：DELETE 缩写为 DEL（原型 method() 辅助） */
export const methodLabel = (m: string): string => (m === 'DELETE' ? 'DEL' : m)
