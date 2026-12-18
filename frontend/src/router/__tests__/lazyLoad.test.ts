/**
 * F17 懒加载 chunk 错误识别与恢复状态清理：
 * 覆盖 ChunkLoadError / 动态导入失败 / 模块脚本失败等浏览器文案，普通业务错误不误判；
 * 重新加载前只清理会话级失效路由状态，保留 localStorage 本地集合与草稿。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import {
  clearStaleRouteState,
  dismissLazyLoadError,
  isChunkLoadError,
  lazyLoadErrorState,
  reportLazyLoadError,
} from '@/router'

describe('isChunkLoadError', () => {
  it('识别各浏览器 / 打包器的 chunk 加载失败文案', () => {
    expect(isChunkLoadError(new Error('Failed to fetch dynamically imported module: /assets/ApiView-1.js'))).toBe(
      true,
    )
    expect(isChunkLoadError(new Error('Importing a module script failed.'))).toBe(true)
    expect(isChunkLoadError(new Error('error loading dynamically imported module'))).toBe(true)
    expect(isChunkLoadError(Object.assign(new Error('loading chunk 3 failed'), { name: 'ChunkLoadError' }))).toBe(
      true,
    )
    expect(isChunkLoadError('Loading chunk 12 failed.')).toBe(true)
    expect(isChunkLoadError(new Error('Unable to preload CSS for /assets/ApiView.css'))).toBe(true)
    expect(isChunkLoadError({ message: 'ChunkLoadError: Loading chunk abc failed' })).toBe(true)
  })

  it('普通业务错误 / 空值不误判为 chunk 错误', () => {
    expect(isChunkLoadError(new Error('权限不足'))).toBe(false)
    expect(isChunkLoadError(null)).toBe(false)
    expect(isChunkLoadError(undefined)).toBe(false)
    expect(isChunkLoadError('NetworkError when attempting to fetch resource.')).toBe(false)
  })
})

describe('恢复状态清理', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    dismissLazyLoadError()
    lazyLoadErrorState.attempts = 0
    lazyLoadErrorState.target = ''
  })

  it('clearStaleRouteState 清理会话级路由状态但保留 localStorage 草稿与本机集合', () => {
    sessionStorage.setItem('specferry:test-view:state', JSON.stringify({ tab: 1 }))
    sessionStorage.setItem('specferry.routeError.old', '1')
    sessionStorage.setItem('specferry.previewRole', 'developer')
    localStorage.setItem('specferry.workbench.v1', JSON.stringify({ items: [] }))
    localStorage.setItem('specferry-draft.edit', JSON.stringify({ text: '草稿内容' }))

    clearStaleRouteState()

    expect(sessionStorage.getItem('specferry:test-view:state')).toBeNull()
    expect(sessionStorage.getItem('specferry.routeError.old')).toBeNull()
    // 角色预览不属于失效路由状态，保持不变
    expect(sessionStorage.getItem('specferry.previewRole')).toBe('developer')
    expect(localStorage.getItem('specferry.workbench.v1')).toBe(JSON.stringify({ items: [] }))
    expect(localStorage.getItem('specferry-draft.edit')).toBe(JSON.stringify({ text: '草稿内容' }))
  })

  it('reportLazyLoadError 记录目标与错误信息，同目标连续失败累加计数，普通错误不触发', () => {
    const err = new Error('Failed to fetch dynamically imported module: /assets/SettingsView.js')
    expect(reportLazyLoadError(err, '/settings')).toBe(true)
    expect(lazyLoadErrorState).toMatchObject({
      active: true,
      target: '/settings',
      attempts: 1,
    })
    expect(lazyLoadErrorState.message).toContain('dynamically imported module')
    expect(reportLazyLoadError(err, '/settings')).toBe(true)
    expect(lazyLoadErrorState.attempts).toBe(2)
    // 切换到其他目标重新计数
    expect(reportLazyLoadError(err, '/test')).toBe(true)
    expect(lazyLoadErrorState.target).toBe('/test')
    expect(lazyLoadErrorState.attempts).toBe(1)
    // 普通业务错误不进入恢复页
    dismissLazyLoadError()
    lazyLoadErrorState.attempts = 0
    expect(reportLazyLoadError(new Error('权限不足'), '/api')).toBe(false)
    expect(lazyLoadErrorState.active).toBe(false)
  })

  it('dismissLazyLoadError 关闭遮罩并清空提示但保留失败计数供再次失败累加', () => {
    lazyLoadErrorState.active = true
    lazyLoadErrorState.target = '/api'
    lazyLoadErrorState.message = 'ChunkLoadError'
    lazyLoadErrorState.attempts = 1
    dismissLazyLoadError()
    expect(lazyLoadErrorState.active).toBe(false)
    expect(lazyLoadErrorState.message).toBe('')
    expect(lazyLoadErrorState.attempts).toBe(1)
  })
})
