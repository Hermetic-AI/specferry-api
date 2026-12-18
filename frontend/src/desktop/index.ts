/**
 * 桌面端桥接入口：访问 window.specferry，网页端返回 null。
 */
import type { DesktopApi } from './types'

export function desktopApi(): DesktopApi | null {
  if (typeof window === 'undefined') return null
  const api = window.specferry
  return api && api.isDesktop ? api : null
}

export function isDesktopRuntime(): boolean {
  return !!desktopApi()
}

export type { DesktopApi }
