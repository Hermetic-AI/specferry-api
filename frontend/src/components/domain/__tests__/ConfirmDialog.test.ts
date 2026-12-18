/**
 * 通用确认弹窗：渲染影响范围，确认时先关闭弹窗再执行回调；危险操作使用 danger 样式。
 */
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import { useUi } from '@/stores/ui'

function mountDialog(props: Record<string, unknown>) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const ui = useUi()
  ui.openModal('确认操作', ConfirmDialog, props)
  const wrapper = mount(ConfirmDialog, {
    props: props as never,
    global: { plugins: [pinia] },
  })
  return { wrapper, ui }
}

describe('ConfirmDialog', () => {
  it('渲染消息与明细；点击确认关闭弹窗并调用 onConfirm', async () => {
    const onConfirm = vi.fn()
    const { wrapper, ui } = mountDialog({
      message: '确定删除接口？',
      details: ['接口将从集合中移除', '可在历史版本恢复'],
      confirmText: '删除',
      danger: true,
      onConfirm,
    })
    expect(wrapper.text()).toContain('确定删除接口？')
    expect(wrapper.text()).toContain('接口将从集合中移除')
    expect(ui.modal).not.toBeNull()

    const confirmBtn = wrapper.findAll('button').find((b) => b.text() === '删除')
    expect(confirmBtn).toBeTruthy()
    expect(confirmBtn!.classes()).toContain('danger')
    await confirmBtn!.trigger('click')
    expect(onConfirm).toHaveBeenCalledTimes(1)
    expect(ui.modal).toBeNull()
  })

  it('点击取消只关闭弹窗，不触发 onConfirm', async () => {
    const onConfirm = vi.fn()
    const { wrapper, ui } = mountDialog({ message: '继续？', onConfirm })
    const cancelBtn = wrapper.findAll('button').find((b) => b.text() === '取消')
    expect(cancelBtn).toBeTruthy()
    await cancelBtn!.trigger('click')
    expect(onConfirm).not.toHaveBeenCalled()
    expect(ui.modal).toBeNull()
  })
})
