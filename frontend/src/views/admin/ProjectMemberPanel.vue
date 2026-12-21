<script setup lang="ts">
/**
 * 项目与成员（用户与权限 › 项目层）：选空间 + 项目 → 项目专属角色 + 有效期。
 * 复用共享的 ProjectMembersTable（与「团队与权限」页同一份组件），
 * 外层只做选择器与数据获取；角色 label 来自角色清单接口，编码不上屏。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import ProjectMembersTable from '@/components/domain/members/ProjectMembersTable.vue'
import ProjectMemberFormModal from './ProjectMemberFormModal.vue'
import { teamApi, isEndpointUnavailable, type ProjectMemberView } from '@/api/team'
import { management, type ManagedProject, type ManagedSpace } from '@/api/management'
import { platformErrorInfo, type PlatformErrorInfo } from '@/stores/platform'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import type { RoleOption } from '@/components/domain/members/memberView'

const platform = usePlatform()
const ui = useUi()

const spaces = ref<ManagedSpace[]>([])
const spaceId = ref('')
const projects = ref<ManagedProject[]>([])
const projectId = ref('')

const members = ref<ProjectMemberView[]>([])
const loading = ref(false)
const unsupported = ref(false)
const error = ref<PlatformErrorInfo | null>(null)
const query = ref('')
const busy = ref(false)

const roleOptions = ref<RoleOption[]>([])
const roleLabels = computed(() => Object.fromEntries(roleOptions.value.map((o) => [o.code, o.label])))

function spaceName(s: ManagedSpace): string {
  return s.displayName === 'default' ? '默认空间' : s.displayName
}

async function loadSpaces(): Promise<void> {
  try {
    spaces.value = (await management.list()).filter((s) => s.state === 'ACTIVE')
    if (!spaces.value.some((s) => s.workspaceId === spaceId.value))
      spaceId.value = spaces.value[0]?.workspaceId ?? ''
  } catch (err) {
    error.value = platformErrorInfo(err)
  }
}

watch(spaceId, async (id) => {
  projects.value = []
  projectId.value = ''
  if (!id) return
  try {
    projects.value = await management.projects(id)
    projectId.value = projects.value[0]?.projectId ?? ''
  } catch (err) {
    error.value = platformErrorInfo(err)
  }
})

async function loadRoleOptions(): Promise<void> {
  roleOptions.value = []
  if (!spaceId.value || !projectId.value) return
  try {
    const roles = await management.roles(spaceId.value, 'PROJECT', projectId.value)
    roleOptions.value = roles.map((r) => ({ code: r.code, label: r.displayName }))
  } catch {
    roleOptions.value = []
  }
}

async function loadMembers(): Promise<void> {
  if (!projectId.value) {
    members.value = []
    return
  }
  loading.value = true
  unsupported.value = false
  error.value = null
  try {
    members.value = await teamApi.listMembers(projectId.value)
  } catch (err) {
    members.value = []
    error.value = platformErrorInfo(err)
    unsupported.value = isEndpointUnavailable(err)
  } finally {
    loading.value = false
  }
}

watch(projectId, () => {
  void loadMembers()
  void loadRoleOptions()
})

onMounted(loadSpaces)

function openGrant(): void {
  if (!projectId.value) return
  ui.openModal({
    title: '添加项目成员',
    component: ProjectMemberFormModal,
    props: { projectId: projectId.value, mode: 'grant', roleOptions: roleOptions.value },
  })
}

function openRole(m: ProjectMemberView): void {
  if (!projectId.value) return
  ui.openModal({
    title: '调整项目专属角色',
    component: ProjectMemberFormModal,
    props: {
      projectId: projectId.value,
      mode: 'role',
      member: m,
      roleOptions: roleOptions.value,
    },
  })
}

function confirmRemove(m: ProjectMemberView): void {
  if (!projectId.value) return
  ui.openModal({
    title: '移除项目成员',
    component: ConfirmDialog,
    props: {
      message: `确认移除 ${m.displayName || m.username}（${m.username}）的项目专属角色？`,
      details: [
        '从空间继承的项目角色不受影响。',
        '若该成员是项目最后一个管理员，服务端将拒绝移除。',
        '操作会写入审计日志。',
      ],
      confirmText: '移除成员',
      danger: true,
      onConfirm: () => {
        busy.value = true
        teamApi
          .removeMember(projectId.value, m.userId)
          .then(() => {
            ui.toast('已移除项目专属角色')
            void loadMembers()
          })
          .catch((err) => {
            error.value = platformErrorInfo(err)
          })
          .finally(() => {
            busy.value = false
          })
      },
    },
  })
}
</script>

<template>
  <div>
    <div class="spaceBar">
      <label
        >空间
        <select v-model="spaceId" class="field" aria-label="选择空间">
          <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">{{ spaceName(s) }}</option>
        </select>
      </label>
      <label
        >项目
        <select v-model="projectId" class="field" aria-label="选择项目">
          <option v-for="p in projects" :key="p.projectId" :value="p.projectId">{{ p.displayName }}</option>
        </select>
      </label>
      <button class="btn small primary" :disabled="!projectId" data-testid="project-add-member" @click="openGrant">
        <AppIcon name="plus" :size="13" />添加项目成员
      </button>
    </div>

    <ProjectMembersTable
      v-model:query="query"
      :members="members"
      :loading="loading"
      :unsupported="unsupported"
      :error="error"
      :busy="busy"
      :current-user-id="platform.user?.userId"
      :role-labels="roleLabels"
      @refresh="loadMembers"
      @role="openRole"
      @remove="confirmRemove"
    />
    <p class="sub" style="margin-top: 10px">
      权限取并集：项目专属角色只会在继承的基础上增加权限，不会收窄。要收窄某个人的权限，请到「空间与成员」里把空间内项目角色改为「不授予」。
    </p>
  </div>
</template>

<script lang="ts">
export default { name: 'ProjectMemberPanel' }
</script>

<style scoped lang="less">
.spaceBar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.spaceBar label {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--muted);
}
.spaceBar select {
  min-width: 180px;
  height: 32px;
  padding: 4px 8px;
}
</style>
