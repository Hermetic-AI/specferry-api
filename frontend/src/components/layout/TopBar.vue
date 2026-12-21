<script setup lang="ts">
import { brand } from '@/brand'
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import AppLogo from '@/components/base/AppLogo.vue'
import AppAvatar from '@/components/base/AppAvatar.vue'
import { useSession, sideSection, topSections } from '@/stores/session'
import { useUi } from '@/stores/ui'
import EnvironmentPicker from './EnvironmentPicker.vue'
import { useApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import ProjectMenu from './ProjectMenu.vue'
import { useActions } from '@/composables/useActions'
import { desktopApi } from '@/desktop'

const route = useRoute()
const session = useSession()
const ui = useUi()
const apis = useApis()
const platform = usePlatform()
const { run } = useActions()

// 画布并入测试页（P1·13）：/test?edit=canvas 时画布导航项保持高亮
const page = computed(() => {
  if (route.name === 'test' && route.query.edit === 'canvas') return 'canvas'
  return String(route.name ?? '')
})
const web = computed(() => session.device === 'web')

const primaryLinks = computed(() =>
  session.pagesForRole().filter((d) => topSections.includes(d.key)),
)
const hasSide = computed(() => sideSection(page.value) !== 'none')

const accountTitle = computed(() =>
  platform.isOnline
    ? `${platform.accountName} · ${platform.user?.username ?? ''}`
    : `林舟 · ${session.actingRole} · 切换演示角色`,
)
/** 在线模式显示服务端账号，本地模式保留演示角色名 */
const accountLabel = computed(() =>
  platform.isOnline ? platform.accountName : session.actingRole,
)
const connectionTitle = computed(() => {
  const version = platform.meta
    ? `${brand.serverName(platform.meta.name)} ${platform.meta.version} · API ${platform.meta.apiVersion}`
    : '尚未获取服务端版本'
  const err = platform.serverError ? ` · ${platform.serverError}` : ''
  return `${platform.connectionLabel}${err} · ${version}`
})

/** 开发代理仅在 Vite dev / preview server 可用（构建产物无此中间件） */
const dev = import.meta.env.DEV

/** 执行位置标签（docs/02 §1：执行端显式选择，禁止静默切换网络路径） */
const execLabel = computed(
  () =>
    ({ browser: '浏览器直连', proxy: '开发代理', sim: '模拟执行', agent: '本地 Agent' })[
      apis.execMode
    ],
)

/** 是否桌面壳（本地 Agent 原生网络可用） */
const desktop = !!desktopApi()

/** 执行位置菜单：本地 Agent 仅桌面壳可用 */
function openExecPop(anchor: EventTarget | null | undefined): void {
  if (!(anchor instanceof Element)) return
  ui.openPop(
    [
      {
        action: 'execmode:browser',
        label: '浏览器直连',
        sub: '受 CORS / 混合内容限制',
        icon: 'globe',
        active: apis.execMode === 'browser',
      },
      ...(dev
        ? [
            {
              action: 'execmode:proxy',
              label: '开发代理（仅开发态）',
              sub: '经 Vite dev server 同源转发，绕过 CORS',
              icon: 'arrow-left-right',
              active: apis.execMode === 'proxy',
            },
          ]
        : []),
      {
        action: 'execmode:sim',
        label: '模拟执行',
        sub: '离线演示数据，不发真实请求',
        icon: 'flask-conical',
        active: apis.execMode === 'sim',
      },
      ...(desktop
        ? [
            {
              action: 'execmode:agent',
              label: '本地 Agent',
              sub: '桌面原生网络栈：绕过 CORS，支持代理/证书/Cookie',
              icon: 'monitor',
              active: apis.execMode === 'agent',
            },
          ]
        : [
            {
              action: 'execmode:agent',
              label: '本地 Agent · 需要桌面客户端',
              icon: 'monitor',
            },
          ]),
    ],
    anchor,
    {
      onAction: (a) => {
        const v = a.split(':')[1]
        if (v === 'agent' && !desktop)
          ui.toast('本地 Agent 需要桌面客户端：请使用桌面应用，或改用浏览器直连与模拟执行')
        else if (v === 'browser' || v === 'sim' || v === 'proxy' || v === 'agent')
          apis.setExecMode(v)
      },
    },
  )
}
</script>

<template>
  <header class="row" id="top">
    <!-- ── 桌面端变体（原型 desktopShell + account 替换） ── -->
    <template v-if="!web">
      <button
        v-if="hasSide"
        class="icon onlyMobile"
        title="打开目录"
        aria-label="打开目录"
        @click="run('sidebar')"
      >
        <AppIcon name="menu" :size="16" />
      </button>
      <button class="wordmark" :aria-label="brand.name" @click="run('go:api')">{{ brand.name }}</button>
      <i class="line"></i>
      <button class="plain projectHome" :class="{here:page==='projects'}" aria-label="空间与项目" @click="run('go:projects')"><AppIcon name="boxes" :size="16"/><span>空间与项目</span></button>
      <ProjectMenu />
      <!-- 用户与权限：仅在线模式下的平台管理员可见（D-24 §4.7） -->
      <button v-if="session.canOpen('admin')" class="plain projectHome" aria-label="用户与权限" :class="{here:page==='admin'}" @click="run('go:admin')"><AppIcon name="lock-keyhole" :size="16"/><span>用户与权限</span></button>
      <button v-if="session.canOpen('docs')" class="plain projectHome" aria-label="文档管理" :class="{here:page==='docs'}" @click="run('go:docs')"><AppIcon name="book-open" :size="16"/><span>文档管理</span></button>
      <span class="grow"></span>
      <!-- 模式由运行形态决定（浏览器=网页端，桌面壳=桌面端），运行界面不提供切换 -->
      <button class="find" title="全局搜索" aria-label="全局搜索" @click="run('palette')">
        <AppIcon name="search" :size="16" /><span class="mid">搜索或跳转…</span>
        <kbd class="mid">Ctrl K</kbd>
      </button>
      <i class="line desk"></i>
      <span class="row desk connection" :title="connectionTitle" aria-label="平台连接状态">
        <AppIcon name="cloud" :size="15" />{{ platform.connectionLabel }}
      </span>
      <!-- 执行位置（真源：apis.execMode；本地 Agent 禁用态，不静默切换网络路径） -->
      <button class="desk" aria-label="执行位置" @click="openExecPop($event.currentTarget)">
        <i class="dot"></i>{{ execLabel }}
        <AppIcon name="chevron-down" :size="14" />
      </button>
      <EnvironmentPicker v-if="page !== 'envs'" />
      <button
        class="account"
        :title="accountTitle"
        :aria-label="accountTitle"
        @click="run('profile', $event.currentTarget)"
      >
        <AppAvatar :variant="platform.user?.avatar" :name="accountLabel" /><span class="roleName">{{ accountLabel }}</span>
        <AppIcon name="chevron-down" :size="13" />
      </button>
    </template>

    <!-- ── 网页端变体（原型 shell() #top） ── -->
    <template v-else>
      <button
        v-if="hasSide"
        class="icon onlySmall"
        title="打开目录"
        aria-label="打开目录"
        @click="run('sidebar')"
      >
        <AppIcon name="menu" :size="16" />
      </button>
      <button
        class="wordmark"
        :title="brand.name + ' 文档首页'"
        :aria-label="brand.name + ' 文档首页'"
        @click="run('go:api')"
      >
        <AppLogo /><span>{{ brand.name }}</span>
      </button>
      <i class="line"></i>
      <button class="plain projectHome" :class="{here:page==='projects'}" aria-label="空间与项目" @click="run('go:projects')"><AppIcon name="boxes" :size="16"/><span>空间与项目</span></button>
      <ProjectMenu />
      <!-- 用户与权限：仅在线模式下的平台管理员可见（D-24 §4.7） -->
      <button v-if="session.canOpen('admin')" class="plain projectHome" aria-label="用户与权限" :class="{here:page==='admin'}" @click="run('go:admin')"><AppIcon name="lock-keyhole" :size="16"/><span>用户与权限</span></button>
      <nav class="webnav" aria-label="网页端导航">
        <button
          v-for="d in primaryLinks"
          :key="d.key"
          :class="{ here: page === d.key }"
          @click="run('go:' + d.key)"
        >
          {{ d.key === 'api' ? '接口调试' : d.name }}
        </button>
        <button v-if="session.canOpen('docs')" :class="{here:page==='docs'}" @click="run('go:docs')">文档管理</button>
        <button v-if="platform.isOnline" :class="{here:page==='settings'}" @click="run('go:settings')">项目管理</button>
      </nav>
      <span class="grow"></span>
      <!-- 模式由运行形态决定（浏览器=网页端，桌面壳=桌面端），运行界面不提供切换 -->
      <button
        class="icon mid"
        title="全局搜索 Ctrl K"
        aria-label="全局搜索"
        @click="run('palette')"
      >
        <AppIcon name="search" :size="18" />
      </button>
      <button class="icon desk" title="切换主题" aria-label="切换主题" @click="run('theme')">
        <AppIcon :name="ui.theme === 'dark' ? 'sun' : 'moon'" :size="18" />
      </button>
      <span class="row desk connection" :title="connectionTitle" aria-label="平台连接状态">
        <AppIcon name="cloud" :size="15" />{{ platform.connectionLabel }}
      </span>
      <EnvironmentPicker v-if="page !== 'envs'" />
      <button
        class="account"
        :title="accountTitle"
        :aria-label="accountTitle"
        @click="run('profile', $event.currentTarget)"
      >
        <AppAvatar :variant="platform.user?.avatar" :name="accountLabel" /><span class="roleName">{{ accountLabel }}</span>
        <AppIcon name="chevron-down" :size="13" />
      </button>
    </template>
  </header>
</template>

<style scoped>
.account .roleName {
  max-width: 8em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.connection {
  color: var(--muted);
  white-space: nowrap;
  gap: 6px;
  font-size: 12px;
}
@media (max-width: 1100px) {
  #top .connection {
    display: none;
  }
}
@media (max-width: 760px) {
  #top .wordmark,
  #top .account .roleName {
    display: none;
  }
  #top:has(.environmentPicker) :deep(.projectTrigger) {
    max-width: min(230px, calc(100vw - 218px));
    min-width: 64px;
  }
  #top:has(.environmentPicker) > .line {
    display: none;
  }
  #top .find {
    width: 32px;
    flex-shrink: 0;
  }
}
@media (max-width: 460px), (min-width: 761px) and (max-width: 850px) {
  #top:has(.environmentPicker) :deep(.toolsHint) {
    display: none;
  }
}
#top:has(.webnav) > :is(.wordmark, .projectHome, .account, .connection, .icon) {
  flex-shrink: 0;
}
@media (max-width: 1340px) {
  #top:has(.webnav) .connection { display:none; }
}
@media(max-width:1200px){
  #top .projectHome span,#top .connection{display:none}
  #top .webnav{gap:12px}
}
@media (max-width: 1100px) {
  #top:has(.webnav) .account .roleName, #top:has(.webnav) .account > .ic { display:none; }
}
@media (min-width: 761px) and (max-width: 1024px) {
  #top:has(.webnav) .wordmark span, #top:has(.webnav) > .line { display:none; }
  #top:has(.webnav) :deep(.projectTrigger) { max-width: clamp(82px, calc(100vw - 682px), 172px); }
  #top:has(.webnav) :deep(.environmentPicker .switch > svg:first-child) { display:none; }
  #top:has(.webnav) .projectHome { padding-inline:4px; }
}
#top .webnav { flex-shrink:0; }
@media (max-width: 1024px) {
  #top .webnav { overflow-x:auto; scrollbar-width:none; min-width:0; gap:9px; }
  #top .webnav button { flex:none; white-space:nowrap; font-size:12px; }
}
@media (min-width: 761px) and (max-width: 860px) {
  :global(.web #top:has(.webnav)) { padding-inline: 8px; column-gap: 4px; }
}
@media(max-width:760px){
  :global(.web #top:has(.webnav)){padding-inline:7px;column-gap:3px}
  #top .projectHome{padding-inline:4px}
  #top .account .roleName,#top .account > .ic,#top .line{display:none!important}
  #top .webnav{min-width:100%;gap:4px;flex-shrink:1}
  #top .webnav button{padding-inline:4px}
}
@media (max-width: 380px) {
  #top .webnav {gap: 2px;}
  #top .webnav button {padding-inline:0;}
}
#top .projectHome[aria-label="空间与项目"] { gap:7px; height:34px; padding:0 10px; font-weight:600; border-radius:8px; }
#top .projectHome[aria-label="空间与项目"]:not(.here):not(:hover) { color:var(--text); }
@media (max-width: 760px) {
  #top .projectHome[aria-label="空间与项目"] { padding-inline: 4px; }
}
</style>

<style scoped>
.projectHome{display:inline-flex;align-items:center;gap:5px;white-space:nowrap;padding:7px 9px;border-radius:6px;color:var(--text)}
.projectHome:hover,.projectHome.here{background:var(--sel);color:var(--accent)}
@media(max-width:1100px){.projectHome span{display:none}}
</style>
