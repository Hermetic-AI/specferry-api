<script setup lang="ts">
import { brand } from '@/brand'
import AppLogo from '@/components/base/AppLogo.vue'
import { onlineActions } from '@/composables/onlineActions' 
import { computed, nextTick, ref, watch, watchEffect } from 'vue'
import { useRoute, useRouter, RouterView } from 'vue-router'
import RailNav from '@/components/layout/RailNav.vue'
import TopBar from '@/components/layout/TopBar.vue'
import StatusBar from '@/components/layout/StatusBar.vue'
import OnlineTree from '@/components/data/OnlineTree.vue'
import ModelSide from '@/components/layout/ModelSide.vue'
import ScenarioSide from '@/components/layout/ScenarioSide.vue'
import ApiTree from '@/components/data/ApiTree.vue' // 接口文档 / 文档管理共用的目录树
import { useOnlineWorkbench } from '@/composables/useOnlineWorkbench'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { usePlatform } from '@/stores/platform'
import ApiReadModal from '@/components/feedback/ApiReadModal.vue'
import { useSession, sideSection, standalone } from '@/stores/session'
import { useApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { useUi } from '@/stores/ui'
import { useShell } from '@/composables/useShell'

const route = useRoute()
const router = useRouter()
const session = useSession()
const apis = useApis()
const dataSource = useDataSource()
const ui = useUi()
const dsMode = dataSource.mode
const platform = usePlatform()
const { online, groups: onlineGroups } = useOnlineWorkbench()
const { openDetail, openLocal, mode } = useApiNavigation()
const inTeam = computed(() => dsMode.value === 'online')
const onlineApi = computed(() => inTeam.value && route.name === 'api')
const viewKey = computed(() =>
  inTeam.value && ['api', 'test', 'history'].includes(String(route.name))
    ? JSON.stringify([platform.user?.userId, platform.projectId, platform.lineId])
    : dsMode.value,
)
const { sideOpen, sideCollapsed, toggleSide, closeSide, resetTransient } = useShell()
const contentEl = ref<HTMLElement | null>(null)

const page = computed(() => String(route.name ?? ''))
watch(()=>[route.name,route.query.create,platform.authChecked,dataSource.onlineSnapshot.value],()=>{
  if(route.name!=='api'||route.query.create!=='http'||!platform.authChecked)return
  if(!platform.isOnline){void router.replace('/login');return}
  if(!dataSource.onlineSnapshot.value)return
  void router.replace('/api')
  onlineActions().edit()
},{immediate:true})
const web = computed(() => session.device === 'web')

// 仅在有业务目录的页面显示侧栏。
// 路由守卫恢复会话之前，不显示上一次本地集合，避免在线项目首屏串入本地接口。
const side = computed(() => page.value ? sideSection(page.value) : 'none')

// 网页端「卡片式内容区」：数据模型 / 自动化测试 / 项目设置三区沿用原 projectPage 样式
const cardPage = computed(
  () =>
    web.value && page.value!=='projects' &&
    (side.value === 'models' || side.value === 'test' || standalone.includes(page.value)),
)

// 目录树「打开接口」：接口域状态归 apis store，导航归壳层（原型 originalOpen）。
// 文档管理等页面内点树只切换当前文档，不跳出（A06）；接口页内窄屏选中后自动收起抽屉（W03）。
/** 窄屏抽屉收起后把焦点移到内容区标题（W03 验收：焦点转到标题） */
function focusContentTitle(): void {
  void nextTick(() => {
    const h = contentEl.value?.querySelector('h1')
    if (!h) return
    h.setAttribute('tabindex', '-1')
    h.focus()
  })
}

let sideTrigger: HTMLElement | null = null
watch(
  sideOpen,
  (open) => {
    if (open) {
      const active = document.activeElement
      sideTrigger =
        active instanceof HTMLElement && active !== document.body
          ? active
          : document.querySelector<HTMLElement>('#content [aria-label="目录"]')
    } else {
      sideTrigger?.focus({ preventScroll: true })
      sideTrigger = null
    }
  },
  { flush: 'sync' },
)

function closeTreeDrawer() {
  if (window.innerWidth <= 1020) {
    if (sideOpen.value) {
      closeSide()
      focusContentTitle()
    }
  }
}

function selectFromTree(i: number) {
  if (route.name !== 'api') {
    ;(inTeam.value ? online : apis).openItem(i)
    return
  }
  openDetail(i)
  closeTreeDrawer()
}

// 协议中心上报的是本地集合下标。
function openApi(i: number) {
  openLocal(i)
  closeTreeDrawer()
}

// 页面组件上报的壳层动作（ApiView 的 read / go / toggle-side，CatalogView 的 open）
function onRead() {
  ui.openModal({
    title: apis.item().name,
    component: ApiReadModal,
    props: { idx: apis.current },
  })
}
function onGo(target: string) {
  void router.push('/' + target)
}
function onToggleSide() {
  toggleSide()
}

// 原型 shell()：body 级模式类
watchEffect(() => {
  document.body.classList.toggle('web', web.value)
  document.body.classList.toggle('projectPage', cardPage.value)
  document.body.classList.toggle(
    'webRun',
    web.value && page.value === 'api' && !session.useReader(),
  )
})

// 切回网页端时目录始终展开（原型 shell()），并复位抽屉/全屏态
watch(web, (w) => {
  if (!w) return
  sideCollapsed.value = false
  resetTransient()
})

// 页面切换后内容区回到顶部（原型 go()）
watch(page, () => {
  apis.full = false
  if (contentEl.value) contentEl.value.scrollTop = 0
})

// 响应区展开状态绑定在实际内容容器上（原型 #content.full：隐藏请求区，响应占满，A04）
const contentFullClass = computed(() => page.value === 'api' && mode.value === 'debug' && (onlineApi.value ? online.full : apis.full))
</script>

<template>
  <div v-if="page && (page === 'login' || !web || platform.isOnline)" id="shell" :class="{ loginShell: page === 'login' }">
    <RailNav v-if="page !== 'login'" />
    <TopBar v-if="page !== 'login'" />
    <header v-else id="top" class="row">
      <AppLogo v-if="brand.logo" />
      <span class="wordmark">{{ brand.name }}</span>
    </header>
    <div id="workspace">
      <aside
        v-if="side !== 'none'"
        class="col"
        id="side"
        :class="{ open: sideOpen, closed: sideCollapsed }"
      >
        <ApiTree v-if="side === 'tree'" :key="dsMode" :online-groups="inTeam ? onlineGroups : undefined"
          @toggle-side="toggleSide" @open="selectFromTree" @browse="closeTreeDrawer" />
        <OnlineTree v-else-if="inTeam && side === 'models'" @toggle-side="toggleSide" />
        <ModelSide v-else-if="side === 'models'" />
        <template v-else-if="side === 'test'">
          <div id="runOverview"></div>
          <div class="scenarioPane"><ScenarioSide :key="viewKey" /></div>
        </template>
      </aside>
      <div id="shade" @click="toggleSide"></div>
      <main ref="contentEl" class="col" id="content" :class="{ full: contentFullClass }">
        <div v-if="onlineApi && !online.items.length" class="empty" style="margin:auto">
          <button class="btn onlySmall" @click="toggleSide">目录</button>
          <p v-if="dataSource.onlineLoading.value">正在加载接口…</p>
          <p v-else-if="dataSource.onlineError.value">接口加载失败，请刷新重试。</p>
          <p v-else-if="!platform.lineId">请选择在线项目</p>
          <template v-else>
            <h2>{{ platform.currentProject?.displayName }}还没有接口</h2>
            <div v-if="platform.can('contract.write')" class="row" style="justify-content:center;margin-top:16px">
              <button class="btn primary" @click="router.push('/formats?target=online')">导入 OpenAPI</button>
              <button class="btn" @click="onlineActions().edit()">新建接口</button>
            </div>
          </template>
        </div>
        <div v-else-if="inTeam && page === 'test' && !dataSource.onlineSnapshot.value" class="empty">
          {{ dataSource.onlineError.value ? '无法加载项目接口，请检查项目权限或刷新重试。' : '正在加载项目接口…' }}
        </div>
        <RouterView v-else :key="viewKey" @read="onRead" @go="onGo" @toggle-side="onToggleSide" @open="openApi" />
      </main>
    </div>
    <StatusBar v-if="page !== 'login'" />
  </div>
</template>

<style scoped>
#shell.loginShell {
  grid-template-columns: 100%;
}
#shell.loginShell #top {
  grid-column: 1;
  display: flex;
  align-items: center;
  height: 56px;
}
#shell.loginShell #workspace {
  grid-column: 1;
}
.scenarioPane {
  display: contents;
}
#runOverview:empty,
#runOverview:not(:empty) + .scenarioPane {
  display: none;
}
#runOverview {
  overflow: auto;
}
</style>
