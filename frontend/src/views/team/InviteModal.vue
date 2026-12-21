<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useTeam } from '@/stores/team'
import { useUi } from '@/stores/ui'
import { makeLocalError, type PlatformErrorInfo } from '@/stores/platform'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import { teamApi, permissionListText, roleLabel, type GrantableRole, type ProjectMemberView } from '@/api/team'

/**
 * 邀请成员 / 调整角色弹窗。
 * - 在线模式：调用真实服务端接口（POST/PATCH 项目成员），角色编码可输入或从当前成员/内置角色建议中选择，
 *   可选设置角色过期时间；成功后刷新 platform 上下文与成员列表；失败留在弹窗内展示真实错误。
 * - 非在线演示模式：仅修改 project store 的演示成员数据，界面明确标注「演示」，不提交服务端。
 */
const props = defineProps<{
  memberIndex?: number
  member?: ProjectMemberView
  mode?: 'invite' | 'role'
}>()

const project = useProject()
const session = useSession()
const platform = usePlatform()
const team = useTeam()
const ui = useUi()

const online = computed(() => platform.isOnline)
const isInvite = computed(() =>
  props.mode ? props.mode === 'invite' : props.memberIndex === undefined && !props.member,
)

function isoToLocalInput(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (!Number.isFinite(d.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
}

const projectId = platform.projectId
const account = platform.user?.userId
const roles = ref<GrantableRole[] | null>(null)
const loadingRoles = ref(false)
onMounted(async () => {
  if (!online.value || !platform.can('member.manage')) return
  loadingRoles.value = true
  try {
    roles.value = await teamApi.listRoles(projectId)
  } catch {
    roles.value = null
  } finally {
    loadingRoles.value = false
  }
})
const roleCode = ref(
  props.member?.roles?.[0]?.roleCode ||
    (online.value ? '' : (project.members[props.memberIndex ?? -1]?.[2] ?? '只读访客')),
)
const username = ref('')
const demoEmail = ref('')
const expiresLocal = ref(
  online.value && props.member ? isoToLocalInput(props.member.roles?.[0]?.expiresAt) : '',
)
const localError = ref<PlatformErrorInfo | null>(null)

const displayError = computed<PlatformErrorInfo | null>(() => localError.value ?? team.actionError)

function toExpiresIso(): { ok: true; value: string | null } | { ok: false; error: string } {
  const raw = expiresLocal.value.trim()
  if (!raw) return { ok: true, value: null }
  const time = new Date(raw).getTime()
  if (!Number.isFinite(time)) return { ok: false, error: '过期时间格式非法' }
  if (time <= Date.now()) return { ok: false, error: '过期时间必须晚于当前时间' }
  return { ok: true, value: new Date(time).toISOString() }
}

async function onConfirm(): Promise<void> {
  localError.value = null
  if (platform.projectId !== projectId || account !== platform.user?.userId) {
    localError.value = makeLocalError('VALIDATION_FAILED','账号或项目已切换，请重新打开成员管理')
    return
  }
  if (!online.value) {
    if (isInvite.value) {
      if (!project.invite(demoEmail.value, roleCode.value)) return
      ui.toast('已添加演示成员（仅演示数据）')
    } else {
      project.setRole(props.memberIndex as number, roleCode.value)
      ui.toast('已更新演示成员角色（仅演示数据）')
    }
    ui.closeModal()
    return
  }

  if (!platform.can('member.manage')) {
    localError.value = makeLocalError(
      'FORBIDDEN',
      '当前账号无成员管理权限：需要 member.manage 权限，请刷新权限或联系管理员',
    )
    return
  }
  const code = roleCode.value.trim()
  if (!code || (roles.value && !roles.value.some(r => r.code === code))) {
    localError.value = makeLocalError(
      'VALIDATION_FAILED',
      '请选择当前空间中可用的角色',
    )
    return
  }
  const expires = toExpiresIso()
  if (!expires.ok) {
    localError.value = makeLocalError('VALIDATION_FAILED', expires.error)
    return
  }

  if (isInvite.value) {
    const name = username.value.trim()
    if (!name) {
      localError.value = makeLocalError('VALIDATION_FAILED', '请填写目标用户的登录名（username，不是邮箱）')
      return
    }
    const res = await team.inviteMember({ username: name, roleCode: code, expiresAt: expires.value })
    if (!res.ok) {
      localError.value = team.actionError
      return
    }
    ui.closeModal()
    ui.toast(team.actionNotice || '已添加已有账号')
    return
  }

  const target = props.member
  if (!target) {
    localError.value = makeLocalError('VALIDATION_FAILED', '缺少待调整角色的成员信息')
    return
  }
  const res = await team.updateMemberRole(target.userId, {
    roleCode: code,
    expiresAt: expires.value,
  })
  if (!res.ok) {
    localError.value = team.actionError
    return
  }
  ui.closeModal()
  ui.toast(team.actionNotice || '成员角色已更新')
}
</script>

<template>
  <div>
    <div v-if="!online" class="notice">
      演示模式：仅修改本页演示成员数据，不会提交服务端；真实成员管理请先登录并选择项目。
    </div>

    <template v-if="online">
      <label v-if="isInvite">
        已有账号的登录名（不发送邮件，账号需由实例管理员预先开通）
        <input
          v-model="username"
          class="field"
          placeholder="如 zhangsan（服务端账号登录名，不是邮箱）"
          autocomplete="off"
        />
      </label>
      <p v-else-if="member" class="sub">
        正在调整：<strong>{{ member.displayName || member.username }}</strong>
        <template v-if="member.roles.length">
          · 当前角色：{{ member.roles.map((r) => roleLabel(r.roleCode)).join('、') }}
        </template>
      </p>
      <label>
        项目角色
        <select v-if="roles" v-model="roleCode" class="field">
          <option value="" disabled>请选择角色</option>
          <option v-for="r in roles" :key="r.code" :value="r.code">{{ roleLabel(r.code) }}（{{ r.actions.length }} 项权限）</option>
        </select>
        <input v-else :disabled="loadingRoles"
          v-model="roleCode"
          class="field"
          list="team-role-codes"
          placeholder="填写空间内已定义的角色"
          autocomplete="off"
        />
        <datalist id="team-role-codes">
          <option v-for="r in team.roleCodes" :key="r" :value="r">{{ roleLabel(r) }}</option>
        </datalist>
      </label>
      <p v-if="loadingRoles" class="sub">读取空间角色…</p>
      <p v-else-if="!roles" class="notice">角色目录暂不可用，候选仅为建议，请向管理员确认后填写。</p>
      <p v-else-if="!roles.length" class="notice">当前空间没有可授予角色，请联系空间管理员。</p>
      <p v-else-if="roleCode" class="sub" style="overflow-wrap:anywhere">
        {{ permissionListText(roles.find(r=>r.code===roleCode)?.actions) || '未列出授权权限' }}
      </p>
      <label>
        过期时间（可选，留空表示长期有效）
        <input v-model="expiresLocal" class="field" type="datetime-local" />
      </label>
      <PlatformErrorBox v-if="displayError" :info="displayError" />
    </template>

    <template v-else>
      <label v-if="isInvite">
        成员邮箱（演示）
        <input v-model="demoEmail" class="field" placeholder="name@example.com" />
      </label>
      <label>
        项目角色（演示）
        <select v-model="roleCode" class="field">
          <option v-for="r in session.roles" :key="r" :value="r">{{ r }}</option>
        </select>
      </label>
    </template>

    <div class="actions">
      <button class="btn" type="button" :disabled="team.mutationBusy" @click="ui.closeModal()">取消</button>
      <button
        class="btn primary"
        type="button"
        :disabled="team.mutationBusy || loadingRoles || (online && !roleCode)"
        @click="onConfirm"
      >
        <template v-if="online">
          {{ team.mutationBusy ? '提交中…' : isInvite ? '添加已有账号' : '保存角色' }}
        </template>
        <template v-else>
          {{ isInvite ? '添加演示成员' : '保存演示角色' }}
        </template>
      </button>
    </div>
  </div>
</template>
