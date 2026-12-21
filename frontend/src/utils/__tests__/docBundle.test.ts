import { expect, it } from 'vitest'
import { documentSpec, planDocumentSpec } from '@/utils/docBundle'

it('同名同路径的选集须按 ID 指定保留项，损失逐项可见且对象 ID 不写入文档', () => {
  const entries = ['internal-A', 'internal-B', 'internal-C'].map((id, index) => ({
    id, directory: '订单', operationId: 'findOrder' + index, doc: {
      method: index === 2 ? 'WS' : 'POST', name: '订单', path: '/orders', description: '版' + index,
      sections: [],
    },
  }))
  const initial = planDocumentSpec(entries, {})
  expect(initial.conflicts[0]?.candidates.map(c => c.id)).toEqual(['internal-A', 'internal-B'])
  expect(initial.blocked).toBe(true)
  expect(() => documentSpec('订单', entries)).toThrow(/冲突/)
  const after = planDocumentSpec(entries, { 'POST /orders': 'internal-B' })
  expect(after.blocked).toBe(false)
  expect(after.skipped.join(' ')).toContain('internal-A')
  expect(after.skipped.join(' ')).toContain('internal-C')
  const { spec } = documentSpec('订单', after.selected)
  expect(spec.paths['/orders']?.post).toMatchObject({description: '版1', operationId: 'findOrder1'})
  expect(JSON.stringify(spec)).not.toContain('internal-')
})
