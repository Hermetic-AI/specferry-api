<script setup lang="ts">
/**
 * 角色与权限（三层页签）：平台 / 空间 / 项目各一张「本层权限 × 本层角色」矩阵。
 * - 平台：只有内置「平台管理员」（只读），下方是持有者名单与「授予」入口。
 * - 空间：选空间；项目：带「空间共用 / 某项目」范围下拉。
 * - 内置角色只读，自定义角色可勾选保存、删除（有成员使用时服务端 409 拒绝）。
 * 权限行显示中文名 + 分组；编码不上屏。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import RoleMatrixEditable from './RoleMatrixEditable.vue'
import RoleFormModal from './RoleFormModal.vue'
import GrantAdminModal from './GrantAdminModal.vue'
import { adminApi, type AdminUser, type Perm } from '@/api/admin'
import {
  management,
  type ManagedProject,
  type ManagedSpace,
  type WorkspaceRole,
} from '@/api/management'
import { platformErrorInfo } from '@/stores/platform'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const props = defineProps<{ tab: 'platform' | 'space' | 'project' }>()
const emit = defineEmits<{
  'update:tab': [tab: 'platform' | 'space' | 'project']
  'open-user': [userId: string]
}>()

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const TABS = [
  { key: 'platform', label: '平台角色' },
  { key: 'space', label: '空间角色' },
  { key: 'project', label: '项目角色' },
] as const

/* ---------------- 数据 ---------------- */

const spaces = ref<ManagedSpace[]>([])
const spaceId = ref('')
const projects = ref<ManagedProject[]>([])
const scope = ref('shared') // 'shared' | projectId

const roles = ref<WorkspaceRole[]>([])
const rolesLoading = ref(false)
const rolesError = ref('')
const busy = ref(false)

/** 平台角色持有者 */
const holders = ref<AdminUser[]>([])
const holdersLoading = ref(false)

const perms = computed<Perm[]>(() => {
  const p = admin.permissions
  if (!p) return []
  if (props.tab === 'platform') return p.platform
  if (props.tab === 'space') return p.space
  return p.project
})

function spaceName(s: ManagedSpace): string {
  return s.displayName === 'default' ? '默认空间' : s.displayName
}

async function loadSpaces(): Promise<void> {
  try {
    spaces.value = (await management.list()).filter((s) => s.state === 'ACTIVE')
    if (!spaces.value.some((s) => s.workspaceId === spaceId.value))
      spaceId.value = spaces.value[0]?.workspaceId ?? ''
  } catch (err) {
    rolesError.value = platformErrorInfo(err).message
  }
}

watch(spaceId, async (id) => {
  projects.value = []
  scope.value = 'shared'
  if (!id) return
  try {
    projects.value = await management.projects(id)
  } catch (err) {
    rolesError.value = platformErrorInfo(err).message
  }
})

async function loadRoles(): Promise<void> {
  if (props.tab === 'platform') {
    await loadHolders()
    return
  }
  if (!spaceId.value) {
    roles.value = []
    return
  }
  rolesLoading.value = true
  rolesError.value = ''
  try {
    roles.value =
      props.tab === 'space'
        ? await management.roles(spaceId.value, 'SPACE')
        : await management.roles(
            spaceId.value,
            'PROJECT',
            scope.value === 'shared' ? undefined : scope.value,
          )
  } catch (err) {
    roles.value = []
    rolesError.value = platformErrorInfo(err).message
  } finally {
    rolesLoading.value = false
  }
}

async function loadHolders(): Promise<void> {
  holdersLoading.value = true
  try {
    const res = await adminApi.listUsers({ instanceAdmin: true, size: 100 })
    holders.value = res.users
  } catch (err) {
    holders.value = []
    rolesError.value = platformErrorInfo(err).message
  } finally {
    holdersLoading.value = false
  }
}

/** 平台层：内置平台管理员角色列（全量持有本层权限，只读） */
const platformRole = computed<WorkspaceRole[]>(() => [
  {
    id: 'platform_admin',
    code: 'platform_admin',
    displayName: '平台管理员',
    description: '管理整个平台：账号、安全设置、全部审计和所有空间。不包含项目内容的读取权。',
    builtin: true,
    kind: 'PLATFORM',
    projectId: null,
    actions: perms.value.map((p) => p.code),
    usage: admin.overview?.instanceAdmins ?? holders.value.length,
  },
])

watch(
  () => [props.tab, spaceId.value, scope.value] as const,
  () => void loadRoles(),
  { immediate: false },
)

onMounted(() => {
  if (!admin.permissions) void admin.loadPermissions()
  void loadSpaces()
  if (props.tab === 'platform') void loadRoles()
})

/* ---------------- 写操作 ---------------- */

function fail(err: unknown): void {
  ui.toast(platformErrorInfo(err).message)
  void loadRoles()
}

function saveRole(roleId: string, actions: string[]): void {
  if (!spaceId.value) return
  busy.value = true
  management
    .updateRole(spaceId.value, roleId, { actions })
    .then(() => {
      ui.toast('角色权限已保存，使用这个角色的成员需要重新登录')
      void loadRoles()
    })
    .catch(fail)
    .finally(() => {
      busy.value = false
    })
}

function confirmDelete(role: WorkspaceRole): void {
  ui.openModal({
    title: '删除角色「' + role.displayName + '」',
    component: ConfirmDialog,
    props: {
      message:
        role.usage > 0
          ? `有 ${role.usage} 个成员正在使用这个角色，请先在成员管理里调整后再删除。`
          : '删除后无法恢复。',
      confirmText: '删除角色',
      danger: true,
      onConfirm: () => {
        if (!spaceId.value) return
        busy.value = true
        management
          .deleteRole(spaceId.value, role.id)
          .then(() => {
            ui.toast('角色已删除')
            void loadRoles()
          })
          .catch((err) => {
            const info = platformErrorInfo(err)
            ui.toast(info.status === 409 ? '有成员在使用这个角色，暂不能删除' : info.message)
          })
          .finally(() => {
            busy.value = false
          })
      },
    },
  })
}

function openCreate(): void {
  if (!spaceId.value) return
  ui.openModal({
    title: props.tab === 'space' ? '新建空间角色' : '新建项目角色',
    component: RoleFormModal,
    props: {
      workspaceId: spaceId.value,
      kind: props.tab === 'space' ? 'SPACE' : 'PROJECT',
      projectId: props.tab === 'project' && scope.value !== 'shared' ? scope.value : null,
      scopeName:
        props.tab === 'space'
          ? '属于「' + spaceName(spaces.value.find((s) => s.workspaceId === spaceId.value)!) + '」'
          : scope.value === 'shared'
            ? '空间内全部项目共用'
            : '只属于「' + (projects.value.find((p) => p.projectId === scope.value)?.displayName ?? '') + '」',
    },
  })
}

function openGrant(): void {
  ui.openModal({ title: '授予平台管理员', component: GrantAdminModal })
}

function confirmRevoke(u: AdminUser): void {
  if (u.userId === platform.user?.userId) return
  ui.openModal({
    title: `取消 ${u.displayName} 的平台管理员`,
    component: ConfirmDialog,
    props: {
      message: u.username,
      details: ['对方将不能再管理账号、空间与审计。', '对方需要重新登录。'],
      confirmText: '取消平台管理员',
      danger: true,
      onConfirm: () => {
        admin
          .setInstanceAdmin(u.userId, false)
          .then(() => {
            ui.toast('已取消平台管理员')
            void loadHolders()
            void admin.loadOverview(true)
          })
          .catch(fail)
      },
    },
  })
}

const scopeOptions = computed(() => [
  { value: 'shared', label: '空间内全部项目共用' },
  ...projects.value.map((p) => ({ value: p.projectId, label: `仅 ${p.displayName}` })),
])
</script>

<template>
  <div>
    <div class="roleBar">
      <div class="seg" role="tablist" aria-label="角色层级">
        <button
          v-for="t in TABS"
          :key="t.key"
          :class="{ on: tab === t.key }"
          role="tab"
          :aria-selected="tab === t.key"
          @click="emit('update:tab', t.key)"
        >
          {{ t.label }}
        </button>
      </div>
      <template v-if="tab !== 'platform'">
        <label
          >空间
          <select v-model="spaceId" class="field" aria-label="角色空间">
            <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">{{ spaceName(s) }}</option>
          </select>
        </label>
        <label v-if="tab === 'project'"
          >范围
          <select v-model="scope" class="field" aria-label="项目角色范围">
            <option v-for="o in scopeOptions" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </label>
        <button class="btn small" :disabled="!spaceId" data-testid="create-role" @click="openCreate">
          <AppIcon name="plus" :size="13" />新建角色
        </button>
      </template>
    </div>

    <div v-if="admin.permissionsLoading" class="sub" role="status">正在读取权限清单…</div>
    <div v-else-if="admin.permissionsError" class="notice">{{ admin.permissionsError.message }}</div>
    <div v-else-if="rolesLoading" class="sub" role="status">正在读取角色清单…</div>
    <div v-else-if="rolesError" class="notice" role="alert">{{ rolesError }}</div>
    <template v-else>
      <!-- 平台层 -->
      <template v-if="tab === 'platform'">
        <div class="panel">
          <div class="spread">
            <div class="row">
              <h2>平台管理员</h2>
              <span class="lv">平台</span>
              <span class="tag">内置 · 只读</span>
            </div>
            <span class="sub">{{ perms.length }} 项权限 · {{ admin.overview?.instanceAdmins ?? holders.length }} 人使用</span>
          </div>
          <p class="sub measured" style="margin-top: 4px">
            平台角色目前只有内置的「平台管理员」，权限清单固定。它管账号和空间，不包含任何项目内容的读取权。
          </p>
        </div>
        <RoleMatrixEditable :perms="perms" :roles="platformRole" class="mt" />
        <div class="panel">
          <div class="spread">
            <h3>拥有平台管理员角色的人</h3>
            <button class="btn small primary" data-testid="grant-admin" @click="openGrant">授予平台管理员</button>
          </div>
          <p class="sub" style="margin: 2px 0 6px">
            从已有的账号里选一个人。也可以在「用户」列表的「平台角色」一列直接选择，或者在用户抽屉里调整。
          </p>
          <div v-if="holdersLoading" class="sub">正在读取名单…</div>
          <template v-else>
            <div v-for="u in holders" :key="u.userId" class="accRow">
              <span class="av">{{ u.displayName.slice(0, 1).toUpperCase() }}</span>
              <div class="grow">
                <b>{{ u.displayName }}</b>
                <span class="sub"> {{ u.username }}</span>
              </div>
              <span v-if="u.userId === platform.user?.userId" class="tag">本人</span>
              <span v-else-if="u.state === 'ACTIVE'" class="pill"><i></i>正常</span>
              <span v-else class="pill off"><i></i>已停用</span>
              <button class="link" @click="emit('open-user', u.userId)">查看</button>
              <button
                v-if="u.userId !== platform.user?.userId"
                class="link dangerText"
                @click="confirmRevoke(u)"
              >
                取消
              </button>
            </div>
            <div v-if="!holders.length" class="sub">暂无平台管理员。</div>
          </template>
        </div>
      </template>

      <!-- 空间 / 项目层 -->
      <template v-else>
        <div v-if="!spaceId" class="notice">暂无可用空间。</div>
        <template v-else>
          <div
            v-if="tab === 'space'"
            class="noteBar"
          >
            空间角色只管空间自身：成员、角色、设置和新建项目。它不包含项目里的操作，项目里能做什么由项目角色决定。
          </div>
          <div v-else class="noteBar">
            {{
              scope === 'shared'
                ? '「空间共用」的角色来自空间，所有项目都能用；项目也可以有自己的专属角色，只有这个项目能用。'
                : '「空间共用」的角色来自空间，所有项目都能用；本项目专属的角色只有这个项目能用。'
            }}
          </div>
          <RoleMatrixEditable
            :perms="perms"
            :roles="roles"
            :busy="busy"
            class="mt"
            @save="saveRole"
            @delete="confirmDelete"
          />
        </template>
      </template>
    </template>
  </div>
</template>

<script lang="ts">
export default { name: 'RolePanel' }
</script>

<style scoped lang="less">
.roleBar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.seg {
  display: inline-flex;
  background: var(--hover);
  border-radius: 8px;
  padding: 3px;
  gap: 2px;
}
.seg button {
  height: 28px;
  padding: 0 12px;
  border-radius: 6px;
  font-size: 13px;
  color: var(--muted);
}
.seg button.on {
  background: var(--bg);
  color: var(--ink);
  font-weight: 600;
}
.roleBar label {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--muted);
}
.roleBar select {
  min-width: 160px;
  height: 32px;
  padding: 4px 8px;
}
.panel,
.mt {
  margin-top: 14px;
}
.panel {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px 16px;
  background: var(--bg);
}
.panel h2,
.panel h3 {
  font-size: 15px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.spread {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.lv {
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
  color: #8341c6;
  background: #8341c616;
}
.accRow {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
}
.av {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  color: #fff;
  font-weight: 600;
  font-size: 11px;
  background: linear-gradient(135deg, #8fb0ff, #3058d9);
  flex: none;
}
.grow {
  flex: 1;
  min-width: 0;
}
.pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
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
.noteBar {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 10px 14px;
  background: var(--soft, var(--hover));
  color: var(--muted);
  font-size: 13px;
  margin-top: 14px;
}
.dangerText {
  color: var(--danger, #ce4040);
}
.measured {
  max-width: 64ch;
  line-height: 1.6;
}
</style>
