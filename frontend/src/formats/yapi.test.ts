import { describe, it, expect } from 'vitest'
import { convertYapi, prepareOnlineImport } from './yapi'
import { parseOpenApi } from './openapi'

const encode = (v: unknown) => new TextEncoder().encode(JSON.stringify(v))
const row = {
  title: '详情',
  method: 'GET',
  path: '/order/:id',
  req_params: [{ name: 'id' }],
  req_query: [{ name: 'page', required: '1' }],
  req_headers: [{ name: 'token', value: 'do-not-copy' }],
  res_body_type: 'json',
  res_body_is_json_schema: true,
  res_body: '{"type":"array","items":{"type":"integer"}}',
}
describe('YApi 分组导入', () => {
  it('保留目录、请求和响应，转换结果稳定，不复制请求头实值', () => {
    const raw = encode([
      {
        name: '订单',
        list: [
          row,
          {
            ...row,
            method: 'POST',
            req_body_type: 'json',
            req_body_is_json_schema: true,
            req_body_other: '{"type":"object","properties":{"total":{"type":"integer"}}}',
          },
        ],
      },
    ])
    const prepared = prepareOnlineImport(raw)
    expect(prepared.error).toBe('')
    expect(prepared.bytes).toEqual(prepareOnlineImport(raw).bytes)
    expect(prepared.yapi).toMatchObject({ folders: 1, count: 2 })
    const json = new TextDecoder().decode(prepared.bytes)
    expect(json).not.toContain('do-not-copy')
    const path = JSON.parse(json).paths['/order/{id}']
    expect(path.get.tags).toEqual(['订单'])
    expect(path.get.parameters.map((p: { in: string }) => p.in)).toEqual([
      'path',
      'query',
      'header',
    ])
    expect(path.get.responses[200].content['application/json'].schema.items.type).toBe('integer')
    expect(path.post.requestBody.content['application/json'].schema.properties.total.type).toBe(
      'integer',
    )
    expect(parseOpenApi(json).apis).toHaveLength(2)
  })
  it('上传字段使用文件选择器', () => {
    const y = convertYapi(
      JSON.stringify([
        {
          name: '资料',
          list: [
            {
              ...row,
              method: 'POST',
              req_body_type: 'form',
              req_body_form: [{ name: 'upload', type: 'file' }],
            },
          ],
        },
      ]),
    )
    expect(parseOpenApi(y!.json).apis[0]).toMatchObject({
      bodyType: 'multipart',
      bodyFields: [['upload', '', 'file', '']],
    })
  })
  it('阻止重复接口、损坏的 JSON 和未知数组，原样保留普通文档', () => {
    expect(prepareOnlineImport(encode([{ name: '订单', list: [row, row] }])).error).toContain(
      '重复',
    )
    expect(
      prepareOnlineImport(encode([{ name: '订单', list: [{ ...row, res_body: 'bad' }] }])).error,
    ).toContain('格式有误')
    expect(prepareOnlineImport(encode([1])).error).toContain('数组')
    const raw = encode({ openapi: '3.1.0', paths: {} })
    expect(prepareOnlineImport(raw).bytes).toBe(raw)
  })
})
