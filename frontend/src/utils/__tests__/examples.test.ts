/**
 * 响应示例选择不变量：默认示例优先、回退第一个、无示例不回落演示数据；
 * 示例正文合法 JSON 解析、非法保留原文。
 */
import { describe, expect, it } from 'vitest'
import { examplePayload, pickExample } from '@/utils/examples'
import type { ApiItem, ResponseExample } from '@/mocks/apis'

const ex = (id: string, body: string): ResponseExample =>
  ({ id, body }) as unknown as ResponseExample

const item = (examples: ResponseExample[], defaultExampleId?: string): ApiItem =>
  ({ examples, defaultExampleId }) as unknown as ApiItem

describe('pickExample', () => {
  it('默认示例优先于第一个', () => {
    const list = [ex('e1', '{}'), ex('e2', '{"a":1}')]
    expect(pickExample(item(list, 'e2'))?.id).toBe('e2')
  })
  it('默认 ID 不存在时回退第一个', () => {
    const list = [ex('e1', '{}'), ex('e2', '{}')]
    expect(pickExample(item(list, 'missing'))?.id).toBe('e1')
  })
  it('无默认 ID 取第一个', () => {
    expect(pickExample(item([ex('e1', '{}')]))?.id).toBe('e1')
  })
  it('无示例 / 空 item 返回 undefined（不回落演示数据）', () => {
    expect(pickExample(item([]))).toBeUndefined()
    expect(pickExample(null)).toBeUndefined()
    expect(pickExample(undefined)).toBeUndefined()
  })
})

describe('examplePayload', () => {
  it('合法 JSON 解析为对象', () => {
    expect(examplePayload(ex('e', '{"a":1}'))).toEqual({ a: 1 })
  })
  it('非法 JSON 保留原文', () => {
    expect(examplePayload(ex('e', 'not json'))).toBe('not json')
  })
  it('空白正文返回空串', () => {
    expect(examplePayload(ex('e', '   '))).toBe('')
  })
})