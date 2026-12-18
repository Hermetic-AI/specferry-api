/**
 * 格式往返与脱敏边界：
 * - SpecFerry 本命格式默认导出不得泄露假密钥且可再次解析；完整备份保留值
 * - cURL / Postman / OpenAPI 关键字段往返
 */
import { describe, expect, it } from 'vitest'
import { buildCurl, parseCurl } from '@/formats/curl'
import { exportPostman, parsePostman } from '@/formats/postman'
import { exportOpenApi, parseOpenApi } from '@/formats/openapi'
import { SPEC_COLLECTION_KIND, exportSpecFerry, parseSpecFerry } from '@/formats/specferry'
import type { ApiItem } from '@/mocks/apis'

const SECRET_TOKEN = 'super-secret-token-123456'
const SECRET_PASSWORD = 'p@ssw0rd-secret-987'

function makeApi(overrides: Partial<ApiItem> = {}): ApiItem {
  return {
    id: 'api-order-create',
    g: 0,
    m: 'POST',
    name: '创建订单',
    url: '{{baseUrl}}/v1/orders/{{orderId}}',
    params: [
      ['orderId', '42', 'Path', '订单编号'],
      ['page', '1', 'Query', '页码'],
    ],
    headers: [
      ['Content-Type', 'application/json', 'Header', '类型'],
      ['Authorization', `Bearer ${SECRET_TOKEN}`, 'Header', '认证'],
    ],
    body: '{"name":"demo"}',
    bodyType: 'json',
    auth: 'Bearer Token',
    token: SECRET_TOKEN,
    authConfig: { password: SECRET_PASSWORD },
    pre: '',
    post: '',
    assert: '',
    description: '创建一笔订单',
    ...overrides,
  }
}

describe('SpecFerry 集合 JSON', () => {
  it('默认（share）导出脱敏：不泄露 token / 密码 / 敏感头，并标注 redacted', () => {
    const text = exportSpecFerry([makeApi()], undefined)
    const payload = JSON.parse(text) as { kind: string; redacted?: boolean; apis: ApiItem[] }
    expect(payload.kind).toBe(SPEC_COLLECTION_KIND)
    expect(payload.redacted).toBe(true)
    expect(text).not.toContain(SECRET_TOKEN)
    expect(text).not.toContain(SECRET_PASSWORD)
    expect(payload.apis[0]?.token).toBe('{{SECRET}}')
    const authHeader = payload.apis[0]?.headers.find((h) => h[0] === 'Authorization')
    expect(authHeader?.[1]).toBe('{{SECRET}}')
  })

  it('默认导出可再次解析：占位符被置空并给出补填警告，不当作真实密钥恢复', () => {
    const exported = exportSpecFerry([makeApi()], undefined)
    const parsed = parseSpecFerry(exported)
    expect(parsed.apis).toHaveLength(1)
    const api = parsed.apis[0]!
    expect(api.id).toBe('api-order-create')
    expect(api.m).toBe('POST')
    expect(api.url).toBe('{{baseUrl}}/v1/orders/{{orderId}}')
    expect(api.bodyType).toBe('json')
    expect(api.description).toBe('创建一笔订单')
    expect(api.token).toBe('')
    expect(JSON.stringify(parsed.apis)).not.toContain('{{SECRET}}')
    expect(JSON.stringify(parsed.apis)).not.toContain(SECRET_TOKEN)
    expect(parsed.warnings.some((w) => w.includes('凭据已脱敏'))).toBe(true)
  })

  it('完整备份（backup + includeSecrets）保留明文可无损往返；环境 secret 同步保留', () => {
    const env = {
      id: 'env-dev',
      name: '开发',
      vars: [{ key: 'token', value: SECRET_TOKEN, secret: true, note: '' }],
    }
    const exported = exportSpecFerry([makeApi()], [env], { mode: 'backup', includeSecrets: true })
    expect(exported).toContain(SECRET_TOKEN)
    const parsed = parseSpecFerry(exported)
    expect(parsed.apis[0]?.token).toBe(SECRET_TOKEN)
    expect(parsed.envs?.[0]?.vars[0]?.value).toBe(SECRET_TOKEN)
  })

  it('非集合 JSON / 非法 kind / 缺字段项被拒绝或剔除并报告', () => {
    expect(parseSpecFerry('not json').apis).toEqual([])
    expect(parseSpecFerry(JSON.stringify({ kind: 'other', apis: [] })).warnings[0]).toContain('kind')
    const bad = JSON.stringify({
      kind: SPEC_COLLECTION_KIND,
      version: 1,
      apis: [{ name: '缺地址', m: 'GET', g: 0 }],
    })
    const parsed = parseSpecFerry(bad)
    expect(parsed.apis).toEqual([])
    expect(parsed.warnings.some((w) => w.includes('已剔除'))).toBe(true)
  })
})

describe('cURL 往返', () => {
  it('buildCurl → parseCurl 保留方法 / 地址 / 认证 / 请求头 / JSON 请求体', () => {
    const cmd = buildCurl(makeApi())
    expect(cmd).toContain('curl -X POST')
    const parsed = parseCurl(cmd)
    const api = parsed.apis[0]!
    expect(api.m).toBe('POST')
    expect(api.url).toContain('{{baseUrl}}/v1/orders/42')
    expect(api.auth).toBe('Bearer Token')
    expect(api.token).toBe(SECRET_TOKEN)
    expect(api.headers.some((h) => h[0].toLowerCase() === 'content-type')).toBe(true)
    expect(JSON.parse(api.body)).toEqual({ name: 'demo' })
  })

  it('解析 cURL 单引号转义与无 -X 时携带 -d 默认为 POST', () => {
    const parsed = parseCurl(
      `curl 'https://api.example.test/v1/orders' -H 'X-Note: it'\\''s ok' --data-raw '{"a":1}'`,
    )
    const api = parsed.apis[0]!
    expect(api.m).toBe('POST')
    expect(api.url).toBe('https://api.example.test/v1/orders')
    expect(api.headers.find((h) => h[0] === 'X-Note')?.[1]).toBe("it's ok")
  })
})

describe('Postman Collection v2.1 往返', () => {
  it('exportPostman → parsePostman 保留方法 / 地址 / 查询参数 / 请求体 / 认证', () => {
    const api = makeApi({
      headers: [['Content-Type', 'application/json', 'Header', '类型']],
    })
    const exported = exportPostman([api], { title: '测试集合', baseUrl: 'https://api.example.test' })
    expect(exported.text).toBeTruthy()
    const parsed = parsePostman(exported.text!)
    expect(parsed.apis).toHaveLength(1)
    const back = parsed.apis[0]!
    expect(back.m).toBe('POST')
    expect(back.name).toBe('创建订单')
    expect(back.url).toContain('/v1/orders')
    expect(back.params.some((p) => p[0] === 'orderId' && p[2] === 'Path')).toBe(true)
    expect(back.params.some((p) => p[0] === 'page' && p[2] === 'Query')).toBe(true)
    expect(JSON.parse(back.body)).toEqual({ name: 'demo' })
    expect(back.auth).toBe('Bearer Token')
  })

  it('非 HTTP 协议跳过并计入损失清单', () => {
    const ws = makeApi({ id: 'ws-1', name: '实时消息', m: 'WS', url: 'ws://127.0.0.1:9000/ws' })
    const exported = exportPostman([ws])
    expect(exported.skipped).toHaveLength(1)
    expect(exported.text).toContain('item')
  })
})

describe('OpenAPI 3.1 往返', () => {
  it('exportOpenApi(JSON) → parseOpenApi 保留方法 / 路径参数 / 查询参数 / 请求体 / 认证', () => {
    const api = makeApi({ auth: 'Bearer Token', token: '{{accessToken}}' })
    const exported = exportOpenApi([api], { format: 'json', title: '订单 API', baseUrl: 'https://api.example.test' })
    expect(exported.text).toContain('openapi')
    expect(exported.data).toBeTruthy()
    const parsed = parseOpenApi(exported.text!)
    expect(parsed.apis).toHaveLength(1)
    const back = parsed.apis[0]!
    expect(back.m).toBe('POST')
    expect(back.name).toBe('创建订单')
    expect(back.url).toBe('{{baseUrl}}/v1/orders/{{orderId}}')
    expect(back.params.some((p) => p[0] === 'orderId' && p[2] === 'Path')).toBe(true)
    expect(back.params.some((p) => p[0] === 'page' && p[2] === 'Query')).toBe(true)
    // OpenAPI 由 JSON Schema 反推近似示例（字符串字段默认空串），保留字段结构即可
    expect(Object.keys(JSON.parse(back.body))).toEqual(['name'])
    expect(back.auth).toBe('Bearer Token')
    expect(parsed.envsHint).toContain('https://api.example.test')
  })

  it('exportOpenApi(YAML) 可被 parseOpenApi 解析；非 HTTP 协议跳过', () => {
    const yaml = exportOpenApi(
      [makeApi(), makeApi({ id: 'mcp-1', name: '工具服务', m: 'MCP', url: '{{baseUrl}}/mcp' })],
      { format: 'yaml' },
    )
    expect(yaml.skipped).toHaveLength(1)
    expect(yaml.text).toContain('openapi:')
    const parsed = parseOpenApi(yaml.text!)
    expect(parsed.apis).toHaveLength(1)
    expect(parsed.apis[0]?.url).toBe('{{baseUrl}}/v1/orders/{{orderId}}')
  })
})
