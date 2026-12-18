/**
 * 接口文档 Markdown 生成不变量：标题/方法地址、参数表过滤禁用行、
 * 无参数/无示例的明确留空文案、多示例标题携带状态码与名称。
 */
import { describe, expect, it } from 'vitest'
import { apiMarkdown } from '@/formats/markdown'
import type { ApiItem } from '@/mocks/apis'

const item = (params: unknown[][] = []): ApiItem =>
  ({ name: '创建订单', m: 'POST', url: '/v1/orders', params }) as unknown as ApiItem

describe('apiMarkdown', () => {
  it('标题与方法地址行', () => {
    const md = apiMarkdown(item(), {})
    expect(md.startsWith('# 创建订单\n')).toBe(true)
    expect(md).toContain('`POST /v1/orders`')
  })
  it('参数表过滤禁用行（第 5 列 truthy）', () => {
    const md = apiMarkdown(
      item([
        ['orderId', '', 'Path', '订单编号', false],
        ['debug', '', 'Query', '调试开关', true],
      ]),
      {},
    )
    expect(md).toContain('|orderId|Path|订单编号|')
    expect(md).not.toContain('debug')
  })
  it('无参数明确留空文案', () => {
    expect(apiMarkdown(item(), {})).toContain('无请求参数。')
  })
  it('无示例明确留空文案（不回落演示数据）', () => {
    expect(apiMarkdown(item(), {})).toContain('暂无保存的响应示例')
  })
  it('summary 输出且 trim', () => {
    expect(apiMarkdown(item(), { summary: '  创建一笔订单  ' })).toContain('创建一笔订单')
  })
  it('多示例优先输出，标题携带状态码与名称', () => {
    const md = apiMarkdown(item(), {
      example: { single: true },
      examples: [
        { payload: { ok: true }, meta: { status: 200, statusText: 'OK', name: '成功' } },
        { payload: { error: 'x' }, meta: { status: 400, name: '失败' } },
      ],
    })
    expect(md).toContain('## 返回示例（200 OK · 成功）')
    expect(md).toContain('## 返回示例（400 · 失败）')
    expect(md).not.toContain('single')
  })
  it('单示例回退：example + exampleMeta', () => {
    const md = apiMarkdown(item(), { example: { a: 1 }, exampleMeta: { status: 201 } })
    expect(md).toContain('## 返回示例（201）')
    expect(md).toContain('"a": 1')
  })
})