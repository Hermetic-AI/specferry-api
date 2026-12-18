/**
 * PlatformErrorBox 组件：保留 code / traceId / message / 字段级错误，
 * 401 / 403 / 超时 / 断网分支给出准确说明；复制按钮写入完整错误文本。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import type { PlatformErrorInfo } from '@/stores/platform'

function makeInfo(patch: Partial<PlatformErrorInfo> = {}): PlatformErrorInfo {
  return {
    code: 'HTTP_500',
    message: '服务端内部错误',
    traceId: 'trace-abc',
    status: 500,
    at: '2026-12-17T00:00:00.000Z',
    detail: 'HTTP_500 · 服务端内部错误 · traceId=trace-abc',
    timeout: false,
    network: false,
    aborted: false,
    ...patch,
  }
}

function mountBox(info: PlatformErrorInfo | null) {
  const pinia = createPinia()
  setActivePinia(pinia)
  return mount(PlatformErrorBox, {
    props: { info },
    global: { plugins: [pinia] },
  })
}

afterEach(() => {
  vi.restoreAllMocks()
})

describe('PlatformErrorBox', () => {
  it('info 为 null 时不渲染', () => {
    const wrapper = mountBox(null)
    expect(wrapper.find('.notice').exists()).toBe(false)
  })

  it('渲染 code / traceId / message 与字段级错误', () => {
    const wrapper = mountBox(
      makeInfo({
        code: 'VALIDATION_FAILED',
        message: '字段校验失败',
        traceId: 'trace-1',
        status: 422,
        errors: [{ field: 'name', code: 'REQUIRED', message: '名称必填' }],
      }),
    )
    const text = wrapper.text()
    expect(text).toContain('VALIDATION_FAILED')
    expect(text).toContain('traceId trace-1')
    expect(text).toContain('字段校验失败')
    expect(text).toContain('name')
    expect(text).toContain('名称必填')
    expect(text).toContain('REQUIRED')
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })

  it('401 / 403 / 超时 / 断网提示各自准确且不误报成功', () => {
    expect(mountBox(makeInfo({ status: 401, code: 'UNAUTHORIZED' })).text()).toContain(
      '未登录或登录已失效',
    )
    expect(mountBox(makeInfo({ status: 403, code: 'FORBIDDEN' })).text()).toContain(
      '权限不足或已被撤销',
    )
    expect(mountBox(makeInfo({ code: 'SESSION_EXPIRED', status: 401 })).text()).toContain(
      '会话已过期',
    )
    expect(mountBox(makeInfo({ timeout: true, code: 'TIMEOUT', status: 0 })).text()).toContain(
      '请求超时，结果未知',
    )
    expect(mountBox(makeInfo({ network: true, code: 'NETWORK_ERROR', status: 0 })).text()).toContain(
      '未将失败标记为成功',
    )
  })

  it('点击复制追踪号写入 code / message / 字段错误 / traceId / 时间', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    })
    const wrapper = mountBox(
      makeInfo({
        code: 'FORBIDDEN',
        message: '权限不足',
        traceId: 'trace-copy',
        status: 403,
        errors: [{ field: 'projectId', code: 'DENIED', message: '无权限' }],
      }),
    )
    const copyBtn = wrapper.findAll('button').find((b) => b.text().includes('复制追踪号'))
    expect(copyBtn).toBeTruthy()
    await copyBtn!.trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const copied = String(writeText.mock.calls[0]?.[0] ?? '')
    expect(copied).toContain('FORBIDDEN')
    expect(copied).toContain('权限不足')
    expect(copied).toContain('projectId: 无权限 (DENIED)')
    expect(copied).toContain('traceId=trace-copy')
    expect(copied).toContain('2026-12-17T00:00:00.000Z')
  })
})
