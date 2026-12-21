<script setup lang="ts">
/**
 * 用户与权限（独立页 /admin，仅平台管理员）。
 * 左侧子导航 + 右侧内容区，层级标签用「平台 / 空间 / 项目」：
 * - 概览 / 用户 / 安全设置 / 审计日志：平台层
 * - 空间与成员：空间层；项目与成员：项目层
 * - 角色与权限：三层各一个页签（平台角色 / 空间角色 / 项目角色）
 * 非平台管理员访问时显示页内「无权限」视角（不重定向），路由守卫只保证在线。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import { usePlatform } from '@/stores/platform'
import { useAdmin } from '@/stores/admin'
import { useUi } from '@/stores/ui'
import type { AdminUser } from '@/api/admin'
import OverviewPanel from './OverviewPanel.vue'
import UserPanel from './UserPanel.vue'
import UserDrawer from './UserDrawer.vue'
import SpaceMemberPanel from './SpaceMemberPanel.vue'
import ProjectMemberPanel from './ProjectMemberPanel.vue'
import RolePanel from './RolePanel.vue'
import SettingsPanel from './SettingsPanel.vue'
import AuditPanel from './AuditPanel.vue'

type Section = 'overview' | 'users' | 'spaces' | 'projects' | 'roles' | 'settings' | 'audit'

const SECTION_TITLES: Record<Section, { title: string; tier: '平台' | '空间' | '项目'; sub: string }> = {
  overview: {
    title: '用户与权限',
    tier: '平台',
    sub: '管理平台账号、平台管理员，以及每个空间和项目里的成员与角色，并查看审计日志。',
  },
  users: {
    title: '用户',
    tier: '平台',
    sub: '账号属于整个平台。「平台角色」一列可以直接授予或取消平台管理员；加入哪个空间、担任什么角色，在「空间与成员」「项目与成员」里配置。',
  },
  spaces: {
    title: '空间与成员',
    tier: '空间',
    sub: '空间角色只管空间自身：成员、角色、设置和新建项目。空间内项目角色会对这个空间里的全部项目生效。',
  },
  projects: {
    title: '项目与成员',
    tier: '项目',
    sub: '项目角色决定一个人在这个项目里能做什么。项目专属角色只对当前这一个项目生效，和从空间继承的角色取并集。',
  },
  roles: {
    title: '角色与权限',
    tier: '平台',
    sub: '平台、空间、项目三层各有自己的角色和权限，互不混用。先选一层，再看这一层的角色能做什么。',
  },
  settings: {
    title: '安全设置',
    tier: '平台',
    sub: '平台级的账号策略和登录方式。',
  },
  audit: {
    title: '审计日志',
    tier: '平台',
    sub: '登录、账号、角色与授权变更都会留痕。被拒绝的操作同样记录，并说明被拒的原因。',
  },
}

const route = useRoute()
const router = useRouter()
const platform = usePlatform()
const admin = useAdmin()
const ui = useUi()

const section = ref<Section>(normalize((route.query.section as string | undefined) ?? 'overview'))
const roleTab = ref<'platform' | 'space' | 'project'>('platform')
const drawerUser = ref<AdminUser | null>(null)

function normalize(value: string | undefined): Section {
  return (['overview', 'users', 'spaces', 'projects', 'roles', 'settings', 'audit'] as const).includes(
    value as Section,
  )
    ? (value as Section)
    : 'overview'
}

const isPlatformAdmin = computed(() => platform.isOnline && platform.user?.instanceAdmin === true)

const meta = computed(() => SECTION_TITLES[section.value])

const userCount = computed(() => admin.overview?.users)

function go(next: Section): void {
  section.value = next
}

function openRoleTab(tab: 'platform' | 'space' | 'project'): void {
  roleTab.value = tab
  go('roles')
}

/** 切到用户页并打开某个用户的抽屉（概览、角色页共用） */
function openUser(user: AdminUser): void {
  drawerUser.value = user
}

function openUserById(userId: string): void {
  const found = admin.users.find((u) => u.userId === userId)
  if (found) openUser(found)
}

watch(
  section,
  (next) => {
    admin.clearActionError()
    if (next === 'overview') void admin.loadOverview()
    else if (next === 'users') void admin.loadUsers({ page: 0 })
    else if (next === 'roles') void admin.loadPermissions()
    else if (next === 'settings') {
      void admin.loadSettings()
      void admin.loadProviders()
    }
    // 空间与成员 / 项目与成员 / 审计日志由各自面板自取数据
    const query = { ...route.query, section: next }
    void router.replace({ query })
  },
  // immediate：深链直达某个区块（/admin?section=users）时也要加载数据
  { immediate: true },
)

watch(
  () => [platform.user?.userId, platform.isOnline] as const,
  () => {
    if (!platform.isOnline) return
    drawerUser.value = null
    admin.reset()
    if (isPlatformAdmin.value) void admin.loadOverview()
  },
)

onMounted(() => {
  if (isPlatformAdmin.value) void admin.loadOverview()
})
</script>

<template>
  <!-- 非平台管理员：页内「无权限」视角，不重定向 -->
  <div v-if="platform.isOnline && !isPlatformAdmin" class="page denyPage">
    <div class="denyBox">
      <div class="bigIcon"><AppIcon name="lock-keyhole" :size="27" /></div>
      <h1>需要平台管理员权限</h1>
      <p class="sub measured">
        「用户与权限」只对平台管理员开放。当前账号
        {{ platform.accountName }}（{{ platform.user?.username }}）
        可以管理自己担任管理员的项目成员，但没有平台账号与空间角色的管理权。
      </p>
      <p class="sub">如需开通账号或调整角色，请联系平台管理员。</p>
      <div class="denyActions">
        <button class="btn primary" @click="router.push('/api')">返回接口文档</button>
        <button class="btn" @click="router.push('/team')">查看我的权限</button>
      </div>
    </div>
  </div>

  <div v-else-if="platform.isOnline" class="adminPage">
    <aside class="subnav" aria-label="用户与权限导航">
      <button
        v-for="item in [
          { key: 'overview', icon: 'activity', label: '概览' },
          { key: 'users', icon: 'user', label: '用户', count: userCount },
          { key: 'spaces', icon: 'boxes', label: '空间与成员' },
          { key: 'projects', icon: 'workflow', label: '项目与成员' },
        ] as const"
        :key="item.key"
        class="snav"
        :class="{ on: section === item.key }"
        @click="go(item.key)"
      >
        <AppIcon :name="item.icon" :size="15" />{{ item.label
        }}<span v-if="'count' in item && item.count !== undefined" class="cnt">{{ item.count }}</span>
      </button>
      <button
        class="snav grp"
        :class="{ on: section === 'roles' }"
        @click="section !== 'roles' ? go('roles') : openRoleTab(roleTab)"
      >
        <AppIcon name="key" :size="15" />角色与权限
      </button>
      <button
        v-for="tab in [
          { key: 'platform', label: '平台角色' },
          { key: 'space', label: '空间角色' },
          { key: 'project', label: '项目角色' },
        ] as const"
        :key="tab.key"
        class="snav subnav-sub"
        :class="{ on: section === 'roles' && roleTab === tab.key }"
        @click="openRoleTab(tab.key)"
      >
        {{ tab.label }}
      </button>
      <button class="snav" :class="{ on: section === 'settings' }" @click="go('settings')">
        <AppIcon name="lock-keyhole" :size="15" />安全设置
      </button>
      <button class="snav" :class="{ on: section === 'audit' }" @click="go('audit')">
        <AppIcon name="list" :size="15" />审计日志
      </button>
      <div class="subFoot">
        <AppIcon name="lock-keyhole" :size="13" />
        <span>仅平台管理员可见</span>
      </div>
    </aside>

    <div class="content">
      <div class="pageHead">
        <div>
          <div class="row">
            <span class="lv" :class="'lv-' + meta.tier">{{ meta.tier }}</span>
            <h1>{{ meta.title }}</h1>
          </div>
          <p class="sub measured">{{ meta.sub }}</p>
        </div>
        <button class="icon" title="刷新" aria-label="刷新" @click="ui.toast('已刷新')">
          <AppIcon name="refresh-cw" />
        </button>
      </div>
      <PlatformErrorBox v-if="admin.actionError" :info="admin.actionError" />
      <OverviewPanel v-show="section === 'overview'" @open-user="openUserById" />
      <UserPanel v-show="section === 'users'" @open-user="openUser" />
      <SpaceMemberPanel v-show="section === 'spaces'" />
      <ProjectMemberPanel v-show="section === 'projects'" />
      <RolePanel v-show="section === 'roles'" v-model:tab="roleTab" @open-user="openUserById" />
      <SettingsPanel v-show="section === 'settings'" />
      <AuditPanel v-show="section === 'audit'" />
    </div>

    <UserDrawer v-if="drawerUser" :user="drawerUser" @close="drawerUser = null" @changed="admin.loadUsers({})" />
  </div>

  <div v-else class="page denyPage">
    <div class="denyBox">
      <div class="bigIcon"><AppIcon name="cloud" :size="27" /></div>
      <h1>需要登录</h1>
      <p class="sub measured">「用户与权限」在登录平台服务后可用。</p>
      <div class="denyActions">
        <button class="btn primary" @click="router.push('/login')">登录</button>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
export default { name: 'AdminView' }
</script>

<style scoped lang="less">
.adminPage {
  display: grid;
  grid-template-columns: clamp(196px, 17vw, 236px) minmax(0, 1fr);
  min-height: 100%;
  align-items: stretch;
}
.subnav {
  background: var(--soft);
  border-right: 1px solid var(--line);
  padding: 14px 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.snav {
  height: 35px;
  padding: 0 10px;
  border-radius: 7px;
  display: flex;
  align-items: center;
  gap: 9px;
  color: var(--text);
  width: 100%;
  justify-content: flex-start;
  font-size: 13.5px;
}
.snav:hover {
  background: var(--hover);
  color: var(--ink);
}
.snav.on {
  background: var(--light, color-mix(in srgb, var(--accent) 12%, transparent));
  color: var(--accent);
  font-weight: 600;
}
.snav.grp {
  margin-top: 10px;
}
.subnav-sub {
  height: 30px;
  padding-left: 35px;
  font-size: 13px;
}
.cnt {
  margin-left: auto;
  font-size: 12px;
  color: var(--muted);
}
.subFoot {
  margin-top: auto;
  padding: 10px 8px 0;
  border-top: 1px solid var(--line);
  font-size: 12px;
  color: var(--muted);
  display: grid;
  gap: 4px;
  justify-items: start;
}
.content {
  padding: 14px 26px 60px;
  max-width: 1460px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.pageHead {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}
.pageHead h1 {
  font-size: 21px;
}
.lv {
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
  flex: none;
}
.lv-平台 {
  color: #8341c6;
  background: #8341c616;
}
.lv-空间 {
  color: var(--accent);
  background: var(--light, color-mix(in srgb, var(--accent) 12%, transparent));
}
.lv-项目 {
  color: #0f8a63;
  background: #0f8a6316;
}
.denyPage {
  display: grid;
  place-items: start center;
  padding-top: 9vh;
}
.denyBox {
  max-width: 540px;
  text-align: center;
}
.denyBox .bigIcon {
  width: 58px;
  height: 58px;
  border-radius: 16px;
  background: var(--light, color-mix(in srgb, var(--accent) 12%, transparent));
  color: var(--accent);
  display: grid;
  place-items: center;
  margin: 0 auto 14px;
}
.denyBox h1 {
  font-size: 20px;
}
.denyBox .sub {
  margin: 8px 0 14px;
}
.denyActions {
  display: flex;
  justify-content: center;
  gap: 10px;
}
.measured {
  max-width: 60ch;
  line-height: 1.6;
}
.row {
  display: flex;
  align-items: center;
  gap: 10px;
}
@media (max-width: 900px) {
  .adminPage {
    grid-template-columns: minmax(0, 1fr);
  }
  .subnav {
    flex-direction: row;
    overflow-x: auto;
    border-right: 0;
    border-bottom: 1px solid var(--line);
    padding: 8px;
  }
  .subnav .snav {
    width: auto;
    flex: none;
  }
  .subFoot {
    display: none;
  }
  .content {
    padding: 14px;
  }
}
</style>
