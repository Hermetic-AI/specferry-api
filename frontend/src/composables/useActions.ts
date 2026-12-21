import { brand } from '@/brand'
import router from '@/router'
import { useSession } from '@/stores/session'
import { useUi, type PopItem } from '@/stores/ui'
import { useProject } from '@/stores/project'
import { environmentHost } from '@/vars/baseUrl'
import { usePlatform } from '@/stores/platform'
import { useShell } from '@/composables/useShell'
import PaletteModal from '@/components/feedback/PaletteModal.vue'
import RolePickerModal from '@/components/feedback/RolePickerModal.vue'
import KeysModal from '@/components/feedback/KeysModal.vue'
import ProfileModal from '@/components/feedback/ProfileModal.vue'
import DemoModal from '@/components/feedback/DemoModal.vue'

/**
 * 壳层/平台级动作分发（原型全局 click(data-act) 的组件化等价）。
 * 业务动作（send/view/open…）不在壳层职责内，由各页面组件自行处理。
 */
export function useActions() {
  const session = useSession()
  const ui = useUi()
  const project = useProject()
  const platform = usePlatform()
  const shell = useShell()

  function run(action: string, anchor?: EventTarget | null): void {
    const [cmd, arg] = action.split(':')
    switch (cmd) {
      case 'go': {
        const key = arg ?? ''
        if (!session.canOpen(key)) {
          session.denied()
          return
        }
        void router.push('/' + key)
        return
      }
      case 'theme':
        ui.toggleTheme()
        return
      case 'palette':
        ui.openModal('搜索或跳转', PaletteModal)
        return
      case 'keys':
        ui.openModal('快捷键', KeysModal)
        return
      case 'demo':
        ui.openModal(brand.about, DemoModal)
        return
      case 'roles':
        ui.openModal('切换演示角色', RolePickerModal)
        return
      case 'preview':
        session.setPreview(Number(arg))
        return
      case 'profile': {
        if (!(anchor instanceof Element)) return
        const items: PopItem[] = platform.isOnline
          ? [
              { action: 'platform:profile', label: '个人信息', icon: 'user' },
              { action: 'theme', label: '切换主题', icon: 'moon' },
              { action: 'palette', label: '搜索功能', icon: 'search' },
              { action: 'keys', label: '快捷键', icon: 'terminal' },
              { action: 'platform:logout', label: '退出登录', icon: 'arrow-right', danger: true },
            ]
          : [
              { action: 'go:login', label: '登录平台（在线协作）', icon: 'cloud' },
              { action: 'roles', label: '切换演示角色 · ' + session.actingRole, icon: 'users' },
              { action: 'theme', label: '切换主题', icon: 'moon' },
              { action: 'palette', label: '搜索功能', icon: 'search' },
              { action: 'keys', label: '快捷键', icon: 'terminal' },
              { action: 'demo', label: '关于演示', icon: 'circle-play' },
            ]
        ui.openPop(items, anchor)
        return
      }
      case 'platform': {
        if (arg === 'profile' && platform.isOnline) {
          ui.openModal('个人信息', ProfileModal)
          return
        }
        if (arg === 'logout') {
          void platform
            .logout()
            .then(() => {
              ui.toast('已退出登录')
            })
            .catch(() => {
              /* 失败已记录并 toast，保留当前状态 */
            })
        }
        return
      }
      // 执行位置菜单已实化到 TopBar（execmode:，真源 apis.execMode），旧 agent/setagent 路径删除
      case 'env': {
        if (!(anchor instanceof Element)) return
        // 环境真源在 project store（v2：Environment 任意变量）
        const items: PopItem[] = project.envs.map((e, j) => ({
          action: 'setenv:' + j,
          label: e.name,
          sub: environmentHost(e),
          active: project.envIndex === j,
        }))
        ui.openPop(items, anchor)
        return
      }
      case 'setenv': {
        const i = Number(arg)
        const e = project.envs[i]
        if (!e) return
        project.setEnvIndex(i) // 纯净切换；提示只说明环境变更，不暗示执行方式已变（D02）
        ui.toast('已切换环境 · ' + e.name)
        return
      }
      case 'sidebar':
        shell.toggleSide()
        return
      case 'dismiss':
        ui.closeModal()
        ui.closePop()
        return
      default:
        // 其余动作交由页面组件处理
        return
    }
  }

  return { run }
}
