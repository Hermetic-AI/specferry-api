/**
 * 数据模型域 Mock 数据：Order / Payment / User 初始 schema。
 * 字段数据与 @/mocks/project 的 MODEL_SCHEMAS 同源（只读引用，不复制两份），
 * 在此补充实体描述后作为 models store 的首次种子。
 */

/** 数据模型字段：[字段名称, 类型, 说明, 是否必填?]（字段名可写嵌套路径如 payment.method） */
export type ModelField = [name: string, type: string, note: string, required?: boolean]

/** 数据模型：稳定 ID + 名称 + 可选描述 + 字段行 */
export interface ModelSchema {
  /** 稳定 ID：接口 modelRefs 引用它，改名 / 移动后关联不变 */
  id: string
  name: string
  description?: string
  fields: ModelField[]
}

/** 字段类型下拉选项（行内编辑用；支持对象与数组） */
export const MODEL_FIELD_TYPES = ['string', 'number', 'boolean', 'array', 'object', 'date'] as const

/** 首次种子：三份初始 schema（fields 深拷贝自 mocks/project，避免共享可变引用） */
export const MODEL_SEED: ModelSchema[] = [
  {
    id: 'model-order',
    name: 'Order',
    description: '订单主实体：状态、金额与关联明细。',
    fields: [
      ['orderId', 'string', '订单编号', true],
      ['status', 'string', '订单状态', true],
      ['items', 'array', '订单明细'],
      ['amount', 'number', '订单金额', true],
    ],
  },
  {
    id: 'model-payment',
    name: 'Payment',
    description: '支付单实体：渠道与支付结果。',
    fields: [
      ['method', 'string', '支付渠道', true],
      ['paid', 'boolean', '已支付', true],
    ],
  },
  {
    id: 'model-user',
    name: 'User',
    description: '用户资料实体。',
    fields: [
      ['userId', 'string', '用户 ID', true],
      ['nickname', 'string', '昵称'],
    ],
  },
]
