/**
 * F17 懒加载失败恢复页组件：展示离线 / chunk 过期说明、重试与重新加载按钮、
 * 多次重试提示；不自动执行任何动作，避免无限循环。
 */
import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { reactive } from 'vue'
import LazyLoadError from '@/components/feedback/LazyLoadError.vue'

describe('LazyLoadError', () => {
  it('未激活时不渲染遮罩', () => {
    const wrapper = mount(LazyLoadError, {
      props: { state: reactive({ active: false, target: '', message: '', attempts: 0 }) },
    })
    expect(wrapper.find('.lazyLoadMask').exists()).toBe(false)
  })

  it('激活时展示目标页面与错误信息，点击重试 / 重新加载分别触发回调', async () => {
    const state = reactive({
      active: true,
      target: '/api?tab=response',
      message: 'Failed to fetch dynamically imported module: /assets/ApiView-abc.js',
      attempts: 1,
    })
    const onRetry = vi.fn().mockResolvedValue(undefined)
    const onReload = vi.fn()
    const wrapper = mount(LazyLoadError, { props: { state, onRetry, onReload } })
    expect(wrapper.find('[role="alertdialog"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('/api?tab=response')
    expect(wrapper.text()).toContain('Failed to fetch dynamically imported module')
    expect(wrapper.text()).toContain('重新加载不会清除')
    // 不自动重试 / 不自动刷新（避免无限循环）
    expect(onRetry).not.toHaveBeenCalled()
    expect(onReload).not.toHaveBeenCalled()

    const buttons = wrapper.findAll('button')
    const retryBtn = buttons.find((b) => b.text().includes('重试当前页面'))
    const reloadBtn = buttons.find((b) => b.text().includes('重新加载应用'))
    expect(retryBtn).toBeTruthy()
    expect(reloadBtn).toBeTruthy()

    await retryBtn!.trigger('click')
    await flushPromises()
    expect(onRetry).toHaveBeenCalledTimes(1)

    await reloadBtn!.trigger('click')
    expect(onReload).toHaveBeenCalledTimes(1)
  })

  it('多次重试失败（attempts >= 2）提示改用重新加载', () => {
    const wrapper = mount(LazyLoadError, {
      props: {
        state: reactive({ active: true, target: '/test', message: 'ChunkLoadError', attempts: 2 }),
      },
    })
    expect(wrapper.text()).toContain('已多次重试仍失败')
    expect(wrapper.text()).toContain('重新加载应用')
  })

  it('离线状态给出离线说明', () => {
    const originalOnLine = navigator.onLine
    Object.defineProperty(navigator, 'onLine', { value: false, configurable: true })
    try {
      const wrapper = mount(LazyLoadError, {
        props: {
          state: reactive({ active: true, target: '/history', message: '', attempts: 1 }),
        },
      })
      expect(wrapper.text()).toContain('网络不可用，页面资源加载失败')
      expect(wrapper.text()).toContain('离线')
    } finally {
      Object.defineProperty(navigator, 'onLine', { value: originalOnLine, configurable: true })
    }
  })
})
