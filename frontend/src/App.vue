<script setup lang="ts">
import { brand } from '@/brand'
import { onlineActions } from '@/composables/onlineActions' 
import { onBeforeUnmount, onMounted, watch } from 'vue'
import { useRouter } from 'vue-router'
import IconSprite from '@/components/icons/IconSprite.vue' // Agent A 契约：SVG 精灵
import AppShell from '@/components/layout/AppShell.vue'
import AppModal from '@/components/feedback/AppModal.vue'
import AppPop from '@/components/feedback/AppPop.vue'
import AppToast from '@/components/feedback/AppToast.vue'
import DemoModal from '@/components/feedback/DemoModal.vue'
import PasswordChangeModal from '@/components/feedback/PasswordChangeModal.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import { useDefinitionDrafts } from '@/stores/definitionDrafts'
import { useUi } from '@/stores/ui'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { useWorkspace } from '@/stores/workspace'
import { usePlatform } from '@/stores/platform'
import { desktopApi } from '@/desktop'
import { useShortcuts } from '@/composables/useShortcuts'

// 启动：应用一次主题（body.dark 机制）+ 注册全局快捷键（只绑一次）
const ui = useUi()
const apis = useApis()
const platform = usePlatform()
const router = useRouter()
const workspace = useWorkspace()
const drafts = useDefinitionDrafts()
const onlineEditor = useOnlineApis()
function warnUnsaved(e: BeforeUnloadEvent) {
  if (drafts.entries.size || apis.items.some(item => item.scratch) ||
      (platform.isOnline && onlineEditor.items.some(item => item.dirty))) e.preventDefault()
}
ui.initTheme()
useShortcuts()

// 退出或会话失效时收起旧账号的操作面板，桌面端回本机，网页端重新登录。
watch(() => platform.isOnline, (online, previous) => {
  if (online || !previous) return
  ui.paletteAboveModal = false
  ui.closeModal()
  ui.closePop()
  const route = router.currentRoute.value
  if (desktopApi()) {
    void router.replace('/api')
  } else if (route.name && route.name !== 'login') {
    void router.replace({
      path: '/login',
      query: platform.sessionExpired ? { redirect: route.fullPath } : {},
    })
  }
})

void platform.init()

// 桌面端：初始化工作区自动同步 + 订阅原生菜单 / 深链事件
let offMenu: (() => void) | undefined
let offLink: (() => void) | undefined

onMounted(() => {
  window.addEventListener('beforeunload', warnUnsaved)
  workspace.startAutoSync()
  const d = desktopApi()
  if (!d) return
  void workspace.init()
  offMenu = d.app.onMenu((action) => {
    if (action.startsWith('workspace:') && platform.isOnline) {
      ui.toast('请退出登录后管理本地工作区')
      return
    }
    if (action === 'workspace:open') void workspace.open()
    else if (action === 'workspace:close') void workspace.close()
    else if (action === 'request:save' && document.querySelector('[data-save-document]')) {
      document.querySelector<HTMLButtonElement>('[data-save-document]')?.click()
    }
    else if (useDataSource().mode.value === 'online' && action === 'request:save') {
      const id=useOnlineApis().items[useOnlineApis().current]?.id
      if(id)onlineActions().edit(id)
    }
    else if (useDataSource().mode.value === 'online' && action === 'request:new') {
      if (platform.can('contract.write')) void onlineActions().edit()
    }
    else if (action === 'request:new') apis.addItem()
    else if (action === 'request:save') apis.save()
    else if (action === 'about')
      ui.openModal({ title: brand.about, component: DemoModal })
    else if (action.startsWith('go:')) void router.push('/' + action.slice(3))
  })
  offLink = d.app.onDeepLink((raw) => {
    try {
      const u = new URL(raw)
      if (u.protocol !== 'specferry:') {
        ui.toast('无效的深链：' + raw)
        return
      }
      const host = (u.hostname || '').toLowerCase()
      if (host === 'open') {
        if (platform.isOnline) return ui.toast('请退出登录后打开本地工作区')
        const rawPath = u.searchParams.get('path')
        if (!rawPath || rawPath.includes('\0')) {
          ui.toast('无效的深链：' + raw)
          return
        }
        // 仅展示规范化绝对路径并要求用户确认；确认前零读写、绝不自动初始化
        if (!/^(?:[A-Za-z]:[\\/]|\/|\\\\)/.test(rawPath)) {
          ui.toast('深链路径不是绝对路径，已忽略：' + rawPath)
          return
        }
        ui.openModal({
          title: '通过链接打开工作区？',
          component: ConfirmDialog,
          props: {
            message: '外部链接请求打开以下本地工作区目录。确认后才会授权访问并读取该目录：',
            details: [rawPath],
            confirmText: '授权并打开',
            onConfirm: () => {
              void openWorkspaceFromDeepLink(rawPath)
            },
          },
        })
        return
      }
      const known = ['api', 'catalog', 'models', 'test', 'docs', 'sync', 'history', 'formats', 'envs', 'team', 'settings']
      if (known.includes(host) && (!u.pathname || u.pathname === '/') && !u.search && !u.hash) {
        void router.push('/' + host)
      } else {
        ui.toast('未知的深链：' + raw)
      }
    } catch {
      ui.toast('无效的深链：' + raw)
    }
  })
})

/** 深链打开工作区：用户确认后先授权，再校验为有效工作区，最后打开（异常目录不自动初始化） */
async function openWorkspaceFromDeepLink(target: string): Promise<void> {
  const d = desktopApi()
  if (!d) return
  const auth = await d.workspace.authorize(target)
  if (!auth.ok || !auth.normalized) {
    ui.toast('无法授权工作区目录：' + (auth.error || target))
    return
  }
  let loaded
  try {
    loaded = await d.workspace.load(auth.normalized)
  } catch (err) {
    ui.toast('打开工作区失败：' + (err instanceof Error ? err.message : String(err)))
    return
  }
  if (loaded.status !== 'valid') {
    const reason = loaded.errors?.length ? loaded.errors.join('；') : loaded.status
    ui.toast(`目标不是有效的 SpecFerry 工作区（${loaded.status}）：${reason}`)
    return
  }
  const ok = await workspace.open(auth.normalized)
  if (!ok) ui.toast('打开工作区失败：' + auth.normalized)
}

onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', warnUnsaved)
  offMenu?.()
  offLink?.()
})
</script>

<template>
  <IconSprite />
  <AppShell />
  <!-- 首登强制改密：mustChangePassword=true 时不可关闭，压在其他层之上 -->
  <PasswordChangeModal />
  <!-- 全局反馈层（#overlay / #pop / #toast 语义） -->
  <AppModal />
  <AppPop />
  <AppToast />
</template>
