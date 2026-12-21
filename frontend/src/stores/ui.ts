import { markRaw, ref, type Component } from 'vue'
import { defineStore } from 'pinia'

export type ThemeName = 'light' | 'dark'

/** 下拉菜单项（语义同原型 pop() 的 [act, label, active] 三元组 + 图标/分组扩展） */
export interface PopItem {
  /** 动作标识，同原型 data-act（如 'go:team'、'setenv:1'、'setagent:0'） */
  action: string
  /** 文案（纯文本，原型经 esc 转义后注入按钮） */
  label: string
  /** 图标名，对应原型 I(icon) 的名字 */
  icon?: string
  iconColor?: string
  /** 选中态：渲染 .choice.active 并追加 check 图标 */
  active?: boolean
  danger?: boolean
  /** 分组标题：在该项之前渲染 .menuHeading */
  heading?: string
  /** 次级说明文字（如环境 URL，渲染 .mute 小字） */
  sub?: string
}

/** 弹窗状态：标题 + 动态组件（原型 modal(title, body) 的组件化等价） */
export interface ModalState {
  title: string
  component: Component
  props?: Record<string, unknown>
}

/** 下拉层状态；x/y 为锚点左沿/下沿的原始坐标，防溢出与向上翻转由 AppPop 按自身尺寸微调 */
export interface PopState {
  layout?: 'create'
  items: PopItem[]
  x: number
  y: number
  /** 锚点上沿坐标（向上翻转定位用，openPop 自动捕获） */
  anchorTop?: number
  keyboardTrigger?: HTMLElement
  /** 自定义动作处理器；未提供时 AppPop 走全局 runAction 分发 */
  onAction?: (action: string) => void
}

/** openPop 的可选项（items/x/y 之外的字段） */
export type PopOptions = Partial<Omit<PopState, 'items' | 'x' | 'y'>>

/**
 * UI 全局状态（重写）。
 * 主题机制改为原型同款：document.body.classList.toggle('dark')（不是 data-theme）。
 * toast / modal(#overlay) / pop(#pop) 与原型 hide()/modal()/pop() 一一对应。
 */
export const useUi = defineStore('ui', () => {
  // ── 主题 ──────────────────────────────────────────────
  const theme = ref<ThemeName>('light')

  /** App 启动时应用一次当前主题 */
  function initTheme() {
    try {
      if (localStorage.getItem('specferry.theme') === 'dark') theme.value = 'dark'
    } catch { /* 存储受限时使用会话主题 */ }
    document.body.classList.toggle('dark', theme.value === 'dark')
  }

  /** 切换主题（原型 'theme' 动作：body.dark 开关） */
  function toggleTheme() {
    theme.value = theme.value === 'light' ? 'dark' : 'light'
    try { localStorage.setItem('specferry.theme', theme.value) }
    catch { toast('存储不可用，主题仅在本次打开期间生效') }
    document.body.classList.toggle('dark', theme.value === 'dark')
  }

  // ── toast（#toast 语义，2400ms 自动清空） ──────────────
  const message = ref('')
  let toastTimer: ReturnType<typeof setTimeout> | undefined

  function toast(msg: string) {
    clearTimeout(toastTimer)
    message.value = msg
    toastTimer = setTimeout(() => {
      message.value = ''
    }, 2400)
  }

  // ── 弹窗（#overlay > .dialog） ────────────────────────
  const modal = ref<ModalState | null>(null)
  const paletteAboveModal = ref(false)

  /** 打开弹窗；同原型 modal() 先 hide() 清掉下拉层。支持对象与散参两种形态 */
  function openModal(state: ModalState): void
  function openModal(title: string, component: Component, props?: Record<string, unknown>): void
  function openModal(
    state: ModalState | string,
    component?: Component,
    props?: Record<string, unknown>,
  ) {
    paletteAboveModal.value = false
    pop.value = null
    // V07：组件定义用 markRaw 包裹，避免被 reactive 深度代理触发
    // "Vue received a Component that was made a reactive object" 警告
    modal.value =
      typeof state === 'string'
        ? { title: state, component: markRaw(component!), props }
        : { ...state, component: markRaw(state.component) }
  }

  function closeModal() {
    if (paletteAboveModal.value) {
      paletteAboveModal.value = false
      return
    }
    modal.value = null
  }

  // ── 下拉层（#pop） ────────────────────────────────────
  const pop = ref<PopState | null>(null)

  /**
   * 打开下拉层：记录锚点左沿/下沿/上沿坐标，AppPop 渲染后按原型 pop()/fitPop()
   * 的规则防溢出定位（权限过滤在 AppPop 渲染时做，保持 ui store 不依赖业务）。
   */
  function openPop(items: PopItem[], anchorEl: Element, opts?: PopOptions) {
    const r = anchorEl.getBoundingClientRect()
    pop.value = { items, x: r.left, y: r.bottom, anchorTop: r.top, ...opts }
  }

  function closePop() {
    pop.value = null
  }

  return {
    theme,
    initTheme,
    toggleTheme,
    message,
    toast,
    modal,
    paletteAboveModal,
    openModal,
    closeModal,
    pop,
    openPop,
    closePop,
  }
})
