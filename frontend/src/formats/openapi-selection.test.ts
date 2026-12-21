import { describe, expect, it } from 'vitest'
import { exportOpenApi, parseOpenApiDocument } from './openapi'
import type { ApiItem } from '@/mocks/apis'

const make = (id: string): ApiItem => ({
  id,
  name: '同名',
  g: 0,
  m: 'GET',
  url: '{{baseUrl}}/orders/{{id}}',
  params: [['id', '', 'Path', id]],
  headers: [],
  body: '',
  auth: '无需认证',
  token: '',
  pre: '',
  post: '',
  assert: '',
})

describe('OpenAPI 按对象 ID 选择变体', () => {
  const a = make('a')
  const b = { ...make('b'), url: '/orders/{id}' }
  it('未选、选择多个或选择其他项目的对象都不能生成文档', () => {
    for (const keep of [[], ['a', 'b'], ['other']]) {
      const result = exportOpenApi([a, b], { format: 'json', keep })
      expect(result.text).toBeUndefined()
      expect(result.warnings.join()).toContain('GET /orders/{id}')
    }
  })
  it('按 ID 保留所选变体并列出损失，与顺序无关', () => {
    for (const apis of [
      [a, b],
      [b, a],
    ]) {
      const result = exportOpenApi(apis, { format: 'json', keep: ['a'] })
      expect(result.skipped.join()).toContain('b')
      expect(JSON.parse(result.text!).paths['/orders/{id}'].get.parameters[0].description).toBe('a')
    }
  })
  it('仅包含引用的本地模型，缺失的模型不能按同名回退', () => {
    const api: ApiItem = {
      ...a,
      m: 'POST',
      modelRefs: { request: 'local', responses: { 201: 'local' } },
    }
    const result = exportOpenApi([api], {
      format: 'json',
      models: [
        { id: 'other', name: 'Order', fields: [['wrong', 'string', '']] },
        { id: 'local', name: 'Order', fields: [['localField', 'integer', '']] },
      ],
    })
    expect(result.text).not.toContain('wrong')
    expect(result.text).toContain('localField')
    const op = JSON.parse(result.text!).paths['/orders/{id}'].post
    expect(op.requestBody.content['application/json'].schema.$ref).toBe(
      '#/components/schemas/Order',
    )
    expect(op.responses['201'].content['application/json'].schema.$ref).toBe(
      '#/components/schemas/Order',
    )
    expect(exportOpenApi([api], { format: 'json', models: [] }).warnings.join()).toContain('local')
  })
  it('匿名操作不生成 operationId，显式 ID、操作级参数覆盖和响应结构往返可读', () => {
    const parsed = parseOpenApiDocument({
      openapi: '3.1.0',
      components: {
        parameters: { Base: { name: 'q', in: 'query', description: 'base' } },
        responses: {
          Ok: {
            description: 'ok',
            content: {
              'application/json': {
                schema: { type: 'object', properties: { n: { type: 'integer' } } },
              },
            },
          },
        },
      },
      paths: {
        '/orders': {
          parameters: [{ $ref: '#/components/parameters/Base' }],
          get: {
            operationId: 'find',
            summary: '名称',
            parameters: [{ name: 'q', in: 'query', description: 'override' }],
            responses: { 201: { $ref: '#/components/responses/Ok' } },
          },
          post: { responses: { 204: { description: 'ok' } } },
        },
      },
    })
    const paths = JSON.parse(exportOpenApi(parsed.apis, { format: 'json' }).text!).paths
    expect(paths['/orders'].get.operationId).toBe('find')
    expect(paths['/orders'].post.operationId).toBeUndefined()
    expect(paths['/orders'].get.parameters).toMatchObject([{ description: 'override' }])
    expect(
      paths['/orders'].get.responses['201'].content['application/json'].schema.properties.n.type,
    ).toBe('integer')
  })
  it('明确提示悬空引用', () => {
    const parsed = parseOpenApiDocument({
      openapi: '3.1.0',
      paths: {
        '/x': {
          get: {
            parameters: [
              { name: 'q', in: 'query', schema: { $ref: '#/components/schemas/Unknown' } },
            ],
            responses: { 200: { $ref: '#/components/responses/Missing' } },
          },
        },
      },
    })
    expect(parsed.warnings.join()).toContain('#/components/responses/Missing')
    expect(parsed.warnings.join()).toContain('#/components/schemas/Unknown')
  })
  it('两组冲突都需解决，SSE 与相同的 HTTP 操作共享一个 OpenAPI 位置', () => {
    const apis: ApiItem[] = [
      a,
      { ...b, m: 'SSE' },
      { ...a, m: 'POST', id: 'c' },
      { ...b, m: 'POST', id: 'd' },
    ]
    expect(exportOpenApi(apis, { format: 'json', keep: ['a'] }).text).toBeUndefined()
    const result = exportOpenApi(apis, { format: 'json', keep: ['b', 'c'] })
    expect(result.skipped).toHaveLength(2)
    const slot = JSON.parse(result.text!).paths['/orders/{id}']
    expect(slot.get.responses[200].content['text/event-stream']).toBeDefined()
    expect(slot.post.parameters[0].description).toBe('a')
  })
  it('同名模型都被引用时为不同结构分配独立的名称，避免产生悬空引用', () => {
    const api: ApiItem = {
      ...a,
      m: 'POST',
      modelRefs: { request: 'in', responses: { 201: 'out' } },
    }
    const result = exportOpenApi([api], {
      format: 'json',
      models: [
        { id: 'in', name: 'Order', fields: [['sku', 'string', '']] },
        { id: 'out', name: 'Order', fields: [['receipt', 'integer', '']] },
      ],
    })
    const doc = JSON.parse(result.text!)
    const op = doc.paths['/orders/{id}'].post
    const request = op.requestBody.content['application/json'].schema.$ref.split('/').pop()
    const response = op.responses['201'].content['application/json'].schema.$ref.split('/').pop()
    expect(doc.components.schemas[request].properties.sku.type).toBe('string')
    expect(doc.components.schemas[response].properties.receipt.type).toBe('integer')
    expect(result.warnings.join()).toContain('Order_2')
  })
})
