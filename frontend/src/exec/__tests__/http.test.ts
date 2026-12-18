/**
 * 请求构造与 HTTP 执行器边界：重定向选项（follow / manual）、认证与 Content-Type 注入、
 * 取消阶段归一与请求体校验错误，全部使用 mock fetch，不触网。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { execHttp } from '@/exec/http'
import type { ExecRequest } from '@/exec/types'

function makeReq(overrides: Partial<ExecRequest> = {}): ExecRequest {
  return {
    method: 'GET',
    url: 'https://api.example.test/v1/orders',
    headers: [],
    ...overrides,
  }
}

function mockResponse(init: {
  status?: number
  statusText?: string
  headers?: Record<string, string>
  type?: string
  url?: string
}): Response {
  const status = init.status ?? 200
  return {
    type: init.type ?? 'basic',
    status,
    statusText: init.statusText ?? 'OK',
    ok: status >= 200 && status < 300,
    url: init.url ?? 'https://api.example.test/v1/orders',
    headers: new Headers(init.headers ?? {}),
    body: null,
  } as unknown as Response
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('execHttp 请求构造', () => {
  it('默认跟随重定向（redirect: follow）；注入 Bearer、方法、Content-Type 且保留自定义头', async () => {
    const fetchMock = vi.fn(async () => mockResponse({ headers: { 'content-type': 'text/plain' } }))
    vi.stubGlobal('fetch', fetchMock)
    const res = await execHttp(
      makeReq({
        method: 'POST',
        headers: [
          ['X-Custom', 'yes'],
          ['Content-Type', 'application/vnd.api+json'],
        ],
        body: '{"a":1}',
        token: 'tok-1',
      }),
    )
    expect(res.ok).toBe(true)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('https://api.example.test/v1/orders')
    expect(init.method).toBe('POST')
    expect(init.redirect).toBe('follow')
    expect(init.credentials).toBe('omit')
    expect(init.body).toBe('{"a":1}')
    const headers = init.headers as Headers
    expect(headers.get('Authorization')).toBe('Bearer tok-1')
    expect(headers.get('X-Custom')).toBe('yes')
    // 已有 Content-Type 不被覆盖
    expect(headers.get('Content-Type')).toBe('application/vnd.api+json')
  })

  it('不跟随重定向时显式 redirect: manual；可读 3xx 记录为 redirects 中间跳', async () => {
    const fetchMock = vi.fn(async () =>
      mockResponse({
        status: 302,
        statusText: 'Found',
        headers: { location: 'https://api.example.test/v2/orders' },
      }),
    )
    vi.stubGlobal('fetch', fetchMock)
    const res = await execHttp(makeReq({ followRedirects: false }))
    const init = (fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1]
    expect(init.redirect).toBe('manual')
    expect(res.ok).toBe(true)
    expect(res.status).toBe(302)
    expect(res.redirects?.[0]).toMatchObject({
      url: 'https://api.example.test/v1/orders',
      method: 'GET',
      status: 302,
      location: 'https://api.example.test/v2/orders',
    })
    expect(res.events.some((e) => e.kind === 'message' && e.name === 'redirect')).toBe(true)
  })

  it('浏览器 opaque redirect（status 0）不当作成功响应', async () => {
    const fetchMock = vi.fn(async () => mockResponse({ status: 0, statusText: '', type: 'opaqueredirect' }))
    vi.stubGlobal('fetch', fetchMock)
    const res = await execHttp(makeReq({ followRedirects: false }))
    expect(res.ok).toBe(false)
    expect(res.status).toBe(0)
    expect(res.error?.phase).toBe('protocol')
    expect(res.error?.message).toContain('3xx')
  })

  it('GET 请求忽略 body；POST 无 Content-Type 时默认 application/json', async () => {
    const fetchMock = vi.fn(async () => mockResponse())
    vi.stubGlobal('fetch', fetchMock)
    await execHttp(makeReq({ method: 'GET', body: 'ignored' }))
    const getInit = (fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1]
    expect(getInit.body).toBeUndefined()

    await execHttp(makeReq({ method: 'POST', body: '{"x":1}' }))
    const postInit = (fetchMock.mock.calls[1] as unknown as [string, RequestInit])[1]
    expect(postInit.body).toBe('{"x":1}')
    expect((postInit.headers as Headers).get('Content-Type')).toBe('application/json')
  })

  it('请求体构造错误在发送前返回 protocol 阶段错误，不调用 fetch', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const res = await execHttp(makeReq({ method: 'POST', bodyError: 'GraphQL 变量不是合法 JSON' }))
    expect(fetchMock).not.toHaveBeenCalled()
    expect(res.ok).toBe(false)
    expect(res.error).toEqual({ phase: 'protocol', message: 'GraphQL 变量不是合法 JSON' })
  })

  it('外部取消信号已中止：错误阶段为 abort', async () => {
    const fetchMock = vi.fn(async () => {
      throw new Error('aborted')
    })
    vi.stubGlobal('fetch', fetchMock)
    const ctrl = new AbortController()
    ctrl.abort()
    const res = await execHttp(makeReq(), { signal: ctrl.signal })
    expect(res.ok).toBe(false)
    expect(res.error?.phase).toBe('abort')
  })

  it('fetch TypeError 无代理时归一为 cors（浏览器不可区分）', async () => {
    const fetchMock = vi.fn(async () => {
      throw new TypeError('Failed to fetch')
    })
    vi.stubGlobal('fetch', fetchMock)
    const res = await execHttp(makeReq())
    expect(res.ok).toBe(false)
    expect(res.error?.phase).toBe('cors')
    expect(res.error?.message).toContain('CORS')
  })
})
