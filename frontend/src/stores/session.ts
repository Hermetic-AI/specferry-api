import { ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { useUi } from '@/stores/ui'
import { usePlatform } from '@/stores/platform'
import { desktopApi } from '@/desktop'
import router from '@/router'

/** 演示角色（原型 roles） */
export const roles = ['管理员', '开发者', '测试者', '文档编辑', '只读访客'] as const
export type Role = (typeof roles)[number]

/** 权限位（原型 accessMatrix 的空格分隔串） */
export type Right =
  | 'read'
  | 'run'
  | 'test'
  | 'design'
  | 'editDoc'
  | 'publish'
  | 'share'
  | 'export'
  | 'sync'
  | 'approve'
  | 'manage'
  | 'env'

/** 设备形态：web=网页端（顶栏导航）/ desk=桌面端（左侧 rail + 状态栏） */
export type Device = 'web' | 'desk'
/** 接口页视图：阅读 / 调试 */
export type ApiViewMode = 'read' | 'debug'

/** 角色权限矩阵（原型 accessMatrix，演示用单一真源） */
export const accessMatrix: Record<Role, string> = {
  管理员: 'read run test design editDoc publish share export sync approve manage env',
  开发者: 'read run test design editDoc export sync',
  测试者: 'read run test',
  文档编辑: 'read editDoc publish',
  只读访客: 'read',
}

/** 目的地（原型 destinations：项目页面，含导航图标与分组标签） */
export interface Destination {
  key: string
  icon: string
  name: string
  right: Right
  group: string
}
export const destinations: Destination[] = [
  { key: 'api', icon: 'book-open', name: '接口文档', right: 'read', group: '浏览' },
  { key: 'catalog', icon: 'blocks', name: '协议中心', right: 'read', group: '浏览' },
  { key: 'models', icon: 'braces', name: '数据模型', right: 'read', group: '浏览' },
  { key: 'canvas', icon: 'workflow', name: '接口画布', right: 'test', group: '协作' },
  { key: 'test', icon: 'flask-conical', name: '自动化测试', right: 'test', group: '协作' },
  { key: 'docs', icon: 'pencil', name: '文档管理', right: 'editDoc', group: '协作' },
  { key: 'sync', icon: 'git-branch', name: '版本与同步', right: 'sync', group: '协作' },
  { key: 'history', icon: 'history', name: '请求历史', right: 'run', group: '协作' },
  {
    key: 'formats',
    icon: 'arrow-left-right',
    name: '导入与导出',
    right: 'design',
    group: '项目管理',
  },
  { key: 'envs', icon: 'sliders-horizontal', name: '环境变量', right: 'env', group: '项目管理' },
  { key: 'team', icon: 'users', name: '团队与权限', right: 'manage', group: '项目管理' },
  { key: 'settings', icon: 'settings', name: '项目设置', right: 'manage', group: '项目管理' },
]

/** Web 顶栏与桌面侧栏共用直达页，其余页面只在项目菜单中提供。 */
export const topSections: readonly string[] = ['api', 'catalog', 'models', 'canvas']
export const standalone: readonly string[] = ['docs', 'sync', 'history', 'formats', 'envs', 'team', 'settings','projects','admin']
export type SideSection = 'tree' | 'test' | 'none'
export function sideSection(k: string): SideSection {
  if (k === 'catalog') return 'none' // 协议中心：内容即全量清单，不再侧栏
  if (k === 'collection' || k === 'login') return 'none' // 集合设置：独立页面，自带分组导航
  if (k === 'models' || k === 'canvas') return 'none' // 工作区自带目录
  if (k === 'test') return 'test' // 自动化测试：场景清单
  if (standalone.includes(k)) return 'none'
  return 'tree' // 接口文档 / 文档管理共用接口集合树
}

/** 动作→权限位网关（原型 gates：action 字符串同 data-act） */
const gates: Record<string, Right> = {}
const gateSpec: Partial<Record<Right, string>> = {
  design:
    'add start quick create updateProto configure method setmethod save rename doRename duplicate batch dobatch addrow delrow convert',
  editDoc: 'editdoc noted',
  publish: 'publish published',
  share: 'share',
  export: 'md export',
  test: 'runtest mock example',
  run: 'try send sendmenu clear setenv agent setagent catalogEnv discover more debug',
  sync: 'resolve pick sync scan',
  approve: 'applyscan',
  manage: 'invite role setrole',
  env: 'saveEnv',
}
for (const [right, list] of Object.entries(gateSpec))
  for (const action of list.split(' ')) gates[action] = right as Right

// 环境变量真源在 @/stores/project（Agent D：envs/envIndex/setEnvIndex），壳层只读展示

const PREVIEW_ROLE_KEY = 'specferry.previewRole'

/**
 * 会话/权限状态（原型 accessMatrix/can/permitted/mode/rolePicker 的 store 化）。
 * 角色预览只是设计工具（sessionStorage 持久化），不是鉴权机制。
 */
export const useSession = defineStore('session', () => {
  const ui = useUi()
  const platform = () => usePlatform()

  // ── 当前页面 key（路由守卫同步，供 permitted('view:x') 等使用） ──
  const page = ref('api')

  // ── 角色预览（仅本地模式；在线模式由服务端 capabilities 派生） ──
  const actingRole = ref<Role>(roles[0])
  try {
    const stored = sessionStorage.getItem(PREVIEW_ROLE_KEY)
    if (stored && roles.includes(stored as Role)) actingRole.value = stored as Role
  } catch {
    /* 无痕模式等场景忽略 */
  }

  /**
   * 本地能力位（F-01）：作用于本地集合 / 本地执行引擎（发送、场景运行、Mock、环境、Agent），
   * 与服务端资源无关。在线模式不应关闭这些能力——协作同步不吃掉本地执行。
   * 仍按本地角色矩阵判定，保持"只读访客"等预览语义一致。
   */
  const LOCAL_RIGHTS: ReadonlySet<string> = new Set(['run', 'test', 'env'])

  function localRight(right: string): boolean {
    return accessMatrix[actingRole.value].split(' ').includes(right)
  }

  /** 在线权限位映射：在线资源位按服务端 capabilities；本地能力位按本地角色矩阵（F-01 双层权限） */
  function onlineRight(right: string): boolean {
    if (LOCAL_RIGHTS.has(right)) return localRight(right)
    const p = platform()
    switch (right) {
      case 'read':
      case 'export':
        return p.can('contract.read')
      case 'design':
        return p.can('contract.write')
      case 'editDoc':
        return p.can('manual.write')
      case 'publish':
        return p.can('docs.publish')
      case 'share':
        return p.can('docs.share')
      case 'sync':
        return p.can('project.sync')
      case 'manage':
        // 在线成员/角色管理按服务端 member.manage 能力位判定（后端已提供成员管理接口）
        return p.can('member.manage')
      default:
        // approve 仍依赖尚未接入的在线扫描审批服务，在线模式暂不开放
        return false
    }
  }

  /** 权限判断：在线模式用双层权限（本地能力位 + 在线资源位）；本地模式用演示角色矩阵 */
  function can(right: string): boolean {
    if (platform().isOnline) {
      return onlineRight(right)
    }
    return localRight(right)
  }

  /** 当前角色可见的页面目的地 */
  function pagesForRole(): Destination[] {
    return destinations.filter((d) => canOpen(d.key))
  }

  /** 页面 key 是否可打开（在线模式按已接入页面 + 服务端权限派生，设置页始终可达） */
  function canOpen(k: string): boolean {
    if (k === 'login') return true
    if (!platform().isOnline && !desktopApi()) return false
    if (k === 'projects') return true
    // 集合设置页不在 destinations 导航清单里，随接口文档权限开放（在线项目也开放：配置存本机，P0·08）
    if (k === 'collection') return can('read')
    if (platform().isOnline) {
      const p = platform()
      switch (k) {
        case 'api':
        case 'catalog':
        case 'models':
        case 'docs':
        case 'formats':
          return p.can('contract.read')
        case 'sync':
          return p.can('project.sync')
        // F-01：测试 / 历史 / 环境操作本地数据，在线模式保持可达
        case 'canvas':
        case 'test':
          return can('test')
        case 'history':
          return can('run')
        case 'envs':
          return can('env')
        case 'settings':
          return true
        case 'team':
          // 在线团队页可达：管理员按 member.manage / audit.read 看到管理操作；
          // 只读成员看到无权限说明与本人有效权限，不展示演示数据。
          return p.isOnline
        case 'admin':
          // 用户与权限（独立页）：仅在线且平台管理员可见入口；页面自己兜底 403 / 无权限视角。
          return p.isOnline && p.user?.instanceAdmin === true
        default:
          return false
      }
    }
    const dest = destinations.find((d) => d.key === k)
    return !!dest && can(dest.right)
  }

  /** 动作权限：action 字符串同原型 data-act（如 'send'、'go:team'、'view:1'） */
  function permitted(action: string): boolean {
    const [cmd, id] = action.split(':')
    if (cmd === 'go') return canOpen(id ?? '')
    if (cmd === 'view') return canOpen(page.value)
    if (cmd === 'docMenu') return can('editDoc') || can('export')
    if (cmd === 'share') return can('read') // 复制成员可见链接；公开授权是另一回事
    if (cmd === 'published') {
      // 发布权限校验；分享范围在发布弹窗按 can('share') 过滤，不再依赖 DOM 读取
      return can('publish')
    }
    if (!cmd || !Object.hasOwn(gates, cmd)) return true
    const right = gates[cmd]
    return right ? can(right) : true
  }

  // ── 设备形态（原型 web 变量） ────────────────────────
  // 仅原生桥接可提供桌面工作台，网址参数不改变运行形态。
  const device = ref<Device>(desktopApi() ? 'desk' : 'web')

  /** 接口页视图：网页端固定阅读视图，桌面端有 run 权限才进调试（原型 safeView） */
  const apiView = ref<ApiViewMode>('read')
  function safeView() {
    apiView.value = device.value === 'web' || !can('run') ? 'read' : 'debug'
  }
  /** 阅读视图判定：read 视图或无 run 权限时走文档阅读器 */
  function useReader(): boolean {
    return apiView.value === 'read' || !can('run')
  }

  watch(device, () => safeView(), { immediate: true })

  // 调试执行位置真源在 @/stores/apis（execMode，浏览器直连/模拟执行/本地 Agent）

  // ── 无权限提示（原型 denied：hide + toast） ──────────
  function denied() {
    ui.closePop()
    ui.closeModal()
    const p = platform()
    ui.toast(
      p.isOnline
        ? '当前账号无此权限' + (p.user ? ' · ' + p.user.username : '')
        : '当前角色无此权限 · ' + actingRole.value,
    )
  }

  // ── 角色预览切换（原型 setPreview；在线模式关闭角色模拟） ──
  function setPreview(i: number) {
    const p = platform()
    if (p.isOnline) {
      ui.toast('在线模式使用服务端权限，不能切换演示角色')
      return
    }
    const next = roles[i]
    if (!next) return
    actingRole.value = next
    try {
      sessionStorage.setItem(PREVIEW_ROLE_KEY, next)
    } catch {
      /* 忽略 */
    }
    if (!can('run')) {
      apiView.value = 'read'
    }
    const target = canOpen(page.value) ? page.value : 'api'
    if (target !== page.value) safeView()
    // 导航由守卫兜底校验；留在原页时 push 同路径触发壳层刷新
    void router.push('/' + target)
    ui.toast('演示角色已切换为' + next)
  }

  /** 路由守卫同步当前页面 key */
  function setPage(k: string) {
    page.value = k
  }

  return {
    roles,
    accessMatrix,
    destinations,
    actingRole,
    can,
    pagesForRole,
    canOpen,
    permitted,
    page,
    setPage,
    device,
    apiView,
    safeView,
    useReader,
    denied,
    setPreview,
  }
})
