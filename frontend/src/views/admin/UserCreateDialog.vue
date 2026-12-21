<script setup lang="ts">
/**
 * 新建用户弹窗：登录名 / 显示名 / 联系邮箱 / 初始密码两种 / 平台角色 / 加入空间 + 两角色字段。
 * 成功且未传初始密码时由宿主弹「只显示一次」的临时密码弹窗。
 */
import { computed, onMounted, ref } from 'vue'
import { management, type ManagedSpace } from '@/api/management'
import { useAdmin } from '@/stores/admin'
import { useUi } from '@/stores/ui'
import type { RoleOption } from '@/components/domain/members/memberView'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'

const admin = useAdmin()
const ui = useUi()

const username = ref('')
const displayName = ref('')
const contactEmail = ref('')
const passwordMode = ref<'gen' | 'set'>('gen')
const password = ref('')
const password2 = ref('')
const instanceAdmin = ref(false)
const joinSpaceId = ref('')
const spaceRole = ref('')
const projectRole = ref('')

const spaces = ref<ManagedSpace[]>([])
const spaceRoleOptions = ref<RoleOption[]>([])
const projectRoleOptions = ref<RoleOption[]>([])
const localError = ref<string | null>(null)
const submitting = computed(() => admin.mutationBusy)

const joined = computed(() => spaces.value.find((s) => s.workspaceId === joinSpaceId.value))

onMounted(async () => {
  try {
    spaces.value = (await management.list()).filter((s) => s.state === 'ACTIVE')
  } catch {
    spaces.value = []
  }
})

async function loadSpaceRoles(id: string): Promise<void> {
  spaceRole.value = ''
  projectRole.value = ''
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
    if (!projectRole.value) projectRole.value = projectRoleOptions.value[0]?.code ?? ''
  } catch {
    /* 角色清单不可用时下拉保持为空，仍可只加入空间 */
  }
}

function validate(): string | null {
  const name = username.value.trim()
  if (!/^[a-zA-Z0-9_.-]{1,48}$/.test(name)) return '登录名限 1–48 位字母、数字、点、下划线或短横线'
  if (passwordMode.value === 'set') {
    if (password.value.length < 8) return '密码至少 8 位'
    if (password.value !== password2.value) return '两次输入的密码不一致'
  }
  return null
}

async function submit(): Promise<void> {
  localError.value = null
  const invalid = validate()
  if (invalid) {
    localError.value = invalid
    return
  }
  try {
    const res = await admin.createUser({
      username: username.value.trim(),
      displayName: displayName.value.trim() || undefined,
      contactEmail: contactEmail.value.trim() || undefined,
      password: passwordMode.value === 'set' ? password.value : undefined,
      instanceAdmin: instanceAdmin.value,
      workspaceId: joinSpaceId.value || undefined,
      spaceRole: joinSpaceId.value ? spaceRole.value || null : undefined,
      projectRole: joinSpaceId.value ? projectRole.value || null : undefined,
    })
    ui.closeModal()
    void admin.loadUsers({ page: 0, force: true })
    void admin.loadOverview(true)
    if (res.temporaryPassword) {
      const TempPasswordDialog = (await import('./TempPasswordDialog.vue')).default
      ui.openModal({
        title: '账号已创建',
        component: TempPasswordDialog,
        props: {
          password: res.temporaryPassword,
          username: res.user.username,
          title: '我已保存',
        },
      })
    } else {
      ui.toast('账号已创建')
    }
  } catch (err) {
    const info = admin.errorInfo(err)
    localError.value = info.errors?.map((e) => e.message).join('；') || info.message
  }
}

function spaceName(s: ManagedSpace): string {
  return s.displayName === 'default' ? '默认空间' : s.displayName
}
</script>
<template>
  <form class="userForm" @submit.prevent="submit">
    <label
      >登录名
      <input
        v-model="username"
        required
        maxlength="48"
        autocomplete="off"
        spellcheck="false"
        placeholder="zhang.san"
      />
      <small>1–48 位字母、数字、点、下划线或短横线，创建后不可修改。</small>
    </label>
    <label>显示名 <input v-model="displayName" maxlength="255" placeholder="留空则使用登录名" /></label>
    <label>联系邮箱 <input v-model="contactEmail" type="email" placeholder="name@example.com" /></label>

    <fieldset class="group">
      <legend>初始密码</legend>
      <label class="opt" :class="{ on: passwordMode === 'gen' }">
        <input v-model="passwordMode" type="radio" value="gen" name="pwmode" />
        <span><b>生成临时密码</b><small>推荐。只显示一次，对方首次登录后必须修改。</small></span>
      </label>
      <label class="opt" :class="{ on: passwordMode === 'set' }">
        <input v-model="passwordMode" type="radio" value="set" name="pwmode" />
        <span><b>现在设置密码</b><small>适合当面交付。对方仍需在首次登录后修改。</small></span>
      </label>
      <template v-if="passwordMode === 'set'">
        <label>密码 <input v-model="password" type="password" required minlength="8" autocomplete="new-password" /></label>
        <label>确认密码 <input v-model="password2" type="password" required autocomplete="new-password" /></label>
      </template>
    </fieldset>

    <fieldset class="group">
      <legend>平台角色</legend>
      <label class="opt" :class="{ on: !instanceAdmin }">
        <input v-model="instanceAdmin" type="radio" :value="false" name="ia" />
        <span><b>不授予</b><small>普通账号，只能进入被加入的空间和项目。</small></span>
      </label>
      <label class="opt" :class="{ on: instanceAdmin }">
        <input v-model="instanceAdmin" type="radio" :value="true" name="ia" />
        <span><b>平台管理员</b><small>可以管理全部账号、空间与角色，查看全部审计日志。</small></span>
      </label>
      <p v-if="instanceAdmin" class="warnText">
        平台管理员能管理全部账号和空间，不会因此获得项目内容的读取权限。确认对方确实需要再授予。
      </p>
    </fieldset>

    <label
      >加入空间
      <select v-model="joinSpaceId" @change="loadSpaceRoles(joinSpaceId)">
        <option value="">暂不加入</option>
        <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">{{ spaceName(s) }}</option>
      </select>
    </label>
    <template v-if="joined">
      <label
        >空间角色
        <select v-model="spaceRole">
          <option value="">普通成员</option>
          <option v-for="o in spaceRoleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
        </select>
      </label>
      <label
        >空间内项目角色
        <select v-model="projectRole">
          <option value="">不授予</option>
          <option v-for="o in projectRoleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
        </select>
        <small>授予后对这个空间里的全部项目生效（继承）。</small>
      </label>
    </template>

    <PlatformErrorBox v-if="admin.actionError" :info="admin.actionError" />
    <p v-if="localError" class="warnText" role="alert">{{ localError }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="submitting" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="submitting">
        {{ submitting ? '创建中…' : '创建账号' }}
      </button>
    </div>
  </form>
</template>
<style scoped lang="less">
.userForm label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
}
.userForm input,
.userForm select {
  width: 100%;
  height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.group {
  border: 0;
  padding: 0;
  margin: 16px 0 0;
}
.group legend {
  font-weight: 600;
  color: var(--ink);
  padding: 0;
  margin-bottom: 4px;
}
.opt {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 10px 12px !important;
  cursor: pointer;
}
.opt:hover {
  border-color: var(--accent);
}
.opt.on {
  border-color: var(--accent);
  background: color-mix(in srgb, var(--accent) 8%, transparent);
}
.opt input {
  width: auto;
  height: auto;
  margin-top: 4px;
  accent-color: var(--accent);
}
.opt b {
  color: var(--ink);
}
.opt small,
.userForm small {
  display: block;
  color: var(--muted);
}
.warnText {
  color: #b66309;
  font-size: 13px;
  margin-top: 8px;
}
.actions {
  margin-top: 20px;
  display: flex;
  justify-content: flex-end;
  gap: 12px;
}
</style>
