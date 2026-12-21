<script setup lang="ts">
/**
 * 用户详情抽屉（点用户行的右侧抽屉）：
 * - 三层角色概览（平台角色下拉可改）
 * - 账号信息
 * - 空间角色行（空间角色 + 空间内项目角色两字段下拉，改后提示需重新登录）
 * - 项目专属角色列表 + 添加（选空间/项目/角色/有效期，有效期可为空）
 * - 权限检查（选一个项目 → /admin/access/check，渲染平台/空间/项目三块，item 显示中文名 + 来源）
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import { adminApi, type AdminUser, type AccessCheckResponse, type UserAccessView } from '@/api/admin'
import { management, type ManagedProject } from '@/api/management'
import { teamApi } from '@/api/team'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import UserEditDialog from './UserEditDialog.vue'
import TempPasswordDialog from './TempPasswordDialog.vue'
import type { RoleOption } from '@/components/domain/members/memberView'

const props = defineProps<{ user: AdminUser }>()
const emit = defineEmits<{ close: []; changed: [] }>()

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const currentUserId = computed(() => platform.user?.userId ?? '')
const self = computed(() => props.user.userId === currentUserId.value)
const access = ref<UserAccessView | null>(null)
const loadError = ref('')

/** workspaceId → 角色清单（编码 → 显示名）与项目列表（权限检查 / 授权表单用） */
const roleMap = ref<Record<string, { space: RoleOption[]; project: RoleOption[] }>>({})
const projectsMap = ref<Record<string, ManagedProject[]>>({})

async function loadAccess(force = false): Promise<void> {
  loadError.value = ''
  access.value = (await admin.loadAccess(props.user.userId, force)) ?? null
  if (!access.value) loadError.value = '读取访问概览失败，请稍后重试。'
}

async function ensureSpaceData(workspaceId: string): Promise<void> {
  if (roleMap.value[workspaceId] && projectsMap.value[workspaceId]) return
  const entry = roleMap.value[workspaceId] ?? { space: [], project: [] }
  try {
    const roles = await management.roles(workspaceId)
    entry.space = roles.filter((r) => r.kind === 'SPACE').map((r) => ({ code: r.code, label: r.displayName }))
    entry.project = roles
      .filter((r) => r.kind === 'PROJECT' && !r.projectId)
      .map((r) => ({ code: r.code, label: r.displayName }))
  } catch {
    /* 角色清单不可用时下拉为空 */
  }
  roleMap.value = { ...roleMap.value, [workspaceId]: entry }
  if (!projectsMap.value[workspaceId]) {
    try {
      projectsMap.value = {
        ...projectsMap.value,
        [workspaceId]: await management.projects(workspaceId),
      }
    } catch {
      projectsMap.value = { ...projectsMap.value, [workspaceId]: [] }
    }
  }
}

onMounted(async () => {
  await loadAccess(true)
  if (access.value) {
    for (const s of access.value.spaces) await ensureSpaceData(s.workspaceId)
    // 预取每个项目专属角色的可选角色（空间共用 + 本项目专属）
    for (const p of access.value.projectRoles) void roleOptionsFor(p.workspaceId, p.projectId)
  }
  try {
    const res = await adminApi.listUsers({ instanceAdmin: true, size: 100 })
    adminCount.value = res.users.filter((u) => u.state === 'ACTIVE').length
  } catch {
    adminCount.value = 0
  }
})

watch(
  () => props.user.userId,
  () => {
    access.value = null
    roleMap.value = {}
    projectsMap.value = {}
    projectRoleOptions.value = {}
    void loadAccess(true)
  },
)

/* ---------------- 三层角色概览 / 平台角色 ---------------- */

function fail(err: unknown): void {
  ui.toast(admin.errorInfo(err).message)
}

function changed(): void {
  emit('changed')
  void loadAccess(true)
}

const adminCount = ref(0)

function confirmInstanceAdmin(want: boolean): void {
  if (self.value) return
  ui.openModal({
    title: want ? `把 ${props.user.displayName} 设为平台管理员` : `取消 ${props.user.displayName} 的平台管理员`,
    component: ConfirmDialog,
    props: {
      message: props.user.username,
      details: want
        ? ['对方可以管理全部账号、空间与角色，查看全部审计日志。', '不会因此获得项目内容的读取权限。']
        : ['对方将不能再管理账号、空间与审计。', '对方需要重新登录。'],
      confirmText: want ? '设为平台管理员' : '取消平台管理员',
      danger: !want,
      onConfirm: () => {
        admin
          .setInstanceAdmin(props.user.userId, want)
          .then(() => {
            changed()
            ui.toast(want ? '已设为平台管理员' : '已取消平台管理员')
          })
          .catch(fail)
      },
    },
  })
}

/* ---------------- 空间角色行（两字段） ---------------- */

/** 行内两字段草稿：spaceId → {spaceRole, projectRole} */
const spaceDraft = ref<Record<string, { spaceRole: string; projectRole: string }>>({})

watch(access, (a) => {
  if (!a) return
  const next: Record<string, { spaceRole: string; projectRole: string }> = {}
  for (const s of a.spaces)
    next[s.workspaceId] = { spaceRole: s.spaceRole ?? '', projectRole: s.inheritProjectRole ?? '' }
  spaceDraft.value = next
})

async function saveSpaceRoles(workspaceId: string): Promise<void> {
  const draft = spaceDraft.value[workspaceId]
  if (!draft) return
  try {
    await management.changeRole(workspaceId, props.user.userId, {
      spaceRole: draft.spaceRole || null,
      projectRole: draft.projectRole || null,
    })
    ui.toast('空间角色已调整，对方需要重新登录后生效')
    changed()
  } catch (err) {
    fail(err)
    void loadAccess(true)
  }
}

/* ---------------- 项目专属角色 ---------------- */

const EXP_DAYS = [
  { value: '', label: '永久' },
  { value: '7', label: '7 天' },
  { value: '30', label: '30 天' },
  { value: '90', label: '90 天' },
]

function expIso(days: string): string | null {
  if (!days) return null
  const d = new Date(Date.now() + Number(days) * 86400000)
  return d.toISOString()
}

/** 每个已授权项目的角色选项（空间共用 + 本项目专属），由 workspaceId + projectId 组合缓存 */
const projectRoleOptions = ref<Record<string, RoleOption[]>>({})
async function roleOptionsFor(workspaceId: string, projectId: string): Promise<RoleOption[]> {
  const key = workspaceId + '|' + projectId
  if (projectRoleOptions.value[key]) return projectRoleOptions.value[key]!
  try {
    const roles = await management.roles(workspaceId, 'PROJECT', projectId)
    const opts = roles.map((r) => ({ code: r.code, label: r.displayName }))
    projectRoleOptions.value = { ...projectRoleOptions.value, [key]: opts }
    return opts
  } catch {
    return []
  }
}

async function changeProjectRole(
  projectId: string,
  workspaceId: string,
  roleCode: string,
  expiresAt: string | null,
): Promise<void> {
  try {
    await teamApi.updateMember(projectId, props.user.userId, {
      roleCode,
      expiresAt: expiresAt ?? null,
    })
    ui.toast('项目专属角色已调整，对方需要重新登录后生效')
    changed()
  } catch (err) {
    fail(err)
  }
}

function removeProjectRole(projectId: string, name: string): void {
  ui.openModal({
    title: '移除项目专属角色',
    component: ConfirmDialog,
    props: {
      message: `确认移除 ${props.user.displayName} 在「${name}」的项目专属角色？`,
      details: ['从空间继承的项目角色不受影响。', '操作会写入审计日志。'],
      confirmText: '移除',
      danger: true,
      onConfirm: () => {
        teamApi
          .removeMember(projectId, props.user.userId)
          .then(() => {
            ui.toast('已移除项目专属角色')
            changed()
          })
          .catch(fail)
      },
    },
  })
}

/** 添加表单：空间 → 项目 → 角色 → 有效期 */
const grantSpaceId = ref('')
const grantProjectId = ref('')
const grantRole = ref('')
const grantExp = ref('')
const grantBusy = ref(false)
const grantError = ref('')

const grantProjects = computed(() => projectsMap.value[grantSpaceId.value] ?? [])
const grantRoleOptions = ref<RoleOption[]>([])

watch([grantSpaceId, grantProjectId], async ([spaceId, projectId]) => {
  grantRole.value = ''
  grantRoleOptions.value = projectId ? await roleOptionsFor(spaceId, projectId) : []
  if (!grantRole.value) grantRole.value = grantRoleOptions.value[0]?.code ?? ''
})

async function submitGrant(): Promise<void> {
  grantError.value = ''
  if (!grantSpaceId.value || !grantProjectId.value || !grantRole.value) {
    grantError.value = '请选择空间、项目和角色'
    return
  }
  grantBusy.value = true
  try {
    await teamApi.grantMember(grantProjectId.value, {
      username: props.user.username,
      roleCode: grantRole.value,
      expiresAt: expIso(grantExp.value),
    })
    ui.toast('已授予项目专属角色')
    grantSpaceId.value = ''
    grantProjectId.value = ''
    grantRole.value = ''
    grantExp.value = ''
    changed()
  } catch (err) {
    grantError.value = admin.errorInfo(err).message
  } finally {
    grantBusy.value = false
  }
}

/* ---------------- 快捷操作 ---------------- */

function openEdit(): void {
  ui.openModal({ title: '编辑资料', component: UserEditDialog, props: { user: props.user } })
}

async function resetPassword(): Promise<void> {
  try {
    const password = await admin.resetPassword(props.user.userId)
    changed()
    ui.openModal({
      title: '临时密码',
      component: TempPasswordDialog,
      props: { password, username: props.user.username },
    })
  } catch (err) {
    fail(err)
  }
}

function revokeSessions(): void {
  admin
    .revokeSessions(props.user.userId)
    .then(() => ui.toast('会话已全部下线'))
    .catch(fail)
}

function toggleState(): void {
  const disable = props.user.state === 'ACTIVE'
  ui.openModal({
    title: (disable ? '停用 ' : '启用 ') + props.user.displayName,
    component: ConfirmDialog,
    props: {
      message: props.user.username,
      details: disable
        ? ['立即无法登录，已登录的会话全部下线。', '所属空间与角色保留，恢复后权限不变。']
        : ['恢复登录。之前的空间角色与项目角色继续有效。'],
      confirmText: disable ? '停用账号' : '启用账号',
      danger: disable,
      onConfirm: () => {
        admin
          .setUserState(props.user.userId, disable ? 'DISABLED' : 'ACTIVE')
          .then(() => {
            changed()
            ui.toast(disable ? '账号已停用' : '账号已启用')
          })
          .catch(fail)
      },
    },
  })
}

/* ---------------- 权限检查 ---------------- */

const checkProjectId = ref('')
const checkResult = ref<AccessCheckResponse | null>(null)
const checkLoading = ref(false)
const checkError = ref('')

const checkProjects = computed(() => {
  const out: { id: string; name: string; space: string }[] = []
  for (const s of access.value?.spaces ?? []) {
    for (const p of projectsMap.value[s.workspaceId] ?? [])
      out.push({ id: p.projectId, name: p.displayName, space: s.name })
  }
  return out
})

/** 权限检查的项目下拉按空间分组 */
const checkGroups = computed(() => {
  const map = new Map<string, { id: string; name: string }[]>()
  for (const p of checkProjects.value) {
    const list = map.get(p.space) ?? []
    list.push({ id: p.id, name: p.name })
    map.set(p.space, list)
  }
  return [...map.entries()].map(([space, items]) => ({ space, items }))
})

async function runCheck(): Promise<void> {
  if (!checkProjectId.value) return
  checkLoading.value = true
  checkError.value = ''
  checkResult.value = null
  try {
    checkResult.value = await admin.accessCheck(props.user.userId, checkProjectId.value)
  } catch (err) {
    checkError.value = admin.errorInfo(err).message
  } finally {
    checkLoading.value = false
  }
}

watch(checkProjectId, () => void runCheck())

const checkProjectGroups = computed(() => {
  const items = checkResult.value?.project.items ?? []
  const groups = new Map<string, typeof items>()
  for (const item of items) {
    const list = groups.get(item.group) ?? []
    list.push(item)
    groups.set(item.group, list)
  }
  return [...groups.entries()].map(([group, items]) => ({ group, items }))
})

/** 已授予数量（权限检查小结用，样式同 24 号样稿的「拥有 X / Y 项」）。 */
function allowCount(items: Array<{ allow: boolean }>): number {
  return items.filter((i) => i.allow).length
}

/** 来源小结：把各项的来源去重后拼成「，来源：…」，与样稿一致。 */
function sourceSummary(items: Array<{ allow: boolean; sources: Array<{ scope: string; roleLabel: string }> }>): string {
  const seen: string[] = []
  for (const item of items) {
    for (const s of item.allow ? item.sources : []) {
      const text = sourceText(s)
      if (!seen.includes(text)) seen.push(text)
    }
  }
  return seen.length ? '，来源：' + seen.join('、') + '。' : '。'
}

function projectSourceText(items: Array<{ allow: boolean; sources: Array<{ scope: string; roleLabel: string }> }>): string {
  return sourceSummary(items)
}

function spaceSourceText(items: Array<{ allow: boolean; sources: Array<{ scope: string; roleLabel: string }> }>): string {
  return sourceSummary(items)
}

function sourceText(s: { scope: string; roleLabel: string }): string {
  if (s.scope === 'inherit') return '继承自空间 · ' + s.roleLabel
  if (s.scope === 'project') return '项目专属 · ' + s.roleLabel
  return '空间角色 · ' + s.roleLabel
}

function fmtDate(iso: string | null): string {
  if (!iso) return '永久'
  const d = new Date(iso)
  return Number.isFinite(d.getTime()) ? d.toLocaleDateString() : iso
}
</script>

<template>
  <div class="drawerLayer">
    <div class="backdrop" @click="emit('close')"></div>
    <aside class="drawer" role="dialog" aria-label="用户详情">
      <div class="dHead">
        <span class="av">{{ user.displayName.slice(0, 1).toUpperCase() }}</span>
        <div class="grow">
          <div class="row wrap">
            <h2>{{ user.displayName }}</h2>
            <span class="pill" :class="{ off: user.state !== 'ACTIVE', warn: user.state === 'ACTIVE' && user.mustChangePassword }">
              <i></i>{{ user.state !== 'ACTIVE' ? '已停用' : user.mustChangePassword ? '待改密' : '正常' }}
            </span>
            <span v-if="user.instanceAdmin" class="badge">平台管理员</span>
            <span v-if="self" class="tag">本人</span>
          </div>
          <div class="sub">{{ user.username }}</div>
        </div>
        <button class="icon" aria-label="关闭" @click="emit('close')"><AppIcon name="x" :size="16" /></button>
      </div>

      <div class="dActions">
        <button class="btn small" @click="openEdit">编辑资料</button>
        <button class="btn small" :disabled="admin.mutationBusy" @click="resetPassword">重置密码</button>
        <button class="btn small" :disabled="admin.mutationBusy" @click="revokeSessions">强制下线</button>
        <button
          v-if="user.instanceAdmin"
          class="btn small"
          :disabled="self || adminCount <= 1"
          :title="self ? '不能取消自己的平台管理员身份' : adminCount <= 1 ? '最后一个启用的平台管理员不能被取消' : ''"
          @click="confirmInstanceAdmin(false)"
        >
          取消平台管理员
        </button>
        <button v-else class="btn small" :disabled="self" @click="confirmInstanceAdmin(true)">设为平台管理员</button>
        <button
          class="btn small"
          :class="{ dangerText: user.state === 'ACTIVE' }"
          :disabled="self || admin.mutationBusy"
          @click="toggleState"
        >
          {{ user.state === 'ACTIVE' ? '停用账号' : '启用账号' }}
        </button>
      </div>

      <div class="dBody">
        <div v-if="loadError" class="notice">{{ loadError }}</div>
        <div v-else-if="!access" class="sub">正在读取访问概览…</div>
        <template v-else>
          <!-- 三层角色 -->
          <div class="sec">
            <h3>三层角色</h3>
            <div class="tiers">
              <span class="tierLabel">平台</span>
              <span class="row wrap">
                <select
                  v-if="!self"
                  class="field tierSelect"
                  :value="access.instanceAdmin ? 'ia' : ''"
                  aria-label="平台角色"
                  :disabled="admin.mutationBusy || (access.instanceAdmin && adminCount <= 1)"
                  @change="confirmInstanceAdmin(($event.target as HTMLSelectElement).value === 'ia')"
                >
                  <option value="">无</option>
                  <option value="ia">平台管理员</option>
                </select>
                <template v-else>
                  <span v-if="access.instanceAdmin" class="badge">平台管理员</span>
                  <span v-else class="sub">无</span>
                  <span class="tag" title="不能改变自己的平台管理员身份">本人</span>
                </template>
                <span v-if="access.instanceAdmin && !self && adminCount <= 1" class="tag exp">最后一个</span>
              </span>
              <span class="tierLabel">空间</span>
              <span class="row wrap">
                <template v-if="access.spaces.length">
                  <span v-for="s in access.spaces" :key="s.workspaceId" class="tag">
                    {{ s.name }} · {{ s.spaceRole ? s.spaceRoleLabel : '空间成员' }}
                  </span>
                </template>
                <span v-else class="sub">未加入空间</span>
              </span>
              <span class="tierLabel">项目</span>
              <span class="row wrap">
                <template v-if="access.projectRoles.length">
                  <span v-for="p in access.projectRoles" :key="p.projectId" class="tag sp">
                    {{ p.name }} · {{ p.roleLabel }}（项目专属）
                  </span>
                </template>
                <span v-else class="sub">没有项目专属角色</span>
              </span>
            </div>
          </div>

          <!-- 账号信息 -->
          <div class="sec">
            <h3>账号信息</h3>
            <div class="kv">
              <span>登录名</span><b>{{ user.username }}</b>
              <span>联系邮箱</span><b>{{ user.contactEmail || '未填写' }}</b>
              <span>最近登录</span><b>{{ user.lastLoginAt ? new Date(user.lastLoginAt).toLocaleString() : '从未' }}</b>
              <span>下次登录</span>
              <b>
                <template v-if="user.state !== 'ACTIVE'"><span class="dangerText">无法登录（已停用）</span></template>
                <template v-else-if="user.mustChangePassword"><span class="warnText">须先修改临时密码</span></template>
                <template v-else>正常</template>
              </b>
            </div>
          </div>

          <!-- 空间角色 -->
          <div class="sec">
            <h3>空间角色</h3>
            <template v-if="access.spaces.length">
              <div v-for="s in access.spaces" :key="s.workspaceId" class="accRow">
                <div class="grow">
                  <b>{{ s.name }}</b>
                  <div class="sub">{{ s.slug }}</div>
                </div>
                <template v-if="!self">
                  <label class="cellField"
                    >空间角色
                    <select v-model="spaceDraft[s.workspaceId]!.spaceRole" aria-label="空间角色" @change="saveSpaceRoles(s.workspaceId)">
                      <option value="">普通成员</option>
                      <option v-for="o in roleMap[s.workspaceId]?.space ?? []" :key="o.code" :value="o.code">{{ o.label }}</option>
                    </select>
                  </label>
                  <label class="cellField"
                    >空间内项目角色
                    <select
                      v-model="spaceDraft[s.workspaceId]!.projectRole"
                      aria-label="空间内项目角色"
                      @change="saveSpaceRoles(s.workspaceId)"
                    >
                      <option value="">不授予</option>
                      <option v-for="o in roleMap[s.workspaceId]?.project ?? []" :key="o.code" :value="o.code">{{ o.label }}</option>
                    </select>
                  </label>
                </template>
                <template v-else>
                  <span class="tag">{{ s.spaceRole ? s.spaceRoleLabel : '空间成员' }}</span>
                  <span v-if="s.inheritProjectRole" class="tag">项目角色 {{ s.inheritProjectRoleLabel }}</span>
                  <span v-else class="sub">不授予</span>
                  <span class="tag" title="不能修改自己的空间角色">本人</span>
                </template>
              </div>
            </template>
            <p v-else class="sub">尚未加入任何空间。成为空间成员之后，才能被授予项目角色。</p>
          </div>

          <!-- 项目专属角色 -->
          <div class="sec">
            <h3>项目专属角色</h3>
            <template v-if="access.projectRoles.length">
              <div v-for="p in access.projectRoles" :key="p.projectId" class="accRow">
                <AppIcon name="workflow" :size="14" />
                <div class="grow">
                  <b>{{ p.name }}</b>
                  <div class="sub">有效期至 {{ fmtDate(p.expiresAt) }}</div>
                </div>
                <template v-if="!self">
                  <select
                    class="field tierSelect"
                    :value="p.role"
                    :aria-label="'项目角色 · ' + p.name"
                    :disabled="admin.mutationBusy"
                    @change="changeProjectRole(p.projectId, p.workspaceId, ($event.target as HTMLSelectElement).value, p.expiresAt)"
                  >
                    <option v-if="!(projectRoleOptions[p.workspaceId + '|' + p.projectId] ?? []).some((o) => o.code === p.role)" :value="p.role">
                      {{ p.roleLabel }}
                    </option>
                    <option v-for="o in projectRoleOptions[p.workspaceId + '|' + p.projectId] ?? []" :key="o.code" :value="o.code">
                      {{ o.label }}
                    </option>
                  </select>
                  <button class="icon" :aria-label="'移除 · ' + p.name" @click="removeProjectRole(p.projectId, p.name)">
                    <AppIcon name="x" :size="14" />
                  </button>
                </template>
                <span v-else class="tag">{{ p.roleLabel }}</span>
              </div>
            </template>
            <p v-else class="sub">没有项目专属角色。项目权限全部来自空间内项目角色的继承。</p>

            <details v-if="!self" class="grantForm">
              <summary class="link">添加项目专属角色</summary>
              <div class="grantFields">
                <label
                  >空间
                  <select v-model="grantSpaceId">
                    <option value="">请选择</option>
                    <option v-for="s in access.spaces" :key="s.workspaceId" :value="s.workspaceId">{{ s.name }}</option>
                  </select>
                </label>
                <label
                  >项目
                  <select v-model="grantProjectId">
                    <option value="">请选择</option>
                    <option v-for="p in grantProjects" :key="p.projectId" :value="p.projectId">{{ p.displayName }}</option>
                  </select>
                </label>
                <label
                  >角色
                  <select v-model="grantRole">
                    <option value="">请选择</option>
                    <option v-for="o in grantRoleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
                  </select>
                </label>
                <label
                  >有效期
                  <select v-model="grantExp">
                    <option v-for="d in EXP_DAYS" :key="d.value" :value="d.value">{{ d.label }}</option>
                  </select>
                </label>
                <button class="btn small primary" :disabled="grantBusy" @click="submitGrant">添加</button>
              </div>
              <p v-if="grantError" class="dangerText">{{ grantError }}</p>
            </details>
          </div>

          <!-- 权限检查 -->
          <div class="sec">
            <h3>权限检查</h3>
            <p class="sub">选一个项目，看这个账号在空间、项目里分别能做什么，权限从哪来。</p>
            <template v-if="checkProjects.length">
              <select v-model="checkProjectId" class="field checkSelect" aria-label="权限检查项目">
                <option value="">选择项目</option>
                <optgroup v-for="(group, i) in checkGroups" :key="i" :label="group.space">
                  <option v-for="p in group.items" :key="p.id" :value="p.id">{{ p.name }}</option>
                </optgroup>
              </select>
              <div v-if="checkLoading" class="sub">正在检查…</div>
              <template v-else-if="checkResult">
                <div class="chkHead"><span class="lv lv-platform">平台</span>平台权限</div>
                <div class="row wrap">
                  <span v-if="checkResult.instanceAdmin" class="chk allow">全部平台权限（平台管理员）</span>
                  <span v-else class="chk deny">无平台角色</span>
                </div>
                <div class="chkHead"><span class="lv lv-space">空间</span>空间权限</div>
                <p v-if="checkResult.space.note" class="sub">{{ checkResult.space.note }}</p>
                <template v-else>
                  <p class="sub">
                    拥有 <b>{{ allowCount(checkResult.space.items) }}</b> / {{ checkResult.space.items.length }} 项{{ spaceSourceText(checkResult.space.items) }}
                  </p>
                  <div class="row wrap">
                    <span
                      v-for="item in checkResult.space.items"
                      :key="item.code"
                      class="chk"
                      :class="item.allow ? 'allow' : 'deny'"
                      :title="item.allow ? item.sources.map(sourceText).join('、') : '未授予'"
                    >
                      {{ item.label }}
                    </span>
                  </div>
                </template>
                <div class="chkHead"><span class="lv lv-project">项目</span>项目权限</div>
                <p v-if="checkResult.project.note" class="sub">{{ checkResult.project.note }}</p>
                <template v-else>
                  <p class="sub">
                    拥有 <b>{{ allowCount(checkResult.project.items) }}</b> / {{ checkResult.project.items.length }} 项{{ projectSourceText(checkResult.project.items) }}
                  </p>
                  <div v-for="g in checkProjectGroups" :key="g.group" class="chkGroup">
                    <span class="chkG">{{ g.group }}</span>
                    <span class="chkItems">
                      <span
                        v-for="item in g.items"
                        :key="item.code"
                        class="chk"
                        :class="item.allow ? 'allow' : 'deny'"
                        :title="item.allow ? item.sources.map(sourceText).join('、') : '未授予'"
                      >
                        {{ item.label }}
                      </span>
                    </span>
                  </div>
                </template>
                <p class="sub" style="margin-top: 8px">只看权限，不包含项目内容。平台管理员身份不会带来项目内容的读取权。</p>
              </template>
            </template>
            <div v-else class="notice">该账号还没有加入任何空间，暂时没有可检查的项目。</div>
          </div>
        </template>
      </div>
    </aside>
  </div>
</template>

<script lang="ts">
export default { name: 'UserDrawer' }
</script>

<style scoped lang="less">
.drawerLayer {
  position: fixed;
  inset: 0;
  z-index: 40;
}
.backdrop {
  position: absolute;
  inset: 0;
  background: #0f172959;
}
.drawer {
  position: absolute;
  top: 0;
  right: 0;
  bottom: 0;
  width: min(580px, 94vw);
  background: var(--bg);
  border-left: 1px solid var(--line);
  box-shadow: -16px 0 48px #17265326;
  display: flex;
  flex-direction: column;
}
.dHead {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 16px 18px 13px;
  border-bottom: 1px solid var(--line);
}
.dHead h2 {
  font-size: 17px;
}
.av {
  width: 46px;
  height: 46px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  color: #fff;
  font-weight: 600;
  font-size: 17px;
  background: linear-gradient(135deg, #8fb0ff, #3058d9);
  flex: none;
}
.grow {
  flex: 1;
  min-width: 0;
}
.row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.row.wrap {
  flex-wrap: wrap;
}
.dActions {
  display: flex;
  gap: 8px;
  padding: 10px 18px;
  border-bottom: 1px solid var(--line);
  flex-wrap: wrap;
}
.dBody {
  overflow: auto;
  padding: 0 18px 28px;
  flex: 1;
}
.sec {
  padding: 14px 0;
  border-bottom: 1px solid var(--line);
}
.sec:last-child {
  border-bottom: 0;
}
.sec > h3 {
  margin-bottom: 9px;
  font-size: 14px;
}
.tiers {
  display: grid;
  grid-template-columns: 40px minmax(0, 1fr);
  gap: 8px 10px;
  align-items: start;
}
.tierLabel {
  color: var(--muted);
  font-size: 12.5px;
  padding-top: 6px;
}
.tierSelect {
  width: auto;
  min-width: 128px;
  height: 30px;
  font-size: 12.5px;
  padding: 4px 8px;
}
.kv {
  display: grid;
  grid-template-columns: 96px minmax(0, 1fr);
  gap: 7px 14px;
  font-size: 13.5px;
}
.kv > span {
  color: var(--muted);
}
.accRow {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
  flex-wrap: wrap;
}
.cellField {
  display: grid;
  gap: 3px;
  font-size: 12px;
  color: var(--muted);
}
.cellField select {
  height: 30px;
  min-width: 126px;
  padding: 4px 8px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.grantForm summary {
  cursor: pointer;
  margin-top: 6px;
}
.grantFields {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  margin-top: 10px;
  align-items: end;
}
.grantFields label {
  display: grid;
  gap: 4px;
  font-size: 12.5px;
  color: var(--muted);
}
.grantFields select {
  height: 32px;
  padding: 4px 8px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.checkSelect {
  max-width: 260px;
  margin: 8px 0;
}
.chkHead {
  display: flex;
  align-items: center;
  gap: 7px;
  font-weight: 600;
  margin: 12px 0 6px;
}
.chk {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12.5px;
  padding: 2px 9px;
  border-radius: 6px;
  line-height: 1.5;
}
.chk.allow {
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 12%, transparent);
}
.chk.deny {
  color: var(--muted);
  background: var(--hover);
  text-decoration: line-through;
}
.chkGroup {
  display: flex;
  gap: 10px;
  padding: 8px 0;
  border-bottom: 1px dashed var(--line);
}
.chkG {
  width: 78px;
  flex: none;
  font-size: 12.5px;
  color: var(--muted);
  padding-top: 3px;
}
.chkItems {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  flex: 1;
}
.lv {
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
}
.lv-platform {
  color: #8341c6;
  background: #8341c616;
}
.lv-space {
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 12%, transparent);
}
.lv-project {
  color: #0f8a63;
  background: #0f8a6316;
}
.tag.exp {
  color: #b26a05;
  background: #b26a0514;
}
.tag.sp {
  color: #0f8a63;
  background: #0f8a6316;
}
.pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
}
.pill i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #0f8a63;
}
.pill.off i {
  background: var(--muted);
}
.pill.warn i {
  background: #e0a030;
}
.dangerText {
  color: var(--danger, #ce4040);
}
.warnText {
  color: #b66309;
}
.badge {
  color: #b26a05;
  background: #b26a0516;
}
</style>
