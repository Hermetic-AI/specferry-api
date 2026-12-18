import { expect, it } from 'vitest'
import { caseVars, generateSample, mockResult } from '../endpointChecks'
import { exportHtml } from '../docExport'
import { makeDocumentation, type DocField } from '../apiDocumentation'
import { convertYapi } from '../../formats/yapi'
import { parseOpenApiDocument } from '../../formats/openapi'

it('从嵌套字段生成可运行的 Mock，不把对象数组展平', () => {
  const field = (name: string, type: string, depth: number, example?: string): DocField => ({
    name,
    type,
    depth,
    example,
    required: true,
    description: '',
  })
  const body = generateSample([
    field('data', 'object[]', 0),
    field('name', 'string', 1, '杭州'),
    field('valid', 'boolean', 1, 'true'),
    field('count', 'integer', 0, '1'),
  ])
  expect(JSON.parse(body)).toEqual({ data: [{ name: '杭州', valid: true }], count: 1 })
  expect(mockResult({ status: 204, body }).body).toBe('')
  expect(mockResult({ status: 409, body }).bodySize).toBe(new TextEncoder().encode(body).length)
  expect(caseVars('{"id":123}')).toEqual({ id: '123' })
  expect(() => caseVars('[]')).toThrow()
})

it('HTML 导出按文本处理接口和字段说明', () => {
  const html = exportHtml('<img>', [
    {
      name: '<svg>',
      path: '/a',
      method: 'GET',
      description: '<script>alert(1)</script>',
      sections: [],
    },
  ])
  expect(html).not.toMatch(/<script|<img|<svg/)
  expect(html).toContain('&lt;script&gt;')
})

// 可选本机样本。只打印统计信息，不将业务数据写入仓库或网络。
it.skipIf(!process.env.SF_YAPI_SAMPLE)('完整 YApi 文件可生成字段说明与响应结构', async () => {
  const { readFileSync } = await import('node:fs')
  const raw = readFileSync(process.env.SF_YAPI_SAMPLE!, 'utf8')
  const result = convertYapi(raw)!
  const parsed = parseOpenApiDocument(JSON.parse(result.json))
  expect(parsed.apis).toHaveLength(result.count)
  const docs = parsed.apis.map(makeDocumentation)
  const sections = docs.flatMap((d) => d.sections)
  const fields = sections.flatMap((s) => s.fields)
  console.log({
    apis: docs.length,
    folders: result.folders,
    requestBodies: sections.filter((s) => s.title.startsWith('请求体')).length,
    responseTables: sections.filter((s) => s.title.startsWith('响应 ') && s.fields.length).length,
    fields: fields.length,
    nested: fields.filter((f) => f.depth).length,
    notes: fields.filter((f) => f.description).length,
    bytes: new TextEncoder().encode(JSON.stringify(docs)).length,
  })
  expect(fields.some((f) => f.depth > 0 && f.description)).toBe(true)
})
