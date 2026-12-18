/**
 * GraphQL 本地 Schema 解析与查询校验不变量（F-10 离线能力根基）：
 * SDL / introspection 双形态、包装类型名、描述剥离、未知字段路径提示。
 */
import { describe, expect, it } from 'vitest'
import {
  baseTypeName,
  parseGraphqlSchema,
  searchSchema,
  validateGqlQuery,
} from '@/utils/graphqlSchema'

const SDL = `
"""订单查询入口"""
type Query {
  order(id: ID!): Order
  orders(filter: OrderFilter, first: Int = 10): [Order!]!
}
# 订单实体
type Order {
  id: ID!
  status: OrderStatus
}
enum OrderStatus { PAID SHIPPED }
input OrderFilter { status: OrderStatus = PAID }
scalar DateTime
union SearchResult = Order | Error
type Error { message: String }
`

describe('baseTypeName', () => {
  it('剥离 NonNull / List 包装', () => {
    expect(baseTypeName('[Order!]!')).toBe('Order')
    expect(baseTypeName('ID!')).toBe('ID')
    expect(baseTypeName('  String  ')).toBe('String')
  })
})

describe('parseGraphqlSchema · SDL', () => {
  it('类型 / 字段 / 参数 / 枚举 / 联合 / 标量全形态', () => {
    const { schema, error } = parseGraphqlSchema(SDL)
    expect(error).toBeUndefined()
    expect(schema!.source).toBe('sdl')
    const q = schema!.byName['Query']!
    expect(q.kind).toBe('type')
    const order = q.fields.find((f) => f.name === 'order')!
    expect(order.type).toBe('Order')
    expect(order.args).toEqual([{ name: 'id', type: 'ID!' }])
    const orders = q.fields.find((f) => f.name === 'orders')!
    expect(orders.type).toBe('[Order!]!')
    // 参数默认值剥离
    expect(orders.args.find((a) => a.name === 'first')!.type).toBe('Int')
    expect(schema!.byName['OrderStatus']!.values).toEqual(['PAID', 'SHIPPED'])
    expect(schema!.byName['OrderFilter']!.kind).toBe('input')
    expect(schema!.byName['DateTime']!.kind).toBe('scalar')
    expect(schema!.byName['SearchResult']!.fields.map((f) => f.name)).toEqual(['Order', 'Error'])
  })
  it('描述（""" 与 # 注释）不进入字段解析', () => {
    const { schema } = parseGraphqlSchema(SDL)
    expect(schema!.byName['Order']!.fields.map((f) => f.name)).toEqual(['id', 'status'])
  })
})

describe('parseGraphqlSchema · introspection', () => {
  const intro = {
    __schema: {
      types: [
        {
          name: 'Query',
          kind: 'OBJECT',
          fields: [
            {
              name: 'order',
              type: { kind: 'NON_NULL', ofType: { kind: 'OBJECT', name: 'Order' } },
              args: [{ name: 'id', type: { kind: 'NON_NULL', ofType: { kind: 'SCALAR', name: 'ID' } } }],
            },
          ],
        },
        { name: '__Schema', kind: 'OBJECT' },
      ],
    },
  }
  it('包装类型还原与 __ 内部类型过滤', () => {
    const { schema } = parseGraphqlSchema(JSON.stringify(intro))
    expect(schema!.source).toBe('introspection')
    expect(schema!.byName['__Schema']).toBeUndefined()
    const f = schema!.byName['Query']!.fields[0]!
    expect(f.type).toBe('Order!')
    expect(f.args[0]!.type).toBe('ID!')
  })
  it('data.__schema 包裹形态兼容', () => {
    const { schema } = parseGraphqlSchema(JSON.stringify({ data: intro }))
    expect(schema!.byName['Query']).toBeDefined()
  })
})

describe('parseGraphqlSchema · 错误路径', () => {
  it('空内容 / 无类型 SDL / 损坏 JSON / 无类型 introspection', () => {
    expect(parseGraphqlSchema('  ').error).toContain('为空')
    expect(parseGraphqlSchema('hello world').error).toContain('未识别到')
    expect(parseGraphqlSchema('{bad json').error).toContain('解析失败')
    expect(parseGraphqlSchema('{"__schema":{"types":[]}}').error).toContain('没有可用类型')
  })
})

describe('searchSchema', () => {
  it('不区分大小写命中类型与字段', () => {
    const { schema } = parseGraphqlSchema(SDL)
    const hits = searchSchema(schema, 'ORDER')
    expect(hits.some((h) => h.typeName === 'Order')).toBe(true)
    expect(hits.some((h) => h.typeName === 'Query' && h.field?.name === 'order')).toBe(true)
  })
  it('null schema 返回空', () => {
    expect(searchSchema(null, 'x')).toEqual([])
  })
})

describe('validateGqlQuery', () => {
  const { schema } = parseGraphqlSchema(SDL)
  it('合法查询（含参数与嵌套）无错误', () => {
    expect(validateGqlQuery(schema, '{ order(id: "1") { id status } }')).toEqual([])
  })
  it('未知根字段 / 嵌套未知字段给出路径', () => {
    expect(validateGqlQuery(schema, '{ bogus }')).toEqual(['bogus'])
    expect(validateGqlQuery(schema, '{ order { nope } }')).toEqual(['order.nope'])
  })
  it('别名按真实字段名校验', () => {
    expect(validateGqlQuery(schema, 'query Q { a: order { id } }')).toEqual([])
    expect(validateGqlQuery(schema, '{ a: bogus }')).toEqual(['bogus'])
  })
  it('mutation 根类型缺失时字段被标记', () => {
    expect(validateGqlQuery(schema, 'mutation { createOrder { id } }')).toEqual(['createOrder'])
  })
  it('fragment 定义与展开不产生误报', () => {
    expect(validateGqlQuery(schema, 'fragment F on Order { id } { order { ...F } }')).toEqual([])
  })
  it('内联片段按声明类型校验选择集', () => {
    expect(validateGqlQuery(schema, '{ order { ... on Order { id } } }')).toEqual([])
    expect(validateGqlQuery(schema, '{ order { ... on Order { nope } } }')).toEqual(['order.nope'])
  })
  it('null schema 不校验', () => {
    expect(validateGqlQuery(null, '{ whatever }')).toEqual([])
  })
})