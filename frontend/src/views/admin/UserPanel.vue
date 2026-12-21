<script setup lang="ts">
/**
 * 用户页：搜索、筛选（全部/正常/已停用/待改密/平台管理员）、分页、
 * 表格（用户/状态/平台角色下拉直接授予取消/空间与项目角色 chips/最近登录/行菜单）。
 * 「平台角色」下拉选中后先确认再生效；对自己与最后一个启用的平台管理员禁用。
 * 角色一律显示中文名：空间/项目角色编码经角色清单（/workspaces/{id}/roles）映射后渲染。
 */
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import UserCreateDialog from './UserCreateDialog.vue'
import UserEditDialog from './UserEditDialog.vue'
import TempPasswordDialog from './TempPasswordDialog.vue'
import { adminApi, type AdminUser } from '@/api/admin'
import { management } from '@/api/management'
import { useAdmin, type UserFilter } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi, type PopItem } from '@/stores/ui'

const emit = defineEmits<{ 'open-user': [user: AdminUser] }>()

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const currentUserId = computed(() => platform.user?.userId ?? '')

const searchText = ref('')
const activeAdminCount = ref(0)

/** workspaceId → (角色编码 → 显示名)；来自各空间的角色清单，编码不上屏 */
const roleLabelMap = ref<Record<string, Record<string, string>>>({})

async function loadRoleLabels(users: AdminUser[]): Promise<void> {
  const ids = new Set<string>()
  for (const u of users) for (const s of u.spaces) if (!s.personal) ids.add(s.workspaceId)
  const known = roleLabelMap.value
  const next: Record<string, Record<string, string>> = {}
  for (const id of ids) next[id] = known[id] ?? {}
  const missing = [...ids].filter((id) => !known[id])
  await Promise.all(
    missing.map(async (id) => {
      try {
        const roles = await management.roles(id)
        next[id] = Object.fromEntries(roles.map((r) => [r.code, r.displayName]))
      } catch {
        next[id] = {}
      }
    }),
  )
  roleLabelMap.value = next
}

async function loadActiveAdminCount(): Promise<void> {
  try {
    const res = await adminApi.listUsers({ instanceAdmin: true, size: 100 })
    activeAdminCount.value = res.users.filter((u) => u.state === 'ACTIVE').length
  } catch {
    activeAdminCount.value = 0
  }
}

function refresh(): void {
  void admin.loadUsers({ query: searchText.value, page: 0, force: true })
  void loadActiveAdminCount()
}

watch(
  () => admin.users,
  (users) => {
    void loadRoleLabels(users)
  },
  { immediate: true, deep: false },
)

const FILTERS: { key: UserFilter; label: string }[] = [
  { key: 'all', label: '全部' },
  { key: 'active', label: '正常' },
  { key: 'disabled', label: '已停用' },
  { key: 'must', label: '待改密' },
  { key: 'ia', label: '平台管理员' },
]

const pageCount = computed(() =>
  admin.usersFilter === 'must' ? 1 : Math.max(1, Math.ceil(admin.usersTotal / Math.max(1, admin.usersSize))),
)

function setFilter(key: UserFilter): void {
  void admin.loadUsers({ filter: key, page: 0, force: true })
}

function prevPage(): void {
  if (admin.usersPage > 0) void admin.loadUsers({ page: admin.usersPage - 1 })
}
function nextPage(): void {
  if (admin.usersPage + 1 < pageCount.value) void admin.loadUsers({ page: admin.usersPage + 1 })
}

/* ---------------- 行展示辅助 ---------------- */

function stateText(u: AdminUser): string {
  if (u.state !== 'ACTIVE') return '已停用'
  if (u.mustChangePassword) return '待改密'
  return '正常'
}

function relTime(iso: string | null): string {
  if (!iso) return '从未'
  const d = new Date(iso)
  if (!Number.isFinite(d.getTime())) return '从未'
  const pad = (n: number) => String(n).padStart(2, '0')
  const hm = pad(d.getHours()) + ':' + pad(d.getMinutes())
  const days = Math.round((Date.now() - d.getTime()) / 86400000)
  if (days <= 0) return '今天 ' + hm
  if (days === 1) return '昨天 ' + hm
  if (days < 7) return days + ' 天前'
  return `${d.getMonth() + 1} 月 ${d.getDate()} 日`
}

function spaceChips(u: AdminUser): string[] {
  const out: string[] = []
  let personal = 0
  for (const s of u.spaces) {
    if (s.personal) {
      personal++
      continue
    }
    const labels = roleLabelMap.value[s.workspaceId] ?? {}
    const role = s.spaceRoles.length ? s.spaceRoles.map((c) => labels[c] ?? '空间成员').join('、') : '空间成员'
    out.push(`${s.name} · ${role}`)
  }
  if (personal) out.push(`个人空间 ×${personal}`)
  return out.slice(0, 4)
}

function projectChips(u: AdminUser): string[] {
  return u.projectRoles
    .slice(0, 3)
    .map((p) => {
      const labels = roleLabelMap.value[p.workspaceId] ?? {}
      return `${p.name} · ${labels[p.role] ?? '项目角色'}（项目专属）`
    })
}

function isLastActiveAdmin(u: AdminUser): boolean {
  return u.instanceAdmin && activeAdminCount.value <= 1
}

/* ---------------- 写操作 ---------------- */

function fail(err: unknown): void {
  ui.toast(admin.errorInfo(err).message)
}

function afterWrite(): void {
  void admin.loadUsers({ force: true })
  void admin.loadOverview(true)
  void loadActiveAdminCount()
}

function confirmInstanceAdmin(u: AdminUser, want: boolean): void {
  ui.openModal({
    title: want ? `把 ${u.displayName} 设为平台管理员` : `取消 ${u.displayName} 的平台管理员`,
    component: ConfirmDialog,
    props: {
      message: u.username,
      details: want
        ? [
            '对方可以管理全部账号、空间与角色，查看全部审计日志。',
            '不会因此获得项目内容的读取权限。',
          ]
        : ['对方将不能再管理账号、空间与审计。', '对方需要重新登录。', '对方在空间和项目里的角色不受影响。'],
      confirmText: want ? '设为平台管理员' : '取消平台管理员',
      danger: !want,
      onConfirm: () => {
        admin
          .setInstanceAdmin(u.userId, want)
          .then(() => {
            afterWrite()
            ui.toast(want ? '已设为平台管理员' : '已取消平台管理员')
          })
          .catch(fail)
      },
    },
  })
}

function onInstanceAdminChange(u: AdminUser, want: boolean): void {
  if (u.userId === currentUserId.value) return
  if (u.instanceAdmin === want) return
  confirmInstanceAdmin(u, want)
}

function confirmState(u: AdminUser): void {
  const disable = u.state === 'ACTIVE'
  ui.openModal({
    title: (disable ? '停用 ' : '启用 ') + u.displayName,
    component: ConfirmDialog,
    props: {
      message: u.username,
      details: disable
        ? ['立即无法登录，已登录的会话全部下线。', '所属空间与角色保留，恢复后权限不变。', '不删除任何数据。']
        : ['恢复登录。之前的空间角色与项目角色继续有效。'],
      confirmText: disable ? '停用账号' : '启用账号',
      danger: disable,
      onConfirm: () => {
        admin
          .setUserState(u.userId, disable ? 'DISABLED' : 'ACTIVE')
          .then(() => {
            afterWrite()
            ui.toast(disable ? '账号已停用，会话已下线' : '账号已启用')
          })
          .catch(fail)
      },
    },
  })
}

function resetPassword(u: AdminUser): void {
  admin
    .resetPassword(u.userId)
    .then((password) => {
      afterWrite()
      ui.openModal({
        title: '临时密码',
        component: TempPasswordDialog,
        props: { password, username: u.username },
      })
    })
    .catch(fail)
}

function revokeSessions(u: AdminUser): void {
  ui.openModal({
    title: `下线 ${u.displayName} 的全部会话`,
    component: ConfirmDialog,
    props: {
      message: u.username,
      details: ['对方需要重新登录。', '不影响其权限与数据。'],
      confirmText: '全部下线',
      onConfirm: () => {
        admin
          .revokeSessions(u.userId)
          .then(() => {
            ui.toast('会话已下线')
          })
          .catch(fail)
      },
    },
  })
}

function openEdit(u: AdminUser): void {
  ui.openModal({ title: '编辑资料', component: UserEditDialog, props: { user: u } })
}

function openCreate(): void {
  ui.openModal({ title: '新建用户', component: UserCreateDialog })
}

type MenuAction = 'detail' | 'edit' | 'reset' | 'kick' | 'ia' | 'state'

function rowMenu(event: MouseEvent, u: AdminUser): void {
  const anchor = event.currentTarget
  if (!(anchor instanceof HTMLElement)) return
  const self = u.userId === currentUserId.value
  const items: (PopItem & { action: MenuAction })[] = [
    { action: 'detail', label: '查看详情与权限', icon: 'user' },
    { action: 'edit', label: '编辑资料', icon: 'pencil' },
    { action: 'reset', label: '重置密码', icon: 'key' },
    { action: 'kick', label: '强制下线', icon: 'unplug' },
    {
      action: 'ia',
      label: u.instanceAdmin ? '取消平台管理员' : '设为平台管理员',
      icon: 'gem',
      ...(self ? { sub: '不能对自己操作' } : {}),
    },
    {
      action: 'state',
      label: u.state === 'ACTIVE' ? '停用账号' : '启用账号',
      icon: u.state === 'ACTIVE' ? 'minus' : 'check',
      danger: u.state === 'ACTIVE',
      ...(self ? { sub: '不能对自己操作' } : {}),
    },
  ]
  ui.openPop(items, anchor, {
    onAction: (key) => {
      const action = key as MenuAction
      if (action === 'detail') emit('open-user', u)
      else if (action === 'edit') openEdit(u)
      else if (action === 'reset') resetPassword(u)
      else if (action === 'kick') revokeSessions(u)
      else if (action === 'ia') {
        if (self) ui.toast('不能改变自己的平台管理员身份')
        else confirmInstanceAdmin(u, !u.instanceAdmin)
      } else if (action === 'state') {
        if (self) ui.toast('不能停用自己')
        else confirmState(u)
      }
    },
  })
}
</script>

<template>
  <div class="userPanel">
    <div class="toolbar">
      <button class="btn primary" data-testid="create-user" @click="openCreate">
        <AppIcon name="plus" :size="15" />新建用户
      </button>
      <input
        v-model="searchText"
        type="search"
        class="field search"
        placeholder="搜索登录名或显示名"
        aria-label="搜索用户"
        @keydown.enter="refresh"
      />
      <div class="chips">
        <button
          v-for="f in FILTERS"
          :key="f.key"
          class="fchip"
          :class="{ on: admin.usersFilter === f.key }"
          @click="setFilter(f.key)"
        >
          {{ f.key === 'ia' ? '平台管理员' : f.key === 'must' ? '待改密' : f.key === 'all' ? '全部' : f.key === 'active' ? '正常' : '已停用' }}
        </button>
      </div>
    </div>

    <div v-if="admin.usersLoading" class="sub" role="status">正在读取用户列表…</div>
    <div v-else-if="admin.forbidden && !admin.users.length" class="notice">
      需要平台管理员权限才能读取用户列表。
    </div>
    <div v-else-if="admin.usersError" class="notice">{{ admin.usersError.message }}</div>

    <STable v-else-if="admin.users.length" cls="users" :heads="['用户', '状态', '平台角色', '空间与项目角色', '最近登录', '']">
      <tr v-for="u in admin.users" :key="u.userId" data-testid="user-row" @dblclick="emit('open-user', u)">
        <td>
          <div class="row">
            <button class="link nameBtn" @click="emit('open-user', u)">{{ u.displayName }}</button>
            <span v-if="u.userId === currentUserId" class="tag">本人</span>
            <span class="sub">@{{ u.username }}</span>
          </div>
        </td>
        <td>
          <span class="pill" :class="{ off: u.state !== 'ACTIVE', warn: u.state === 'ACTIVE' && u.mustChangePassword }">
            <i></i>{{ stateText(u) }}
          </span>
        </td>
        <td>
          <select
            class="field iaSelect"
            :value="u.instanceAdmin ? 'ia' : ''"
            :aria-label="'平台角色 · ' + u.displayName"
            :disabled="u.userId === currentUserId || isLastActiveAdmin(u)"
            :title="u.userId === currentUserId ? '不能改变自己的平台管理员身份' : isLastActiveAdmin(u) ? '最后一个启用的平台管理员不能被取消' : ''"
            @change="onInstanceAdminChange(u, ($event.target as HTMLSelectElement).value === 'ia')"
          >
            <option value="">无</option>
            <option value="ia">平台管理员</option>
          </select>
          <span v-if="isLastActiveAdmin(u)" class="tag exp">最后一个</span>
        </td>
        <td>
          <div class="row chipsCell">
            <span v-for="(c, i) in [...spaceChips(u), ...projectChips(u)]" :key="i" class="tag">{{ c }}</span>
            <span v-if="!u.spaces.length && !u.projectRoles.length" class="sub">未加入任何空间</span>
          </div>
        </td>
        <td class="num">{{ relTime(u.lastLoginAt) }}</td>
        <td>
          <button class="icon" :aria-label="'更多操作 · ' + u.displayName" @click="rowMenu($event, u)">
            <AppIcon name="ellipsis" :size="15" />
          </button>
        </td>
      </tr>
    </STable>
    <div v-else class="notice">没有匹配的账号。换个关键词，或清除筛选条件。</div>

    <div class="tfoot">
      <span>共 {{ admin.usersFilter === 'must' ? admin.users.length : admin.usersTotal }} 个账号 · 每页 {{ admin.usersSize }} 个 · 第 {{ admin.usersPage + 1 }} / {{ pageCount }} 页</span>
      <div class="row">
        <button class="btn small" :disabled="admin.usersPage <= 0 || admin.usersLoading" @click="prevPage">上一页</button>
        <button class="btn small" :disabled="admin.usersPage + 1 >= pageCount || admin.usersLoading" @click="nextPage">下一页</button>
      </div>
    </div>
    <p class="sub" style="margin-top: 10px">
      调整角色或停用后，对方需要重新登录。临时密码只显示一次；重置密码、强制下线与平台角色的变更都会写入审计日志。
    </p>
  </div>
</template>

<script lang="ts">
export default { name: 'UserPanel' }
</script>

<style scoped lang="less">
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.search {
  width: 240px;
}
.chips {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.fchip {
  height: 29px;
  padding: 0 10px;
  border-radius: 7px;
  font-size: 13px;
  color: var(--muted);
  border: 1px solid transparent;
}
.fchip:hover {
  background: var(--hover);
  color: var(--ink);
}
.fchip.on {
  background: color-mix(in srgb, var(--accent) 12%, transparent);
  color: var(--accent);
  font-weight: 600;
}
.row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.nameBtn {
  font-weight: 600;
  color: var(--ink);
}
.pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  font-size: 13px;
  color: var(--text);
}
.pill i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #0f8a63;
  flex: none;
}
.pill.off i {
  background: var(--muted);
}
.pill.warn i {
  background: #e0a030;
}
.iaSelect {
  width: auto;
  min-width: 108px;
  height: 29px;
  font-size: 12.5px;
  padding: 4px 8px;
}
.tag.exp {
  color: #b26a05;
  background: #b26a0514;
}
.chipsCell {
  max-width: 360px;
}
.tfoot {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 2px;
  font-size: 12.5px;
  color: var(--muted);
}
.tfoot .row {
  margin-left: auto;
}
:deep(.users) {
  min-width: 760px;
}
:deep(.users td) {
  padding: 12px 12px;
}
.num {
  font-variant-numeric: tabular-nums;
  color: var(--muted);
  white-space: nowrap;
}
@media (max-width: 900px) {
  .toolbar {
    flex-direction: column;
    align-items: stretch;
  }
}
</style>
