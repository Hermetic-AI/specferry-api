<script setup lang="ts">
/**
 * 空间与成员（用户与权限 › 空间层）：选空间 → 成员表 + 添加成员弹窗 + 移出确认。
 * 复用共享的 SpaceMembersTable / SpaceMemberDialog（与「空间与项目」弹窗、用户抽屉同一份组件）：
 * 同一张表、同一套下拉与提示语；空间角色与空间内项目角色两字段提交到同一组接口。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import SpaceMembersTable from '@/components/domain/members/SpaceMembersTable.vue'
import SpaceMemberFormModal from './SpaceMemberFormModal.vue'
import { management, type ManagedSpace, type SpaceMember } from '@/api/management'
import { platformErrorInfo } from '@/stores/platform'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import type { RoleOption } from '@/components/domain/members/memberView'

const platform = usePlatform()
const ui = useUi()

const spaces = ref<ManagedSpace[]>([])
const selectedId = ref('')
const members = ref<SpaceMember[]>([])
const loading = ref(false)
const error = ref('')
const spaceRoleOptions = ref<RoleOption[]>([])
const projectRoleOptions = ref<RoleOption[]>([])

const selected = computed(() => spaces.value.find((s) => s.workspaceId === selectedId.value))

function spaceName(s: ManagedSpace): string {
  return s.displayName === 'default' ? '默认空间' : s.displayName
}

async function loadSpaces(): Promise<void> {
  try {
    spaces.value = await management.list()
    if (!spaces.value.some((s) => s.workspaceId === selectedId.value))
      selectedId.value = spaces.value[0]?.workspaceId ?? ''
  } catch (err) {
    error.value = platformErrorInfo(err).message
  }
}

async function loadRoleOptions(id: string): Promise<void> {
  spaceRoleOptions.value = []
  projectRoleOptions.value = []
  if (!id) return
  try {
    const roles = await management.roles(id)
    spaceRoleOptions.value = roles
      .filter((r) => r.kind === 'SPACE')
      .map((r) => ({ code: r.code, label: r.displayName }))
    projectRoleOptions.value = roles
      .filter((r) => r.kind === 'PROJECT' && !r.projectId)
      .map((r) => ({ code: r.code, label: r.displayName }))
  } catch {
    /* 下拉留空 */
  }
}

async function loadMembers(): Promise<void> {
  if (!selectedId.value) {
    members.value = []
    return
  }
  loading.value = true
  error.value = ''
  try {
    members.value = await management.members(selectedId.value)
    await loadRoleOptions(selectedId.value)
  } catch (err) {
    members.value = []
    error.value = platformErrorInfo(err).message
  } finally {
    loading.value = false
  }
}

watch(selectedId, () => void loadMembers())

onMounted(loadSpaces)

function openAdd(): void {
  if (!selected.value) return
  ui.openModal({
    title: '添加成员',
    component: SpaceMemberFormModal,
    props: { workspaceId: selectedId.value, spaceName: spaceName(selected.value) },
  })
}

/** 行内两字段下拉：提交两字段并提示需重新登录 */
async function changeRoles(m: SpaceMember, roles: { spaceRole: string | null; projectRole: string | null }): Promise<void> {
  try {
    await management.changeRole(selectedId.value, m.userId, roles)
    ui.toast('角色已调整，对方需要重新登录后生效')
    void loadMembers()
  } catch (err) {
    error.value = platformErrorInfo(err).message
    void loadMembers()
  }
}

function confirmRemove(m: SpaceMember): void {
  if (!selected.value) return
  ui.openModal({
    title: '移除成员 ' + m.displayName,
    component: ConfirmDialog,
    props: {
      message: m.username || m.displayName + ' · 「' + spaceName(selected.value) + '」',
      details: [
        '将撤销该成员在这个空间的全部角色，包括继承到各项目的项目角色。',
        '对方需要重新登录。',
        '其他空间的成员关系不受影响。',
      ],
      confirmText: '移除成员',
      danger: true,
      onConfirm: () => {
        management
          .removeMember(selectedId.value, m.userId)
          .then(() => {
            ui.toast('成员已移出空间')
            void loadMembers()
          })
          .catch((err) => {
            error.value = platformErrorInfo(err).message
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
        <select v-model="selectedId" class="field" aria-label="选择空间">
          <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">
            {{ spaceName(s) }}{{ s.state === 'ARCHIVED' ? '（已归档）' : '' }}
          </option>
        </select>
      </label>
      <span v-if="selected?.state === 'ACTIVE'" class="pill"><i></i>启用中</span>
      <span v-else-if="selected" class="pill off"><i></i>已归档</span>
      <button class="btn small" :disabled="loading" @click="loadMembers">
        <AppIcon name="refresh-cw" :size="13" />刷新
      </button>
      <button class="btn small primary" :disabled="!selectedId" data-testid="space-add-member" @click="openAdd">
        <AppIcon name="plus" :size="13" />添加成员
      </button>
    </div>

    <div v-if="loading" class="sub" role="status">正在读取成员列表…</div>
    <div v-else-if="error" class="notice" role="alert">{{ error }}</div>
    <div v-else-if="!selectedId" class="notice">暂无可见空间。</div>
    <template v-else>
      <SpaceMembersTable
        :members="members"
        :current-user-id="platform.user?.userId"
        :space-role-options="spaceRoleOptions"
        :project-role-options="projectRoleOptions"
        @add="openAdd"
        @change-roles="changeRoles"
        @remove="confirmRemove"
      />
      <p class="sub" style="margin-top: 10px">
        只能添加已存在的平台账号。要加入的人还没有账号时，先到「用户」里创建。调整某人的角色或移出空间后，对方需要重新登录。
      </p>
    </template>
  </div>
</template>

<script lang="ts">
export default { name: 'SpaceMemberPanel' }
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
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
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
</style>
