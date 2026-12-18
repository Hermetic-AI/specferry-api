import { ref } from 'vue'

/**
 * 壳层布局状态（模块级单例，等价于原型直接操作 #side/#content 的 class）。
 * sideOpen：移动端目录抽屉（≤1020px，原型 .open）
 * sideCollapsed：桌面端目录折叠（>1020px，原型 .closed）
 * contentFull：内容区全屏（响应区展开，原型 #content.full）
 */
const sideOpen = ref(false)
const sideCollapsed = ref(false)
const contentFull = ref(false)

export function useShell() {
  /** 原型 'sidebar' 动作：按视口宽度决定切换抽屉还是折叠 */
  function toggleSide() {
    if (window.innerWidth <= 1020) sideOpen.value = !sideOpen.value
    else sideCollapsed.value = !sideCollapsed.value
  }

  function closeSide() {
    sideOpen.value = false
  }

  function toggleContentFull() {
    contentFull.value = !contentFull.value
  }

  /** 原型 Esc/go()：收起抽屉、还原内容区 */
  function resetTransient() {
    sideOpen.value = false
    contentFull.value = false
  }

  return {
    sideOpen,
    sideCollapsed,
    contentFull,
    toggleSide,
    closeSide,
    toggleContentFull,
    resetTransient,
  }
}
