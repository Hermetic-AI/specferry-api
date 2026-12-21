import { reactive } from 'vue'
import { createRouter, createWebHashHistory, createWebHistory } from 'vue-router'
import { shareSelection } from '@/stores/shareSelection'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useDataSource } from '@/stores/dataSource'
import { isDesktopRuntime } from '@/desktop'

/**
 * 路由：全部懒加载，页面 key 与原型 destinations 一一对应。
 * `/` 重定向到接口文档；无权限访问按原型 denied() 提示并回落到 `/api`。
 *
 * D05：历史模式按运行形态选择——
 * - file: 协议（双击打开构建产物）或桌面壳内：file: 下无 HTTP 路径可回退，必须用 hash 模式；
 *   桌面壳若以自定义协议/文件方式装载页面，history 模式刷新会 404，统一走 hash。
 * - 开发 server / 正常 HTTP 部署：保持 createWebHistory。
 */
const inDesktopShell = isDesktopRuntime() || location.protocol === 'file:'
const router = createRouter({
  history: inDesktopShell
    ? createWebHashHistory(import.meta.env.BASE_URL)
    : createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', redirect: '/api' },
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/platform/LoginView.vue'),
    },
    { path: '/projects', name:'projects',component:()=>import('@/components/domain/ManagementDialog.vue') },
    { path: '/api', name: 'api', component: () => import('@/views/apis/ApiView.vue') },
    {
      path: '/collection',
      name: 'collection',
      component: () => import('@/views/collection/CollectionSettingsView.vue'),
    },
    { path: '/catalog', name: 'catalog', component: () => import('@/views/apis/CatalogView.vue') },
    { path: '/models', name: 'models', component: () => import('@/views/models/ModelsView.vue') },
    { path: '/canvas', name: 'canvas', redirect: (to) => ({ path: '/test', query: { ...to.query, edit: 'canvas' }, hash: to.hash, replace: true }) },
    { path: '/test', name: 'test', component: () => import('@/views/test/TestView.vue') },
    { path: '/docs', name: 'docs', component: () => import('@/views/docs/DocumentManager.vue') },
    { path: '/sync', name: 'sync', component: () => import('@/views/sync/SyncView.vue') },
    {
      path: '/history',
      name: 'history',
      component: () => import('@/views/history/HistoryView.vue'),
    },
    {
      path: '/formats',
      name: 'formats',
      component: () => import('@/views/formats/FormatsView.vue'),
    },
    // 导入 / 导出的直达入口（文件菜单、Ctrl+I / Ctrl+E）：此前无路由，通配规则会误回落到 /api（D03）
    { path: '/import', name: 'import', redirect: '/formats?anchor=import' },
    { path: '/export', name: 'export', redirect: '/formats?anchor=export' },
    { path: '/envs', name: 'envs', component: () => import('@/views/envs/EnvsView.vue') },
    { path: '/team', name: 'team', component: () => import('@/views/team/TeamView.vue') },
    {
      // 用户与权限（独立页，仅平台管理员）：非平台管理员直达时由页面渲染「无权限」视角
      path: '/admin',
      name: 'admin',
      component: () => import('@/views/admin/AdminView.vue'),
    },
    {
      path: '/settings',
      name: 'settings',
      component: () => import('@/views/settings/SettingsView.vue'),
    },
    { path: '/:pathMatch(.*)*', redirect: '/api' },
  ],
})

// 权限守卫：同步当前页面 key 到 session store，无权限时 denied 提示并回落
// 在线模式回落顺序：/api（有 contract.read）→ /settings（连接与项目设置）→ /login
// F-02：会话恢复（/auth/me）完成前挂起判定（ready 门），直达 URL 与 SPA 导航行为一致；
// init 为幂等共享 Promise，与 App.vue 启动调用共用同一次恢复，不重复请求。
router.beforeEach(async (to) => {
  // 旧 /test?canvas=1 链接直接落到画布模式的查询参数（P1·13：画布并入测试页）
  if (to.name === 'test' && to.query.canvas === '1') {
    const query = { ...to.query }
    delete query.canvas
    query.edit = 'canvas'
    return { path: '/test', query, hash: to.hash, replace: true }
  }
  const session = useSession()
  const platform = usePlatform()
  if(to.path==='/settings' && to.query.create==='http')return {path:'/api',query:{create:'http'},replace:true}
  const key = String(to.name ?? '')
  if (!platform.authChecked) await platform.init()
  if (!isDesktopRuntime() && !platform.isOnline && key !== 'login') {
    return { path: '/login', query: { redirect: to.fullPath }, replace: true }
  }
  // 画布模式下导航页键记为 canvas（导航高亮 / 权限口径与旧 /canvas 一致，P1·13）
  session.setPage(to.name === 'test' && to.query.edit === 'canvas' ? 'canvas' : key)
  if (key === 'login') return true
  // 用户与权限页自带「无权限」视角：在线时放行导航，由 AdminView 按 instanceAdmin / 403 自己处理
  if (key === 'admin') return platform.isOnline
  // 本机文档分享不要求账号已有团队项目，且只能继续登录前明确勾选的清单。
  if (key === 'docs' && to.query.share === 'selected' && isDesktopRuntime() &&
      platform.isOnline && shareSelection.pending?.ids.length) return true
  shareSelection.pending = undefined
  if (platform.isOnline) {
    // 在线项目开放集合设置（认证 / 公共请求配置存本机，不上传；P0·08）
    if (key === 'api' && !platform.projects.length && !platform.contextStale)
      return { path: '/projects', replace: true }
  }
  // 网页端 + 本地集合仍把集合设置重定向到设置页（网页端不写本地集合）；桌面端与在线项目开放
  if (key === 'collection' && !isDesktopRuntime() && useDataSource().mode.value === 'local') {
    return { path: '/settings', replace: true }
  }
  if (!session.canOpen(key)) {
    session.denied()
    const target = session.canOpen('api') ? '/api' : session.canOpen('settings') ? '/settings' : '/login'
    return target === to.path ? true : { path: target }
  }
  return true
})

/* ---------------- F17 懒加载失败恢复 ---------------- */

export interface LazyLoadErrorState {
  active: boolean
  /** 失败时准备导航到的目标路径（用于重试） */
  target: string
  /** 面向用户的精简错误信息 */
  message: string
  /** 同一目标连续失败次数（用于避免无限重试与提示重新加载） */
  attempts: number
}

export const lazyLoadErrorState = reactive<LazyLoadErrorState>({
  active: false,
  target: '',
  message: '',
  attempts: 0,
})

const CHUNK_ERROR_PATTERNS: RegExp[] = [
  /ChunkLoadError/i,
  /Loading chunk [\w-]+ failed/i,
  /Loading CSS chunk/i,
  /Failed to fetch dynamically imported module/i,
  /Importing a module script failed/i,
  /error loading dynamically imported module/i,
  /Unable to preload CSS/i,
  /Failed to load module script/i,
  /dynamically imported module/i,
]

/** 判断是否为代码分割/懒加载资源失败（网络离线、发布新版本后旧 chunk 失效等） */
export function isChunkLoadError(error: unknown): boolean {
  if (!error) return false
  const parts: string[] = []
  if (typeof error === 'string') parts.push(error)
  else if (error instanceof Error) {
    parts.push(error.name, error.message)
  } else if (typeof error === 'object') {
    const e = error as { name?: unknown; message?: unknown; cause?: unknown }
    if (typeof e.name === 'string') parts.push(e.name)
    if (typeof e.message === 'string') parts.push(e.message)
    if (e.cause) parts.push(String(e.cause))
  } else {
    parts.push(String(error))
  }
  const text = parts.join(' ')
  return CHUNK_ERROR_PATTERNS.some((re) => re.test(text))
}

/** 清理旧版本遗留的会话级路由状态（保留 localStorage 本地集合与草稿） */
export function clearStaleRouteState(): void {
  try {
    sessionStorage.removeItem('specferry:test-view:state')
    const remove: string[] = []
    for (let i = 0; i < sessionStorage.length; i++) {
      const key = sessionStorage.key(i)
      if (key && key.startsWith('specferry.routeError.')) remove.push(key)
    }
    for (const key of remove) sessionStorage.removeItem(key)
  } catch {
    /* 隐私模式 / 存储不可用时忽略 */
  }
}

export function dismissLazyLoadError(): void {
  lazyLoadErrorState.active = false
  lazyLoadErrorState.message = ''
}

let retrying = false

/** 重试失败目标：重新触发路由异步组件加载；失败会再次进入恢复页（不做自动循环） */
export async function retryLazyLoad(): Promise<boolean> {
  if (retrying) return false
  const target = lazyLoadErrorState.target || router.currentRoute.value.fullPath || '/api'
  retrying = true
  lazyLoadErrorState.active = false
  try {
    await router.replace(target)
    return true
  } catch {
    // onError 已捕获并重新展示恢复页
    return false
  } finally {
    retrying = false
  }
}

/** 重新加载应用：清理失效会话路由状态后整页刷新，获取最新版本资源（保留 localStorage） */
export function reloadLazyLoadApp(): void {
  clearStaleRouteState()
  dismissLazyLoadError()
  try {
    location.reload()
  } catch {
    /* 测试或受限环境忽略 */
  }
}

/**
 * 全局上报懒加载 chunk 失败（路由导航失败 / 组件异步 import / unhandledrejection 共用）。
 * 返回是否为 chunk 错误；普通业务错误不触发恢复页，仅返回 false。
 */
export function reportLazyLoadError(error: unknown, target = ''): boolean {
  if (!isChunkLoadError(error)) return false
  const resolvedTarget = target || router.currentRoute.value.fullPath || ''
  const repeat = lazyLoadErrorState.active && lazyLoadErrorState.target === resolvedTarget
  const message = error instanceof Error ? error.message : String(error)
  lazyLoadErrorState.target = resolvedTarget
  lazyLoadErrorState.message = message
  lazyLoadErrorState.attempts = repeat ? lazyLoadErrorState.attempts + 1 : 1
  lazyLoadErrorState.active = true
  return true
}

router.onError((error, to) => {
  console.error('[router] 导航失败 →', to?.fullPath ?? '', error)
  reportLazyLoadError(error, to?.fullPath ?? '')
})

// 导航成功：清除恢复状态与失败计数，避免过期状态滞留到下一次版本导航
router.afterEach((_to, _from, failure) => {
  if (failure) return
  lazyLoadErrorState.active = false
  lazyLoadErrorState.target = ''
  lazyLoadErrorState.message = ''
  lazyLoadErrorState.attempts = 0
  retrying = false
})

export default router
