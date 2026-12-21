import { expect, it } from 'vitest'
import { projectRequests } from '@/composables/useOnlineWorkbench'
import { mapSnapshotObject } from '@/stores/dataSource'
import { bindSchema, responseCheck } from './projectBindings'

const model = mapSnapshotObject(
  {
    object: {
      id: 'remote',
      kind: 'schema',
      name: 'Order',
      schema: { type: 'object', properties: { cloudCode: { type: 'string' } } },
    },
    digest: 'a',
  },
  0,
  7,
)
const media = { schema: { $ref: '#/components/schemas/Order' }, example: { cloudCode: 'X' } }
const api = mapSnapshotObject(
  {
    object: {
      id: 'endpoint',
      kind: 'operation',
      contract: {
        method: 'POST',
        path: '/cloud',
        requestBody: {
          content: { 'application/json': media, 'text/plain': { schema: { type: 'string' } } },
        },
        responses: { 201: { description: 'ok', content: { 'application/json': media } } },
      },
    },
    digest: 'b',
  },
  1,
  7,
)

it('解析同一快照的 ID、字段与示例，歧义引用不选中任一模型', () => {
  const item = projectRequests([api, model]).items[0]!
  expect(item.modelRefs).toEqual({ request: 'remote', responses: { 201: 'remote' } })
  expect(item.body).toContain('X')
  expect(JSON.stringify(item.docSections)).toContain('cloudCode')
  expect(
    projectRequests([api, model, { ...model, id: 'second' }]).items[0]?.modelRefs?.request,
  ).toBeUndefined()
  expect(projectRequests([api]).items[0]?.modelRefs?.request).toBeUndefined()
})
it('写入只替换指定位置，保留其余媒体和手工字段，拒绝跨分支 ID', () => {
  const result = bindSchema([api, model], api.id, 'response', '400', model.id)
  expect(result.ifDigest).toBe('b')
  expect(result.object).toMatchObject({
    contract: {
      requestBody: { content: { 'text/plain': { schema: { type: 'string' } } } },
      responses: {
        201: { description: 'ok' },
        400: { content: { 'application/json': { schema: media.schema } } },
      },
    },
  })
  expect(api.raw.contract).not.toHaveProperty('responses.400')
  expect(() => bindSchema([api], api.id, 'request', '', 'remote')).toThrow()
  expect(() => bindSchema([api, model], api.id, 'response', '__proto__', 'remote')).toThrow()
})

it('只用实际状态码的已保存定义核对字段，不借用同名模型或其他状态码', () => {
  const item = projectRequests([api, model]).items[0]!
  expect(responseCheck(item, 201, '{"cloudCode":123}', [model])).toContain('cloudCode')
  expect(responseCheck(item, 201, '{"cloudCode":"abc"}', [model])).toContain('未发现')
  expect(responseCheck(item, 404, '{}', [model])).toBe('')
  expect(responseCheck(item, 201, '{}', [{ ...model, id: 'elsewhere' }])).toBe('')
})
