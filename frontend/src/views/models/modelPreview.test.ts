import { describe, expect, it } from 'vitest'
import { highlightJson, previewTree } from './modelPreview'

describe('字段结构与示例', () => {
  it('展开对象与列表引用，循环处截断，兄弟字段互不影响', () => {
    const ref = { $ref: '#/components/schemas/Employee' }
    const employee = {
      type: 'object',
      required: ['id'],
      properties: { id: { type: 'integer', example: 42 }, manager: ref },
    }
    const { root } = previewTree(
      { properties: { owner: ref, team: { type: 'array', items: ref } } },
      new Map([['Employee', employee]]),
    )
    expect(root.value).toEqual({
      owner: { id: 42, manager: null },
      team: [{ id: 42, manager: null }],
    })
    expect(root.children[0]?.children[0]).toMatchObject({ name: 'id', req: true })
    expect(root.children[1]?.children[0]?.uid).toBe('/team/id')
    expect(
      highlightJson(JSON.stringify(root.value, null, 2)).some((l) => l.uid === '/team/id'),
    ).toBe(true)
  })
  it('使用契约中的示例、缺省值和枚举值，保留 false 和零', () => {
    const schema = {
      properties: {
        amount: { type: 'number', example: 0 },
        required: { type: 'boolean', default: false },
        status: { type: 'string', enum: ['A', 'B'] },
      },
    }
    const { root } = previewTree(schema, new Map(), 1)
    expect(root.value).toEqual({ amount: 0, required: false, status: 'B' })
    expect(root.children[2]?.type).toBe('enum')
  })
  it('示例中的转义内容只作为文本输出', () => {
    const value = JSON.stringify({ 'a"/b': '<script> & “中文”' }, null, 2)
    const lines = highlightJson(value)
    expect(lines[1]?.uid).toBe('/a"~1b')
    expect(lines.map((l) => l.tokens.map((t) => t.text).join('')).join('\n')).toBe(value)
  })
})
