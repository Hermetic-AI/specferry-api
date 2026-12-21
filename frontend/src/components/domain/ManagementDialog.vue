<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  management as api,
  type ManagedProject,
  type ManagedSpace,
  type SpaceMember,
} from '@/api/management'
import { platformErrorInfo, usePlatform } from '@/stores/platform'
import { useUi, type PopItem } from '@/stores/ui'
import { useActions } from '@/composables/useActions'
import { useSession } from '@/stores/session'
import { fallbackSlug, nameSlug } from '@/utils/managementSlug'
import ShareImpact from '@/views/docs/ShareImpact.vue'
import SpaceMembersTable from '@/components/domain/members/SpaceMembersTable.vue'
import SpaceMemberDialog from '@/components/domain/members/SpaceMemberDialog.vue'
import type { RoleOption } from '@/components/domain/members/memberView'

import AppIcon from '@/components/icons/AppIcon.vue'
import { useRouter } from 'vue-router'
const router = useRouter()
const grid = ref(true)
const sortByName = ref(false)
const projectKind = ref<'blank' | 'import'>('blank')

const platform = usePlatform()
const ui = useUi()
const { run } = useActions()
const session = useSession()
const account = platform.user?.userId

const spaces = ref<ManagedSpace[]>([])
const projects = ref<ManagedProject[]>([])
const members = ref<SpaceMember[]>([])
const selected = ref(platform.currentProject?.workspaceId || '')
const space = computed(() => spaces.value.find((s) => s.workspaceId === selected.value))
type Tab = '项目' | '已归档项目' | '空间成员' | '空间设置'
const tab = ref<Tab>('项目')
const tabs = computed<Tab[]>(() =>
  space.value?.canManage ? ['项目', '已归档项目', '空间成员', '空间设置'] : ['项目', '已归档项目'],
)
const query = ref('')
const rows = computed(() =>
  (sortByName.value
    ? [...projects.value].sort((a, b) => a.displayName.localeCompare(b.displayName, 'zh'))
    : projects.value
  ).filter(
    (p) =>
      (p.state === 'ARCHIVED') === (tab.value === '已归档项目') &&
      (p.displayName + ' ' + p.slug).toLowerCase().includes(query.value.trim().toLowerCase()),
  ),
)
const busy = ref(false)
const error = ref('')
const notice = ref('')
type Action =
  | '新建空间'
  | '编辑空间'
  | '归档空间'
  | '恢复空间'
  | '删除空间'
  | '新建项目'
  | '编辑项目'
  | '归档项目'
  | '恢复项目'
  | '删除项目'
  | '添加成员'
  | '修改角色'
  | '移除成员'
const action = ref<Action>()
const project = ref<ManagedProject>()
const member = ref<SpaceMember>()
const canCreateSpace = computed(() => spaces.value.some((s) => s.state === 'ACTIVE' && s.canManage))
const canCreateProject = computed(() => space.value?.state === 'ACTIVE' && space.value.canManage)
const crumbProject = computed(() =>
  action.value
    ? project.value
    : tab.value === '项目'
      ? projects.value.find((p) => p.projectId === platform.projectId && p.state === 'ACTIVE')
      : undefined,
)
const confirmation = computed(() =>
  action.value === '删除项目'
    ? project.value?.displayName
    : action.value === '删除空间'
      ? space.value?.displayName
      : undefined,
)
function spaceName(s: ManagedSpace) {
  return s.displayName === 'default' ? '默认空间' : s.displayName
}
const name = ref('')
const slug = ref('')
/** 两字段成员表单：空间角色（'' = 普通成员）与空间内项目角色（'' = 不授予）。 */
const spaceRole = ref('')
const projectRole = ref('')
/** 角色下拉选项（来自 /workspaces/{id}/roles）；加载失败时回退内置两项，界面只显示 label。 */
const spaceRoleOptions = ref<RoleOption[]>([])
const projectRoleOptions = ref<RoleOption[]>([])
const BUILTIN_SPACE_ROLES: RoleOption[] = [
  { code: 'developer', label: '开发者' },
  { code: 'admin', label: '管理员' },
]
let auto = ''
let edited = false
const details = computed(() =>
  ['新建空间', '编辑空间', '新建项目', '编辑项目'].includes(action.value || ''),
)
const destructive = computed(() =>
  ['归档空间', '删除空间', '移除成员', '归档项目', '删除项目'].includes(action.value || ''),
)
const roleForm = computed(() => action.value === '添加成员' || action.value === '修改角色')
const hint = computed(() => {
  switch (action.value) {
    case '归档空间':
      return '须先归档全部项目。归档后空间将从工作台隐藏，可在这里恢复。'
    case '删除空间':
      return '仅可删除不含任何项目的已归档空间。删除后无法在界面恢复。请输入空间名称确认。'
    case '恢复空间':
      return '空间会重新出现在工作台，已归档的项目需要单独恢复。'
    case '归档项目':
      return '项目将从工作台隐藏。成员站暂停访问和发布，对外分享链接暂停访问。归档后请核对同步绑定，可从已归档项目恢复。'
    case '删除项目':
      return '删除后无法再从已归档项目恢复。请输入项目名称确认。'
    case '恢复项目':
      return '有读取权限的成员可重新打开项目和成员站。创建者仍有读取和发布权限时，未到期且未撤销的对外分享链接将重新可读。'
    case '移除成员':
      return '将撤销该成员在本空间和下属项目的全部角色，并使其现有登录失效。'
    case '修改角色':
      return '将替换该成员的空间角色与空间内项目角色，保留单独授予的项目专属角色。调整后该成员需重新登录。'
    case '添加成员':
      return '使用已注册的平台用户名。「空间角色」管这个空间，「空间内项目角色」决定能否进入这个空间里的项目。'
    case '新建项目':
      return '选择开始方式，创建后即可邀请成员一起调试。'
    case '新建空间':
      return '创建后你将成为该空间的管理员。'
    default:
      return '修改名称后，团队成员将看到新的名称。'
  }
})
watch(
  () => [platform.user?.userId, platform.isOnline],
  () => {
    void router.replace('/login')
  },
)

function message(e: unknown) {
  const info = platformErrorInfo(e)
  if (info.status === 403) return '权限已变更或没有操作权限，请刷新目录。'
  if (info.status === 404) return '管理接口不可用，请确认服务端已更新并重启。'
  return info.errors?.map((x) => x.message).join('；') || info.message
}
/** 拉取本空间的角色清单，拆成两个下拉的选项；失败时空间角色回退内置两项。 */
async function loadRoleOptions(id: string) {
  try {
    const roles = await api.roles(id)
    spaceRoleOptions.value = roles
      .filter((r) => r.kind === 'SPACE')
      .map((r) => ({ code: r.code, label: r.displayName }))
    projectRoleOptions.value = roles
      .filter((r) => r.kind === 'PROJECT' && !r.projectId)
      .map((r) => ({ code: r.code, label: r.displayName }))
  } catch {
    spaceRoleOptions.value = BUILTIN_SPACE_ROLES
    projectRoleOptions.value = []
  }
  if (!spaceRoleOptions.value.length) spaceRoleOptions.value = BUILTIN_SPACE_ROLES
}
async function readTab() {
  projects.value = []
  members.value = []
  if (space.value?.state !== 'ACTIVE') return
  if (tab.value === '空间成员') {
    members.value = await api.members(selected.value)
    await loadRoleOptions(selected.value)
  } else if (tab.value !== '空间设置') projects.value = await api.projects(selected.value)
}
async function reload() {
  spaces.value = await api.list()
  if (!space.value) selected.value = spaces.value[0]?.workspaceId || ''
  if (!tabs.value.includes(tab.value)) tab.value = '项目'
  await readTab()
}
async function load(target?: Tab, id?: string) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = query.value = ''
  action.value = undefined
  try {
    if (id) selected.value = id
    if (target) {
      tab.value = target
      await readTab()
    } else {
      await reload()
    }
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  if (platform.isOnline) void load()
})
function cancel() {
  action.value = undefined
  error.value = ''
}
function menu(event: MouseEvent, target: ManagedSpace, p?: ManagedProject) {
  const anchor = event.currentTarget
  if (!(anchor instanceof HTMLElement) || busy.value || !(p ?? target).canManage) return
  const items: (PopItem & { action: Action })[] = []
  if (p) {
    if (p.state === 'ACTIVE') {
      items.push(
        { action: '编辑项目', label: '编辑项目', icon: 'pencil' },
        { action: '归档项目', label: '归档项目', icon: 'history' },
      )
    } else {
      items.push(
        { action: '恢复项目', label: '恢复项目', icon: 'undo' },
        { action: '删除项目', label: '删除项目', icon: 'trash-2', danger: true },
      )
    }
  } else if (target.state === 'ACTIVE') {
    items.push(
      { action: '新建项目', label: '新建项目', icon: 'plus' },
      { action: '编辑空间', label: '编辑空间', icon: 'pencil' },
    )
    if (target.slug !== 'default')
      items.push({ action: '归档空间', label: '归档空间', icon: 'history' })
  } else {
    items.push(
      { action: '恢复空间', label: '恢复空间', icon: 'undo' },
      { action: '删除空间', label: '删除空间', icon: 'trash-2', danger: true },
    )
  }
  ui.openPop(items, anchor, {
    keyboardTrigger: anchor,
    onAction: async (key) => {
      const item = items.find((i) => i.action === key)
      if (!item || busy.value) return
      if (selected.value !== target.workspaceId) {
        await load('项目', target.workspaceId)
        if (error.value) return
      }
      start(item.action, p)
    },
  })
}
async function start(next: Action, p?: ManagedProject, m?: SpaceMember) {
  error.value = notice.value = ''
  projectKind.value = 'blank'
  action.value = next
  project.value = p
  member.value = m
  // 两字段初值：修改时取成员当前值；添加时项目角色默认第一个可用选项（通常是开发者）。
  spaceRole.value = m?.spaceRole ?? ''
  projectRole.value = m?.projectRole ?? ''
  if (next === '添加成员' || next === '修改角色') {
    await loadRoleOptions(selected.value)
    if (!m && !projectRole.value) projectRole.value = projectRoleOptions.value[0]?.code ?? ''
  }
  const record = next === '编辑空间' ? space.value : next === '编辑项目' ? p : undefined
  name.value = record?.displayName || ''
  edited = !!record
  auto = fallbackSlug(next.endsWith('空间') ? 'space' : 'project')
  slug.value = record?.slug || auto
}
function generate(event: Event) {
  if (!edited) slug.value = nameSlug((event.target as HTMLInputElement).value, auto)
}
function changeSpaceMemberRole(m: SpaceMember, roles: { spaceRole: string | null; projectRole: string | null }) {
  start('修改角色', undefined, m).then(() => {
    // 行内下拉直接调整：预填本次选择，确认后提交两字段
    spaceRole.value = roles.spaceRole ?? ''
    projectRole.value = roles.projectRole ?? ''
  })
}
function removeSpaceMember(m: SpaceMember) {
  start('移除成员', undefined, m)
}
function enter() {
  run(session.canOpen('api') ? 'go:api' : 'go:settings')
}
async function open(p: ManagedProject) {
  busy.value = true
  try {
    if (!platform.projects.some((x) => x.projectId === p.projectId)) await platform.refreshContext()
    await platform.selectProject(p.projectId)
    if (platform.projectId !== p.projectId || platform.contextStale)
      throw new Error('项目加载失败，请刷新后重试')
    enter()
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}

async function save() {
  const op = action.value
  if (!op || busy.value || !platform.isOnline || platform.user?.userId !== account) return
  if (confirmation.value !== undefined && name.value !== confirmation.value) return
  const id = selected.value
  const body = { displayName: name.value.trim(), slug: slug.value.trim() }
  if (details.value && (!body.displayName || !body.slug)) {
    error.value = '请输入名称与标识'
    return
  }
  busy.value = true
  error.value = notice.value = ''
  const release = op === '新建项目' ? undefined : platform.beginPending()
  let saved = false
  try {
    switch (op) {
      case '新建空间':
        selected.value = (await api.create(body)).workspaceId
        tab.value = '项目'
        break
      case '编辑空间':
        await api.edit(id, body)
        break
      case '归档空间':
        await api.archive(id)
        break
      case '恢复空间':
        await api.restore(id)
        tab.value = '项目'
        break
      case '删除空间':
        await api.remove(id)
        tab.value = '项目'
        break
      case '新建项目': {
        const result = await platform.createProject({ ...body, workspaceId: id })
        if (result.created) {
          action.value = undefined
          if (result.opened) {
            if (projectKind.value === 'import') {
              void router.push('/formats?target=online')
            } else enter()
            ui.toast('已创建在线项目 · ' + body.displayName)
            return
          }
          saved = true
          error.value = result.warning || '项目已创建，请刷新后打开'
          await reload()
          return
        }
        if (result.error?.timeout || result.error?.network) action.value = undefined
        error.value = result.error?.message || '创建结果待确认，请刷新目录'
        return
      }
      case '编辑项目':
        await api.editProject(project.value!.projectId, body)
        break
      case '归档项目': {
        const info = await api.archiveProject(project.value!.projectId)
        notice.value =
          '已归档项目，关联 ' +
          info.syncBindingCount +
          ' 个同步绑定、' +
          info.releaseCount +
          ' 条发布记录'
        break
      }
      case '删除项目':
        await api.removeProject(project.value!.projectId)
        break
      case '恢复项目':
        await api.restoreProject(project.value!.projectId)
        tab.value = '项目'
        break
      case '添加成员':
        await api.addMember(id, {
          username: name.value.trim(),
          spaceRole: spaceRole.value || null,
          projectRole: projectRole.value || null,
        })
        break
      case '修改角色':
        await api.changeRole(id, member.value!.userId, {
          spaceRole: spaceRole.value || null,
          projectRole: projectRole.value || null,
        })
        break
      case '移除成员':
        await api.removeMember(id, member.value!.userId)
        break
    }
    saved = true
    action.value = undefined
    query.value = ''
    if (!notice.value) notice.value = op + '成功'
    if (platform.user?.userId !== account) return
    if (!['添加成员', '修改角色', '移除成员'].includes(op)) {
      const fresh = await platform.refreshContext()
      if (!fresh.ok) error.value = '已保存，' + fresh.message
    }
    await reload()
  } catch (e) {
    const info = platformErrorInfo(e)
    if (!saved && info.status === 403) {
      action.value = undefined
      await reload().catch(() => {
        spaces.value = []
        projects.value = []
        members.value = []
      })
      error.value = message(e)
    } else if (!saved && (info.timeout || info.network)) {
      action.value = undefined
      error.value = '操作结果待确认，请刷新目录后核对。'
    } else error.value = (saved ? '已保存，目录刷新失败。' : '') + message(e)
  } finally {
    release?.()
    busy.value = false
  }
}
</script>
<template>
  <div v-if="!platform.isOnline" class="empty">
    <h2>空间与项目</h2>
    <p>登录后查看团队项目和成员。</p>
    <button class="btn primary" @click="router.push('/login')">登录</button
    ><button class="btn" @click="router.push('/api')">返回本地集合</button>
  </div>
  <fieldset v-else class="management" :disabled="busy" :aria-busy="busy">
    <aside class="spaces">
      <h2>
        <AppIcon name="boxes" />我的空间 <small>{{ spaces.length }}</small>
      </h2>
      <div
        v-for="s in spaces"
        :key="s.workspaceId"
        class="spaceRow"
        :class="{ chosen: s.workspaceId === selected }"
      >
        <button class="spaceLabel" :data-space="s.workspaceId" @click="load('项目', s.workspaceId)">
          <span class="initial">{{ spaceName(s).slice(0, 1) }}</span>
          <span class="cut">{{ spaceName(s) }}</span>
          <small v-if="s.state === 'ARCHIVED'">已归档</small>
        </button>
        <button
          v-if="s.canManage"
          class="more"
          :aria-label="'管理空间 · ' + spaceName(s)"
          title="空间操作"
          @click="menu($event, s)"
        >
          <AppIcon name="ellipsis" />
        </button>
      </div>
      <button v-if="canCreateSpace" class="link" @click="start('新建空间')">
        <AppIcon name="plus" />新建空间
      </button>
      <hr />
      <button @click="router.push('/api')"><AppIcon name="chevron-left" />返回调试台</button>
    </aside>
    <div class="directory">
      <div class="bar directoryHead">
        <nav class="crumbs" aria-label="管理路径">
          <button class="rootCrumb" aria-label="返回空间与项目" @click="load()">空间与项目</button>
          <template v-if="space && action !== '新建空间'">
            <AppIcon name="chevron-right" :size="14" />
            <button class="cut" :title="spaceName(space)" @click="load('项目')">
              {{ spaceName(space) }}
            </button>
            <button
              v-if="space.canManage && !action"
              class="more"
              title="空间操作"
              aria-label="空间操作"
              @click="menu($event, space)"
            >
              <AppIcon name="ellipsis" />
            </button>
          </template>
          <template v-if="space && crumbProject">
            <AppIcon name="chevron-right" :size="14" />
            <button
              v-if="crumbProject.canRead && crumbProject.state === 'ACTIVE'"
              class="cut"
              :title="crumbProject.displayName"
              @click="open(crumbProject)"
            >
              {{ crumbProject.displayName }}
            </button>
            <strong v-else class="cut">{{ crumbProject.displayName }}</strong>
            <button
              v-if="!action && crumbProject.canManage"
              class="more"
              title="项目操作"
              aria-label="项目操作"
              @click="menu($event, space, crumbProject)"
            >
              <AppIcon name="ellipsis" />
            </button>
          </template>
          <template v-if="action || (space?.state === 'ACTIVE' && !crumbProject)">
            <AppIcon name="chevron-right" :size="14" />
            <strong class="cut">{{ action || tab }}</strong>
          </template>
        </nav>
        <button v-if="!action" class="icon" title="刷新" aria-label="刷新" @click="load()">
          <AppIcon name="refresh-cw" />
        </button>
      </div>
      <p v-if="busy" role="status">正在处理…</p>
      <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
      <p v-else-if="notice" class="successText" role="status">{{ notice }}</p>
      <form
        v-if="action"
        @submit.prevent="save"
        class="createForm"
        :class="{ large: action === '新建项目' }"
        @keydown.esc="cancel"
      >
        <button class="back" type="button" @click="cancel">← 返回管理</button>
        <h3>{{ action }}</h3>
        <p v-if="action !== '新建空间'" class="context">
          {{ space?.displayName }}
          <strong v-if="project"> · {{ project.displayName }}</strong
          ><strong v-if="member"> · {{ member.displayName }}（{{ member.username }}）</strong>
        </p>
        <p>{{ hint }}</p>
        <ShareImpact v-if="project && (action === '归档项目' || action === '恢复项目')" :project-id="project.projectId" />
        <div v-if="action === '新建项目'" class="choices">
          <button
            type="button"
            :class="{ chosen: projectKind === 'blank' }"
            @click="projectKind = 'blank'"
          >
            <AppIcon name="panels-top-left" :size="26" /><strong>空白项目</strong
            ><small>可视化新建接口、组织目录和调试请求</small>
          </button>
          <button
            type="button"
            :class="{ chosen: projectKind === 'import' }"
            @click="projectKind = 'import'"
          >
            <AppIcon name="upload" :size="26" /><strong>从 OpenAPI 开始</strong
            ><small>创建后选择文件，预览后导入接口</small>
          </button>
        </div>
        <template v-if="details">
          <label
            >{{ action.endsWith('项目') ? '项目名称' : '空间名称'
            }}<input v-model="name" required maxlength="255" autocomplete="off" @input="generate"
          /></label>
          <details>
            <summary>高级设置</summary>
            <label
              >{{ action.endsWith('项目') ? '项目标识' : '空间标识'
              }}<input
                v-model="slug"
                required
                maxlength="160"
                :pattern="action.endsWith('空间') ? '[a-z0-9][a-z0-9_\\x2d]{0,159}' : undefined"
                :disabled="action === '编辑空间' && space?.slug === 'default'"
                @input="edited = true"
            /></label>
            <small v-if="action.endsWith('空间')"
              >使用小写字母、数字、短横线或下划线，以字母或数字开头。</small
            >
          </details></template
        >
        <label v-if="confirmation !== undefined"
          >确认{{ action === '删除空间' ? '空间' : '项目' }}名称<input
            v-model="name"
            required
            autocomplete="off"
        /></label>
        <SpaceMemberDialog
          v-if="roleForm"
          v-model:username="name"
          v-model:space-role="spaceRole"
          v-model:project-role="projectRole"
          :mode="action === '添加成员' ? 'add' : 'change'"
          :space-role-options="spaceRoleOptions"
          :project-role-options="projectRoleOptions"
        />
        <div class="actions">
          <button type="button" class="btn" @click="cancel">取消</button>
          <button
            type="submit"
            class="btn"
            :class="destructive ? 'destructive' : 'primary'"
            :disabled="confirmation !== undefined && name !== confirmation"
          >
            {{ action === '新建项目' ? '创建并进入' : '确认' + action }}
          </button>
        </div>
      </form>
      <template v-else-if="space">
        <div v-if="space.state === 'ARCHIVED'" class="empty">
          <h3>此空间已归档</h3>
          <p>恢复空间后可查看项目与成员。</p>
          <button v-if="space.canManage" class="btn primary" @click="start('恢复空间')">
            恢复空间
          </button>
          <button v-if="space.canManage" class="btn dangerText" @click="start('删除空间')">
            删除空间
          </button>
        </div>
        <template v-else>
          <div class="tabs">
            <button v-for="t in tabs" :key="t" :aria-pressed="tab === t" @click="load(t)">
              {{ t }}
            </button>
          </div>
          <template v-if="tab === '空间设置'">
            <div class="record">
              <div>
                <strong>{{ space.displayName }}</strong><small>{{
                  space.slug === 'default' ? '默认空间' : ''
                }}</small>
              </div>
              <button class="btn" @click="start('编辑空间')">编辑空间</button>
            </div>
            <div class="record" v-if="space.slug !== 'default'">
              <div><strong>归档空间</strong><small>归档全部项目后可操作，支持恢复</small></div>
              <button class="btn dangerText" @click="start('归档空间')">归档空间</button>
            </div>
          </template>
          <template v-else-if="tab === '空间成员'">
            <SpaceMembersTable
              :members="members"
              :current-user-id="account"
              :space-role-options="spaceRoleOptions"
              :project-role-options="projectRoleOptions"
              @add="start('添加成员')"
              @change-roles="changeSpaceMemberRole"
              @remove="removeSpaceMember"
            />
          </template>
          <template v-else>
            <div class="bar">
              <div class="layoutBtns">
                <button
                  class="icon"
                  :class="{ chosen: grid }"
                  aria-label="卡片视图"
                  @click="grid = true"
                >
                  <AppIcon name="blocks" />
                </button>
                <button
                  class="icon"
                  :class="{ chosen: !grid }"
                  aria-label="列表视图"
                  @click="grid = false"
                >
                  <AppIcon name="list" />
                </button>
                <button
                  class="icon"
                  :class="{ chosen: sortByName }"
                  aria-label="按名称排序"
                  title="按名称排序"
                  @click="sortByName = !sortByName"
                >
                  <AppIcon name="list-filter" />
                </button>
              </div>
              <input
                type="search"
                v-model="query"
                aria-label="筛选项目"
                placeholder="搜索项目名称"
              />
              <button
                v-if="canCreateProject && tab === '项目' && (rows.length || query)"
                class="btn primary"
                @click="start('新建项目')"
              >
                ＋ 新建项目
              </button>
            </div>
            <div class="projectRecords" :class="{ cards: grid }">
              <div v-for="(p, i) in rows" :key="p.projectId" class="projectRow">
                <button
                  class="projectFace"
                  :disabled="!p.canRead || p.state !== 'ACTIVE'"
                  @click="open(p)"
                >
                  <span class="tile" :style="{ '--h': [223, 163, 270, 21, 194][i % 5] }"
                    ><AppIcon :name="i % 2 ? 'layers' : 'boxes'" :size="22"
                  /></span>
                  <strong>{{ p.displayName }}</strong>
                  <span v-if="platform.projectId === p.projectId" class="current">当前项目</span>
                </button>
                <div class="projectActions">
                  <button v-if="p.state === 'ACTIVE' && p.canRead" class="link" @click="open(p)">
                    打开项目
                  </button>
                  <button
                    v-if="p.state === 'ARCHIVED' && p.canManage"
                    class="link"
                    @click="start('恢复项目', p)"
                  >
                    恢复项目
                  </button>
                  <button
                    v-if="p.canManage"
                    class="more"
                    :aria-label="'管理项目 · ' + p.displayName"
                    title="项目操作"
                    @click="menu($event, space, p)"
                  >
                    <AppIcon name="ellipsis" />
                  </button>
                </div>
              </div>
              <div
                v-if="
                  !busy && !error && !rows.length && !query && canCreateProject && tab === '项目'
                "
                class="firstProject"
              >
                <AppIcon name="layers" :size="32" />
                <h3>创建第一个项目</h3>
                <p>在这个空间管理接口、环境和项目成员。</p>
                <button class="btn primary" @click="start('新建项目')">＋ 新建项目</button>
              </div>
              <p class="empty" v-else-if="!busy && !error && !rows.length">
                {{
                  query
                    ? '没有匹配的项目'
                    : tab === '项目'
                      ? '此空间暂无可见项目'
                      : '暂无可恢复的项目'
                }}
              </p>
            </div>
          </template>
        </template>
      </template>
      <div v-else-if="!busy && !error" class="empty">暂无可见空间</div>
    </div>
  </fieldset>
</template>
<style scoped>
:global(.dialog:has(.management)) {
  width: min(680px, 94vw);
}
.management {
  border: 0;
  padding: 0;
  margin: 0;
  min-width: 0;
  color: var(--text);
  font-size: 14px;
  line-height: 1.55;
}
.bar,
.record,
.tabs {
  display: flex;
  gap: 12px;
  align-items: center;
  justify-content: space-between;
}
.bar > select,
.bar > input,
.record > div {
  flex: 1;
  min-width: 0;
}
.management input,
.management select {
  width: 100%;
  height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.management button {
  white-space: nowrap;
}
.management button:disabled {
  opacity: 0.55;
  cursor: wait;
}
.tabs {
  justify-content: flex-start;
  border-bottom: 1px solid var(--line);
  gap: 20px;
  margin: 14px 0;
  overflow: auto;
}
.tabs button {
  padding: 9px 0;
  border-bottom: 2px solid transparent;
  color: var(--muted);
}
.tabs button[aria-pressed='true'] {
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}
.record {
  padding: 14px 2px;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.record:last-child {
  border: 0;
}
.record strong,
h3 {
  color: var(--ink);
}
.record button:not(.btn) {
  padding: 7px 3px;
}
.management small,
.management p {
  display: block;
  color: var(--muted);
  margin: 5px 0;
  overflow-wrap: anywhere;
}
.empty {
  text-align: center;
  padding: 32px 0;
}
.empty button {
  margin: 10px 4px;
}
.management .dangerText {
  color: var(--danger, #ce4040);
}
.management .destructive {
  background: #bb3546;
  color: white;
}
.management .successText,
.back,
.management .link {
  color: var(--accent);
}
.management h3 {
  margin: 12px 0 6px;
  font-size: 17px;
}
.management label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
}
.context {
  padding: 10px;
  background: var(--soft);
  border-radius: 8px;
}
@media (max-width: 520px) {
  .bar,
  .record {
    flex-wrap: wrap;
    gap: 7px;
  }
  .bar > select,
  .record > div {
    flex-basis: 100%;
  }
  .tabs {
    gap: 13px;
    font-size: 13px;
  }
}
.management {
  display: grid;
  grid-template-columns: clamp(206px, 19vw, 284px) minmax(0, 1fr);
  height: 100%;
  width: 100%;
  overflow: auto;
  background: var(--bg);
  flex: 1;
}
.spaces {
  border-right: 1px solid var(--line);
  padding: 32px 16px;
  background: var(--soft);
}
.spaces h2,
.spaces button {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  font-size: 14px;
  margin-bottom: 4px;
}
.spaces button {
  justify-content: flex-start;
  width: 100%;
  border-radius: 8px;
  text-align: left;
}
.spaces button:hover,
.projectRow:hover {
  background: var(--hover);
}
.spaces hr {
  border: 0;
  border-bottom: 1px solid var(--line);
  margin: 16px 0;
}
.initial,
.tile {
  display: grid;
  place-items: center;
  flex: none;
  border-radius: 7px;
  width: 25px;
  height: 25px;
  background: var(--bg);
  border: 1px solid var(--line);
  font-weight: 600;
}
.management .chosen,
.current {
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 10%, transparent);
  font-weight: 600;
}
.directory {
  padding: 34px clamp(18px, 3vw, 54px);
  min-width: 0;
  overflow: auto;
}
.directory h1 {
  font-size: 23px;
}
.directory .tabs {
  margin: 12px 0 22px;
  gap: 24px;
}
.directory .tabs button[aria-pressed='true'] {
  box-shadow: inset 0 -2px var(--accent);
}
.layoutBtns,
.projectActions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.bar input[type='search'] {
  max-width: 320px;
  margin-left: auto;
}
.projectRecords {
  margin-top: 18px;
}
.projectRecords.cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(260px, 100%), 1fr));
  gap: 18px;
}
.projectRow {
  display: flex;
  align-items: center;
  padding: 14px;
  border-bottom: 1px solid var(--line);
  gap: 10px;
}
.cards .projectRow {
  align-items: stretch;
  flex-direction: column;
  min-height: 166px;
  border: 1px solid var(--line);
  border-radius: 12px;
  padding: 18px;
  transition:
    box-shadow 0.15s,
    border-color 0.15s;
}
.cards .projectRow:hover {
  border-color: var(--accent);
  box-shadow: 0 6px 20px #3154df0c;
}
.management .projectFace {
  display: flex;
  justify-content: flex-start;
  align-items: center;
  gap: 14px;
  flex: 1;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  min-width: 0;
}
.cards .projectFace {
  flex-direction: column;
  align-items: flex-start;
  position: relative;
}
.tile {
  width: 38px;
  height: 38px;
  background: hsl(var(--h), 68%, 49%);
  border: none;
  color: white;
  border-radius: 10px;
}
.projectFace strong {
  font-size: 16px;
}
.current {
  font-size: 12px;
  border-radius: 5px;
  padding: 3px 8px;
}
.cards .current {
  position: absolute;
  right: 0;
  top: 2px;
}
.projectActions {
  gap: 16px;
  font-size: 13px;
  color: var(--muted);
}
.projectActions button:hover {
  text-decoration: underline;
}
.management .createForm {
  max-width: 430px;
  margin: 5vh auto;
  padding: 28px;
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 14px;
  box-shadow: 0 10px 38px #18345e0d;
}
.createForm.large {
  max-width: 760px;
}
.createForm .actions {
  margin-top: 24px;
  display: flex;
  justify-content: flex-end;
  gap: 12px;
}
.createForm summary {
  margin-top: 16px;
  color: var(--muted);
  cursor: pointer;
  font-size: 13px;
}
.createForm h3 {
  font-size: 23px;
}
.choices {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
  margin: 22px 0;
}
.management .choices button {
  white-space: normal;
  display: grid;
  text-align: left;
  gap: 10px;
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 22px;
}
.choices button.chosen {
  border-color: var(--accent);
}
@media (max-width: 760px) {
  .management {
    display: block;
  }
  .spaces {
    padding: 8px;
    display: flex;
    overflow: auto;
    border-bottom: 1px solid var(--line);
  }
  .spaces h2,
  .spaces hr {
    display: none;
  }
  .spaces button {
    width: auto;
    flex: none;
  }
  .directory {
    padding: 14px;
  }
  .choices {
    grid-template-columns: 1fr;
  }
  .bar {
    flex-wrap: wrap;
  }
  .projectRow {
    flex-wrap: wrap;
  }
  .projectFace {
    min-width: 150px !important;
  }
  .management .createForm {
    padding: 16px;
    margin: 0 auto;
  }
}
.directory .tabs button {
  height: 42px;
  line-height: 1.4;
  padding: 0 2px;
}
.directory .tabs button[aria-pressed='true'] {
  border-bottom: 0;
}
.firstProject {
  grid-column: 1 / -1;
  padding: 44px 16px;
  text-align: center;
  border: 1px dashed var(--line);
  border-radius: 14px;
  background: linear-gradient(var(--soft), var(--bg));
  color: var(--accent);
}
.firstProject h3 {
  color: var(--ink);
  margin: 12px 0 6px;
}
.firstProject p {
  color: var(--muted);
  margin: 0 0 18px;
}
.spaces h2 small {
  margin-left: auto;
  color: var(--muted);
}
.spaces .spaceRow.chosen {
  border-radius: 10px;
  box-shadow: inset 3px 0 var(--accent);
}
.projectRow:has(.current) {
  border-color: var(--accent);
}

.spaceRow,
.crumbs {
  display: flex;
  align-items: center;
  min-width: 0;
  border-radius: 9px;
}
.spaceRow {
  margin-bottom: 4px;
  padding-right: 8px;
}
.spaceRow:not(.chosen):hover {
  background: var(--hover);
}
.spaces .spaceLabel {
  flex: 1;
  min-width: 0;
  margin: 0;
  padding-right: 4px;
}
.spaces .spaceLabel:hover {
  background: transparent;
}
.spaceLabel small {
  white-space: nowrap;
}
.management .more {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--muted);
  margin: 0;
  padding: 0;
  width: 28px;
  height: 28px;
  flex: none;
  border-radius: 6px;
}
.management .more:hover,
.management .more:focus-visible {
  background: var(--light);
  color: var(--accent);
  text-decoration: none;
}
.projectActions .more {
  margin-left: auto;
}
.crumbs {
  gap: 7px;
  font-size: 16px;
  color: var(--muted);
}
.crumbs .cut {
  min-width: 0;
  font-weight: 600;
  color: var(--ink);
}
.crumbs .rootCrumb {
  font-size: 14px;
}
.crumbs button:hover {
  color: var(--accent);
}
.crumbs .more {
  margin-left: -4px;
}
.directoryHead {
  flex-wrap: nowrap;
}
@media (max-width: 760px) {
  .spaceRow {
    flex: none;
    max-width: 70vw;
  }
  .spaces .spaceLabel {
    flex: 1;
  }
  .crumbs {
    gap: 4px;
    font-size: 14px;
  }
  .crumbs .rootCrumb,
  .crumbs .rootCrumb + .ic {
    display: none;
  }
  .directoryHead {
    margin-bottom: 14px;
  }
}
</style>
