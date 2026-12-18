/**
 * 平台错误归一：toApiError 解析服务端 ApiError / 非 JSON / traceId 回退，
 * platformErrorInfo 保留 401 / 403 / 超时 / 取消语义。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  ApiError,
  request,
  setForbiddenHandler,
  setUnauthorizedHandler,
  toApiError,
} from '@/api/http'
import { platformErrorInfo } from '@/stores/platform'

afterEach(() => {
  setUnauthorizedHandler(null)
  setForbiddenHandler(null)
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('toApiError', () => {
  it('解析统一 ApiError JSON（code / message / traceId / errors[]）', () => {
    const headers = new Headers({ 'X-Trace-Id': 'header-trace' })
    const body = JSON.stringify({
      code: 'VALIDATION_FAILED',
      message: '字段校验失败',
      traceId: 'body-trace',
      timestamp: '2026-12-17T00:00:00Z',
      errors: [
        { field: 'name', code: 'REQUIRED', message: '名称必填' },
        { field: 123, message: '' },
        null,
      ],
    })
    const err = toApiError(422, 'POST', '/v1/projects', headers, body)
    expect(err).toBeInstanceOf(ApiError)
    expect(err.status).toBe(422)
    expect(err.code).toBe('VALIDATION_FAILED')
    expect(err.message).toBe('字段校验失败')
    expect(err.traceId).toBe('body-trace')
    expect(err.timestamp).toBe('2026-12-17T00:00:00Z')
    expect(err.errors).toEqual([{ field: 'name', code: 'REQUIRED', message: '名称必填' }])
    expect(err.detail).toContain('traceId=body-trace')
  })

  it('401 / 403 保留状态码；body 缺 traceId 时回退响应头', () => {
    const headers = new Headers({ 'X-Trace-Id': 'h-trace' })
    const e401 = toApiError(401, 'GET', '/v1/contracts', headers, JSON.stringify({ code: 'UNAUTHORIZED', message: '未登录' }))
    expect(e401.status).toBe(401)
    expect(e401.code).toBe('UNAUTHORIZED')
    expect(e401.traceId).toBe('h-trace')

    const e403 = toApiError(403, 'POST', '/v1/contracts/publish', headers, JSON.stringify({ code: 'FORBIDDEN', message: '权限不足' }))
    expect(e403.status).toBe(403)
    expect(e403.code).toBe('FORBIDDEN')
  })

  it('非 JSON / 网关错误保留状态码与路径，rawBody 截断', () => {
    const body = '<html>' + 'x'.repeat(2000) + '</html>'
    const err = toApiError(502, 'GET', '/v1/meta', new Headers(), body)
    expect(err.code).toBe('HTTP_502')
    expect(err.message).toContain('HTTP 502')
    expect(err.message).toContain('/v1/meta')
    expect(err.rawBody?.length).toBeLessThanOrEqual(1000)
  })
})

describe('platformErrorInfo', () => {
  it('ApiError 401 / 403 保留 code / traceId / status / errors', () => {
    const e401 = toApiError(
      401,
      'GET',
      '/v1/auth/me',
      new Headers(),
      JSON.stringify({ code: 'SESSION_EXPIRED', message: '会话过期', traceId: 't-1' }),
    )
    const info401 = platformErrorInfo(e401)
    expect(info401).toMatchObject({
      code: 'SESSION_EXPIRED',
      message: '会话过期',
      traceId: 't-1',
      status: 401,
      timeout: false,
      network: false,
      aborted: false,
    })
    const info403 = platformErrorInfo(
      toApiError(403, 'PUT', '/v1/contracts', new Headers(), JSON.stringify({ code: 'FORBIDDEN', message: '禁止' })),
    )
    expect(info403.status).toBe(403)
    expect(info403.code).toBe('FORBIDDEN')
  })

  it('超时与取消标记明确（不把未知结果标为成功）', () => {
    const timeout = new ApiError({
      status: 0,
      code: 'TIMEOUT',
      message: '请求超时，结果可能未知',
      method: 'POST',
      path: '/v1/releases',
      timeout: true,
    })
    expect(platformErrorInfo(timeout)).toMatchObject({
      code: 'TIMEOUT',
      status: 0,
      timeout: true,
      aborted: false,
    })
    const aborted = new ApiError({
      status: 0,
      code: 'ABORTED',
      message: '请求已取消',
      method: 'POST',
      path: '/v1/releases',
      aborted: true,
    })
    expect(platformErrorInfo(aborted)).toMatchObject({ code: 'ABORTED', aborted: true, timeout: false })
  })

  it('普通 Error 与非 Error 归一为 ERROR', () => {
    expect(platformErrorInfo(new Error('boom'))).toMatchObject({
      code: 'ERROR',
      message: 'boom',
      status: 0,
      traceId: '',
    })
    expect(platformErrorInfo('raw')).toMatchObject({ code: 'ERROR', message: 'raw' })
  })
})

describe('request 401 / 403 全局处理器', () => {
  it('401 触发 unauthorized 处理器且不重复回调；403 触发 forbidden 处理器', async () => {
    const onUnauthorized = vi.fn()
    const onForbidden = vi.fn()
    setUnauthorizedHandler(onUnauthorized)
    setForbiddenHandler(onForbidden)
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({
        ok: false,
        status: 401,
        headers: new Headers({ 'X-Trace-Id': 't-401' }),
        text: async () => JSON.stringify({ code: 'UNAUTHORIZED', message: '未登录' }),
      })
      .mockResolvedValueOnce({
        ok: false,
        status: 403,
        headers: new Headers(),
        text: async () => JSON.stringify({ code: 'FORBIDDEN', message: '权限不足' }),
      })
    vi.stubGlobal('fetch', fetchMock)

    await expect(request('/v1/contracts')).rejects.toMatchObject({ status: 401, code: 'UNAUTHORIZED' })
    expect(onUnauthorized).toHaveBeenCalledTimes(1)
    expect(onUnauthorized.mock.calls[0]?.[0]).toMatchObject({
      path: '/v1/contracts',
      method: 'GET',
    })

    await expect(request('/v1/contracts/publish', { method: 'POST', csrf: false, json: {} })).rejects.toMatchObject({
      status: 403,
    })
    expect(onForbidden).toHaveBeenCalledTimes(1)
    expect(onForbidden.mock.calls[0]?.[0]?.path).toBe('/v1/contracts/publish')
  })
})
