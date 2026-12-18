<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useTeam } from '@/stores/team'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import InviteModal from './InviteModal.vue'
import { IS_DEMO, ROLE_MATRIX } from '@/mocks/project'
import {
  roleLabel,
  type AuditEventView,
  type ProjectMemberView,
} from '@/api/team'

/**
 * 团队与权限页：
 * - 在线模式：真实项目成员管理（列表/邀请/改角色/移除）、角色聚合与成员有效权限、审计日志分页过滤与
 *   当前页本机导出；严格按 platform capabilities（member.manage / audit.read）区分管理员与只读成员能力，
 *   无权限不发请求、不显示演示数据；服务端 404/405/501 明确提示「服务端尚未提供该接口」。
 * - 非在线演示模式：保留演示成员/角色矩阵/演示日志，但全部明确标注「演示」，不假装真实管理成功。
 */
const TABS = ['项目成员', '角色与权限', '审计日志']

const router = useRouter()
const project = useProject()
const session = useSession()
const platform = usePlatform()
const team = useTeam()
const query = ref('')
function memberName(m: ProjectMemberView) {
  return m.displayName?.replace(/[?？�]/g, '').trim() ? m.displayName : m.username
}
const filteredMembers = computed(() => team.members.filter(m =>
  [memberName(m), m.username, ...memberRoleTags(m)].join(' ').toLowerCase().includes(query.value.trim().toLowerCase())
))
const ui = useUi()

const online = computed(() => platform.isOnline)
const demo = computed(() => IS_DEMO && !online.value)
const space = ref<'demo' | 'personal'>('demo')
const tab = ref(0)

const isSelf = (userId: string): boolean => platform.user?.userId === userId

/* ---------------- 在线：加载与权限 ---------------- */

watch(
  () => [online.value, platform.projectId, platform.user?.userId ?? ''] as const,
  () => {
    tab.value = 0
    team.reset()
    if (!online.value) return
    if (!platform.projectId) return
    void team.loadOwnPermissions()
    if (online.value && platform.can('member.manage')) void team.loadMembers(true)
  },
  { immediate: true },
)

watch(
  () => team.canManageMembers,
  (can) => {
    if (!online.value || !platform.projectId) return
    if (can) void team.loadMembers(true)
    else {
      void team.loadMembers()
      void team.loadOwnPermissions()
    }
  },
)

watch(
  () => team.canReadAudit,
  (can) => {
    if (online.value && can && tab.value === 2 && !team.auditLoaded && !team.auditLoading) {
      void onAuditSearch(0)
    }
  },
)

watch(tab, (next) => {
  team.clearActionError()
  if (!online.value || !platform.projectId) return
  if (next === 0 || next === 1) {
    if (team.canManageMembers && !team.members.length && !team.membersLoading) {
      void team.loadMembers()
    }
    if (!team.canManageMembers && !team.ownPermissions && !team.ownPermissionsLoading) {
      void team.loadOwnPermissions()
    }
  }
  if (next === 2 && team.canReadAudit && !team.auditLoaded && !team.auditLoading) {
    void onAuditSearch(0)
  }
})

function openInvite(): void {
  if (!team.canManageMembers) {
    ui.toast('当前账号无成员管理权限（需要 member.manage）')
    return
  }
  team.clearActionError()
  team.actionNotice = ''
  team.contextRefreshMessage = ''
  ui.openModal({
    title: '添加成员',
    component: InviteModal,
    props: { mode: 'invite' },
  })
}

function openRole(member: ProjectMemberView): void {
  if (!team.canManageMembers) {
    ui.toast('当前账号无成员管理权限（需要 member.manage）')
    return
  }
  team.clearActionError()
  team.actionNotice = ''
  team.contextRefreshMessage = ''
  ui.openModal({
    title: '调整成员角色',
    component: InviteModal,
    props: { mode: 'role', member },
  })
}

function confirmRemove(member: ProjectMemberView): void {
  if (!team.canManageMembers) return
  if (isSelf(member.userId)) {
    ui.toast('不能在当前会话中移除自己')
    return
  }
  team.clearActionError()
  team.actionNotice = ''
  team.contextRefreshMessage = ''
  ui.openModal({
    title: '移除项目成员',
    component: ConfirmDialog,
    props: {
      message: `确认移除 ${member.displayName || member.username}（${member.username}）的项目角色绑定？`,
      details: [
        '服务端会删除该成员在本项目的角色绑定，并撤销相关会话；空间级角色不受影响。',
        '若该成员是项目最后一个管理员，服务端将拒绝移除（LAST_ADMIN 保护）。',
        '操作会写入审计日志。',
      ],
      confirmText: '移除成员',
      danger: true,
      onConfirm: () => {
        void team.removeMember(member.userId).then((res) => {
          if (res.ok) ui.toast(team.actionNotice || '成员已移除')
        })
      },
    },
  })
}

const myRoles = computed(() => {
  const member = team.members.find(m => isSelf(m.userId))
  return [...new Set((member?.roles ?? team.ownPermissions?.grants ?? []).map(r => roleLabel(r.roleCode)))]
})
const roleSummaries = computed(() => {
  const map = new Map<string, { roleCode: string; members: string[]; scopes: Set<string> }>()
  for (const member of team.members) {
    for (const role of member.roles ?? []) {
      const code = role.roleCode
      if (!code) continue
      let item = map.get(code)
      if (!item) {
        item = { roleCode: code, members: [], scopes: new Set<string>() }
        map.set(code, item)
      }
      item.members.push(member.displayName || member.username)
      item.scopes.add(role.scope === 'workspace' ? '空间' : role.scope === 'project' ? '项目' : role.scope)
    }
  }
  return [...map.values()]
    .map((x) => ({
      roleCode: x.roleCode,
      label: roleLabel(x.roleCode),
      memberCount: x.members.length,
      members: x.members,
      scopes: [...x.scopes],
    }))
    .sort((a, b) => a.roleCode.localeCompare(b.roleCode))
})

function memberRoleTags(member: ProjectMemberView): string[] {
  const roles = member.roles ?? []
  if (!roles.length) return ['无项目角色（可能仅空间级）']
  return roles.map((r) => {
    const scope = r.scope === 'project' ? '项目' : r.scope === 'workspace' ? '空间' : r.scope
    const exp = r.expiresAt ? ` 至 ${new Date(r.expiresAt).toLocaleDateString()}` : ''
    return `${scope}${roleLabel(r.roleCode)}${exp}`
  })
}

/* ---------------- 在线：审计查询 ---------------- */

const auditActor = ref('')
const auditAction = ref('')
const auditScope = ref<'current' | 'all'>('current')
const auditFrom = ref('')
const auditTo = ref('')

function toIsoOrError(
  localValue: string,
  label: string,
): { ok: true; value: string | undefined } | { ok: false; error: string } {
  const raw = localValue.trim()
  if (!raw) return { ok: true, value: undefined }
  const time = new Date(raw).getTime()
  if (!Number.isFinite(time)) return { ok: false, error: `${label}格式非法` }
  return { ok: true, value: new Date(time).toISOString() }
}

async function onAuditSearch(page = 0): Promise<void> {
  if (!team.canReadAudit) return
  const from = toIsoOrError(auditFrom.value, '开始时间')
  if (!from.ok) {
    ui.toast(from.error)
    return
  }
  const to = toIsoOrError(auditTo.value, '结束时间')
  if (!to.ok) {
    ui.toast(to.error)
    return
  }
  if (from.value && to.value && new Date(from.value).getTime() > new Date(to.value).getTime()) {
    ui.toast('开始时间不能晚于结束时间')
    return
  }
  await team.loadAudits(
    {
      projectScope: auditScope.value,
      actorId: auditActor.value.trim(),
      action: auditAction.value.trim(),
      from: from.value ?? '',
      to: to.value ?? '',
    },
    page,
  )
}

function onAuditReset(): void {
  auditActor.value = ''
  auditAction.value = ''
  auditScope.value = 'current'
  auditFrom.value = ''
  auditTo.value = ''
  void onAuditSearch(0)
}

function onAuditSizeChange(event: Event): void {
  const target = event.target as HTMLSelectElement | null
  if (!target) return
  team.setAuditSize(Number(target.value))
  void onAuditSearch(0)
}

async function onAuditNext(): Promise<void> {
  const res = await team.auditNextPage()
  if (!res.ok && res.error) ui.toast(res.error)
}

async function onAuditPrev(): Promise<void> {
  const res = await team.auditPrevPage()
  if (!res.ok && res.error) ui.toast(res.error)
}

function actorLabel(actorId: string): string {
  const found = team.members.find((m) => m.userId === actorId)
  if (!found) return actorId
  return `${found.displayName || found.username}（${found.username}）`
}

function formatTime(iso: string): string {
  const d = new Date(iso)
  if (!Number.isFinite(d.getTime())) return iso || '—'
  return d.toLocaleString()
}

async function copyTrace(item: AuditEventView): Promise<void> {
  if (!item.traceId) {
    ui.toast('该审计事件没有 traceId')
    return
  }
  const ok = await project.copyText(item.traceId)
  if (!ok) ui.toast('复制失败，请手动选择 traceId')
}

function exportAudit(format: 'csv' | 'json'): void {
  const res = team.exportAuditPage(format)
  if (!res.ok || !res.content || !res.filename) {
    ui.toast(res.error || '导出失败')
    return
  }
  const blob = new Blob([res.content], { type: res.mime || 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = res.filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
  ui.toast('已导出当前页审计日志（本机生成，非服务端导出接口）')
}

/* ---------------- 演示模式操作 ---------------- */

function openDemoInvite(): void {
  if (!session.permitted('invite')) {
    session.denied()
    return
  }
  ui.openModal({ title: '邀请演示成员', component: InviteModal, props: {} })
}

function openDemoRole(index: number): void {
  if (!session.permitted('role')) {
    session.denied()
    return
  }
  ui.openModal({ title: '调整演示角色', component: InviteModal, props: { memberIndex: index } })
}

function onConnect(): void {
  void router.push('/login')
}
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>团队与权限</h1>
        <p v-if="online" class="sub measured">
          {{ platform.currentProject?.displayName || platform.currentProject?.slug || '未选择项目' }}
          · 当前账号 {{ platform.user?.username || '—' }}
          <span v-if="myRoles.length"> · 项目角色 {{ myRoles.join('、') }}</span>

        </p>
        <p v-else-if="space === 'demo'" class="sub measured">
          演示空间 · 本地预览角色 {{ session.actingRole }} · {{ session.permitted('role') ? '可调整演示角色' : '可查看演示成员' }} <span class="badge">演示数据</span>
        </p>
        <p v-else class="sub measured">个人工作区 · 仅本机数据</p>
      </div>
      <div class="row">
        <template v-if="online">
          <button
            class="btn primary"
            type="button"
            :disabled="!team.canManageMembers || team.mutationBusy"
            :title="team.canManageMembers ? '按登录名授予项目角色' : '需要 member.manage 权限'"
            @click="openInvite"
          >
            <AppIcon name="plus" :size="16" />添加已有账号
          </button>
        </template>
        <template v-else-if="demo && space === 'demo'">
          <button
            class="btn primary"
            type="button"
            :disabled="!session.permitted('invite')"
            title="仅修改演示数据，不提交服务端"
            @click="openDemoInvite"
          >
            <AppIcon name="plus" :size="16" />演示邀请成员
          </button>
        </template>
      </div>
    </div>

    <!-- ================= 在线模式 ================= -->
    <template v-if="online">
      <div class="tabs">
        <button
          v-for="(n, i) in TABS"
          :key="n"
          :class="{ active: tab === i }"
          @click="tab = i"
        >
          {{ n }}
        </button>
      </div>

      <div v-if="!platform.projectId" class="notice">
        请先在顶部选择项目：成员、角色与审计均以项目为作用域。未选择项目时不会发起任何请求，也不会显示演示数据。
      </div>

      <template v-else>
        <PlatformErrorBox v-if="team.actionError" :info="team.actionError" />
        <div v-if="team.actionNotice" class="notice ok">{{ team.actionNotice }}</div>
        <div v-if="team.contextRefreshMessage" class="notice">{{ team.contextRefreshMessage }}</div>

        <!-- 本人有效权限（常用于无 member.manage 的只读成员） -->
        <div v-if="(tab === 0 && !team.canManageMembers) || tab === 1" class="panel">
          <div class="spread">
            <div class="row">
              <AppIcon name="users" :size="18" /><strong>本人有效权限</strong>
              <span class="sub">（{{ platform.user?.username || '当前账号' }}）</span>
            </div>
            <button
              class="btn"
              type="button"
              :disabled="team.ownPermissionsLoading"
              @click="team.loadOwnPermissions()"
            >
              刷新
            </button>
          </div>
          <div v-if="team.ownPermissionsLoading" class="sub">正在读取本人有效权限…</div>
          <div v-else-if="team.ownPermissionsUnsupported" class="notice">
            服务端尚未提供该接口（effective-permissions）。
          </div>
          <PlatformErrorBox v-else-if="team.ownPermissionsError" :info="team.ownPermissionsError" />
          <template v-else-if="team.ownPermissions">
            <div class="sub" style="margin-top: 6px">
              成员状态：{{ team.ownPermissions.state }} · 有效动作 {{ team.ownPermissions.actions.length }} 个
            </div>
            <div class="row" style="flex-wrap: wrap; margin-top: 6px">
              <span v-for="a in team.ownPermissions.actions" :key="a" class="tag mono">{{ a }}</span>
              <span v-if="!team.ownPermissions.actions.length" class="sub">无有效动作</span>
            </div>
            <div v-if="team.ownPermissions.grants.length" class="sub" style="margin-top: 8px">
              授权来源：
              <div v-for="(g, i) in team.ownPermissions.grants" :key="i" class="mono">
                {{ g.roleCode }} · {{ g.scopeType }}/{{ g.scopeId }} ·
                动作 {{ g.action }}
                <template v-if="g.expiresAt"> · 到期 {{ formatTime(g.expiresAt) }}</template>
              </div>
            </div>
          </template>
          <div v-else class="sub">选择项目并登录后可查看本人有效权限。</div>
        </div>

        <!-- 项目成员 -->
        <template v-if="tab === 0">
          <div v-if="!team.canManageMembers" class="notice">
            当前账号没有成员管理权限（需要 member.manage）：服务端不会返回项目成员列表，本页不显示演示数据。
            如需添加已有账号、调整角色或移除成员，请联系项目管理员授予权限；上方仅展示你的本人有效权限与授权来源。
          </div>
          <div v-else class="panel">
            <div class="spread">
              <div class="row">
                <AppIcon name="users" :size="18" /><strong>项目成员（{{ team.members.length }}）</strong>
              </div>
              <input v-model="query" type="search" class="field member-search" placeholder="搜索姓名、账号或角色" aria-label="搜索项目成员" />
              <button class="btn" type="button" :disabled="team.membersLoading" @click="team.loadMembers(true)">
                <AppIcon name="refresh-cw" :size="14" />刷新
              </button>
            </div>
            <div v-if="team.membersLoading" class="sub" style="margin-top: 6px">正在读取成员列表…</div>
            <div v-else-if="team.membersUnsupported" class="notice" style="margin-top: 6px">
              服务端尚未提供该接口（项目成员列表）。
              <div v-if="team.membersError" class="sub mono">
                {{ team.membersError.code }} · {{ team.membersError.message }}
              </div>
            </div>
            <PlatformErrorBox v-else-if="team.membersError" :info="team.membersError" />
            <div v-else-if="!team.members.length" class="notice" style="margin-top: 6px">
              当前项目暂无成员记录，或服务端返回空列表。
            </div>
            <p v-else-if="!filteredMembers.length" class="sub">没有匹配的成员，请修改搜索条件。</p>
            <STable v-else cls="members" :heads="['成员', '角色', '有效权限', '操作']">
              <tr v-for="m in filteredMembers" :key="m.userId">
                <td>
                  <div class="row">
                    <span class="avatar">{{ memberName(m).slice(0,1).toUpperCase() }}</span>
                    <div>
                      <strong>{{ memberName(m) }}</strong>
                      <span v-if="isSelf(m.userId)" class="self">本人</span>
                      <div class="sub"><span v-if="memberName(m) !== m.username">@{{ m.username }} · </span>
                        <span :class="{ activeMember: m.state === 'ACTIVE' }">{{ m.state === 'ACTIVE' ? '正常' : m.state === 'DISABLED' ? '已停用' : m.state }}</span>
                      </div>
                    </div>
                  </div>
                </td>
                <td>
                  <div class="row" style="flex-wrap: wrap">
                    <span v-for="(r, i) in memberRoleTags(m)" :key="i" class="tag">{{ r }}</span>
                  </div>
                </td>
                <td>
                  <details v-if="m.permissions?.length">
                    <summary>{{ m.permissions.length }} 项权限</summary>
                    <div class="sub permission-list">{{ m.permissions.join('、') }}</div>
                  </details>
                  <span v-else class="sub">暂无权限</span>
                </td>
                <td>
                  <div class="row">
                    <button
                      class="btn"
                      type="button"
                      :disabled="team.mutationBusy"
                      @click="openRole(m)"
                    >
                      调整角色
                    </button>
                    <button
                      class="btn"
                      type="button"
                      :disabled="team.mutationBusy || isSelf(m.userId)"
                      :title="isSelf(m.userId) ? '不能在当前会话移除自己' : '移除项目角色绑定'"
                      @click="confirmRemove(m)"
                    >
                      移除
                    </button>
                  </div>
                </td>
              </tr>
            </STable>
          </div>
        </template>

        <!-- 角色与权限（在线聚合，服务端当前无角色定义列表接口） -->
        <template v-else-if="tab === 1">
          <div class="notice">
            服务端当前未提供「角色定义清单」接口；以下角色标签与权限由项目成员当前生效角色 / 有效权限聚合而来，
            角色编码与作用域以服务端授权结果为准。
          </div>
          <div v-if="!team.canManageMembers" class="notice">
            需要 member.manage 权限才能查看项目成员角色汇总；上方展示你的本人有效权限。
          </div>
          <template v-else>
            <h2>项目角色分布</h2>
            <STable v-if="roleSummaries.length" :heads="['角色编码', '显示名', '作用域', '成员数', '成员']">
              <tr v-for="r in roleSummaries" :key="r.roleCode">
                <td class="mono">{{ r.roleCode }}</td>
                <td>{{ r.label }}</td>
                <td>{{ r.scopes.join('、') }}</td>
                <td>{{ r.memberCount }}</td>
                <td>{{ r.members.join('、') }}</td>
              </tr>
            </STable>
            <div v-else class="notice">暂无角色绑定数据（可能成员列表未加载或为空）。</div>
            <h2>成员有效权限</h2>
            <STable v-if="team.members.length" :heads="['成员', '当前角色', '有效动作']">
              <tr v-for="m in team.members" :key="m.userId">
                <td>
                  {{ m.displayName || m.username }}
                  <span class="sub mono">（{{ m.username }}）</span>
                </td>
                <td>
                  <span v-for="(r, i) in memberRoleTags(m)" :key="i" class="tag" style="margin-right: 4px">{{ r }}</span>
                </td>
                <td>
                  <div class="sub mono" style="word-break: break-all">
                    {{ (m.permissions || []).join(', ') || '—' }}
                  </div>
                </td>
              </tr>
            </STable>
            <div v-else class="notice">暂无成员有效权限数据。</div>
          </template>
        </template>

        <!-- 审计日志 -->
        <template v-else>
          <div v-if="!team.canReadAudit" class="notice">
            当前账号没有审计查看权限（需要 audit.read）。服务端不会向无权限账号返回审计数据；
            本页不显示演示数据。如需排查问题，请联系管理员或查看自己的有效权限。
          </div>
          <template v-else>
            <form class="panel" @submit.prevent="onAuditSearch(0)">
              <div class="row" style="flex-wrap: wrap; align-items: flex-end">
                <label>
                  项目范围
                  <select v-model="auditScope" class="field">
                    <option value="current">
                      当前项目（{{ platform.currentProject?.displayName || platform.projectId }}）
                    </option>
                    <option value="all">不限定项目（空间级，需空间审计权限）</option>
                  </select>
                </label>
                <label>
                  操作人（actorId）
                  <input
                    v-model="auditActor"
                    class="field"
                    list="audit-actors"
                    placeholder="选择成员或输入 actorId"
                    autocomplete="off"
                  />
                  <datalist id="audit-actors">
                    <option v-for="m in team.members" :key="m.userId" :value="m.userId">
                      {{ m.displayName || m.username }}（{{ m.username }}）
                    </option>
                  </datalist>
                </label>
                <label>
                  动作
                  <input
                    v-model="auditAction"
                    class="field"
                    list="audit-action-codes"
                    placeholder="如 member.update"
                    autocomplete="off"
                  />
                  <datalist id="audit-action-codes">
                    <option v-for="a in team.auditActionSuggestions" :key="a" :value="a"></option>
                  </datalist>
                </label>
                <label>
                  开始时间
                  <input v-model="auditFrom" class="field" type="datetime-local" />
                </label>
                <label>
                  结束时间
                  <input v-model="auditTo" class="field" type="datetime-local" />
                </label>
                <div class="row">
                  <button class="btn primary" type="submit" :disabled="team.auditLoading">
                    <AppIcon name="search" :size="14" />查询
                  </button>
                  <button class="btn" type="button" :disabled="team.auditLoading" @click="onAuditReset">
                    重置筛选
                  </button>
                </div>
              </div>
              <div class="spread sub" style="margin-top: 8px; flex-wrap: wrap">
                <span>时间按本机时区输入，提交时转换为 UTC Instant；分页大小</span>
                <select :value="team.auditSize" class="field" @change="onAuditSizeChange">
                  <option :value="20">20</option>
                  <option :value="50">50</option>
                  <option :value="100">100</option>
                </select>
                <span class="row">
                  <button
                    class="btn"
                    type="button"
                    :disabled="!team.auditLoaded || !team.auditItems.length"
                    title="本机生成当前页 CSV（服务端未提供导出接口）"
                    @click="exportAudit('csv')"
                  >
                    <AppIcon name="download" :size="14" />导出当前页 CSV
                  </button>
                  <button
                    class="btn"
                    type="button"
                    :disabled="!team.auditLoaded || !team.auditItems.length"
                    title="本机生成当前页 JSON（服务端未提供导出接口）"
                    @click="exportAudit('json')"
                  >
                    导出当前页 JSON
                  </button>
                </span>
              </div>
              <p class="sub" style="margin: 6px 0 0">
                导出受 audit.read 权限约束，仅导出当前查询页已加载数据（本机生成，非服务端导出端点）。
              </p>
            </form>

            <div v-if="team.auditForbidden" class="notice">
              当前账号无审计查看权限（服务端返回 403）。
            </div>
            <div v-else-if="team.auditUnsupported" class="notice">
              服务端尚未提供该接口（审计查询）。
              <div v-if="team.auditError" class="sub mono">
                {{ team.auditError.code }} · {{ team.auditError.message }}
              </div>
            </div>
            <PlatformErrorBox v-else-if="team.auditError" :info="team.auditError" />

            <div v-if="team.auditLoading" class="sub">正在查询审计日志…</div>
            <template v-else>
              <STable
                v-if="team.auditItems.length"
                :heads="['时间', '操作人', '动作', '资源', '结论', '原因码', 'traceId']"
              >
                <tr v-for="item in team.auditItems" :key="item.eventId">
                  <td>{{ formatTime(item.createdAt) }}</td>
                  <td>
                    <div>{{ actorLabel(item.actorId) }}</div>
                    <div class="sub mono">{{ item.actorId }}</div>
                  </td>
                  <td class="mono">{{ item.action }}</td>
                  <td>
                    <div>{{ item.resourceType || '—' }}</div>
                    <div class="sub mono">{{ item.resourceId || '' }}</div>
                  </td>
                  <td>
                    <span v-if="item.decision === 'ALLOW'" class="tag">ALLOW</span>
                    <span v-else class="badge">{{ item.decision || '—' }}</span>
                  </td>
                  <td class="mono">{{ item.reasonCode || '—' }}</td>
                  <td>
                    <div class="row">
                      <span class="mono sub" style="word-break: break-all">{{
                        item.traceId ? item.traceId.slice(0, 12) + (item.traceId.length > 12 ? '…' : '') : '—'
                      }}</span>
                      <button
                        v-if="item.traceId"
                        class="link"
                        type="button"
                        title="复制完整 traceId"
                        @click="copyTrace(item)"
                      >
                        <AppIcon name="copy" :size="14" />
                      </button>
                    </div>
                  </td>
                </tr>
              </STable>
              <div v-else-if="team.auditLoaded" class="notice">没有符合条件的审计事件。</div>

              <div v-if="team.auditLoaded" class="spread sub" style="margin-top: 8px; flex-wrap: wrap">
                <span>
                  共 {{ team.auditTotal }} 条 · 第 {{ team.auditPage + 1 }} / {{ team.auditPageCount }} 页
                </span>
                <div class="row">
                  <button
                    class="btn"
                    type="button"
                    :disabled="team.auditLoading || team.auditPage <= 0"
                    @click="onAuditPrev"
                  >
                    <AppIcon name="chevron-left" :size="14" />上一页
                  </button>
                  <button
                    class="btn"
                    type="button"
                    :disabled="team.auditLoading || team.auditPage + 1 >= team.auditPageCount"
                    @click="onAuditNext"
                  >
                    下一页<AppIcon name="chevron-right" :size="14" />
                  </button>
                </div>
              </div>
            </template>
          </template>
        </template>
      </template>
    </template>

    <!-- ================= 非在线：演示空间 / 个人工作区 ================= -->
    <template v-else-if="demo">
      <div class="segment" role="tablist" aria-label="视图空间切换">
        <button :class="{ active: space === 'demo' }" @click="space = 'demo'">演示空间</button>
        <button :class="{ active: space === 'personal' }" @click="space = 'personal'">
          个人工作区
        </button>
      </div>

      <template v-if="space === 'demo'">
        <div class="notice">
          以下成员、角色矩阵与审计日志均为本地演示数据：操作仅修改演示状态，不会提交服务端，也不代表真实授权结果。
        </div>
        <div class="tabs">
          <button
            v-for="(n, i) in TABS"
            :key="n"
            :class="{ active: tab === i }"
            @click="tab = i"
          >
            {{ n }}
          </button>
        </div>

        <!-- 演示成员 -->
        <template v-if="tab === 0">
          <STable :heads="['成员', '邮箱', '角色', '操作']">
            <tr v-for="(m, i) in project.members" :key="m[1]">
              <td>
                {{ m[0] }}
                <span class="badge">演示</span>
              </td>
              <td>{{ m[1] }}</td>
              <td>{{ m[2] }}</td>
              <td>
                <button
                  class="btn"
                  type="button"
                  :disabled="!session.permitted('role')"
                  title="仅修改演示数据"
                  @click="openDemoRole(i)"
                >
                  演示调整角色
                </button>
              </td>
            </tr>
          </STable>
          <div class="notice">
            演示模式不提供真实移除接口调用；移除、邀请、改角色后的真实权限请登录后在在线模式操作。
          </div>
        </template>

        <!-- 演示角色矩阵 -->
        <template v-else-if="tab === 1">
          <div class="spread">
            <h2>角色权限矩阵</h2>
            <span class="badge">演示数据</span>
          </div>
          <STable :heads="['角色', '编辑接口', '调试', '发布文档', '管理成员']">
            <tr v-for="r in ROLE_MATRIX" :key="r[0]">
              <td>{{ r[0] }}</td>
              <td>{{ r[1] }}</td>
              <td>{{ r[2] }}</td>
              <td>{{ r[3] }}</td>
              <td>{{ r[4] }}</td>
            </tr>
          </STable>
          <div class="notice">以上为演示角色矩阵；在线模式请以服务端 capabilities 与成员有效权限为准。</div>
        </template>

        <!-- 演示审计 -->
        <template v-else>
          <div class="spread">
            <h2>审计日志</h2>
            <span class="badge">演示数据</span>
          </div>
          <div class="panel">
            <div v-for="(line, i) in project.audit" :key="i" class="sub" style="padding: 4px 0">
              {{ line }}
            </div>
            <div v-if="!project.audit.length" class="sub">暂无演示日志</div>
          </div>
          <div class="notice">
            演示日志不支持真实分页、过滤与导出；在线模式连接服务端后可查询真实审计并复制 traceId。
          </div>
        </template>
      </template>

      <div v-else class="panel">
        <div class="row"><AppIcon name="users" :size="18" /><strong>个人工作区</strong></div>
        <p class="sub measured">
          登录后管理真实团队成员、角色与审计。当前你是唯一成员，演示成员与审计数据仅作界面预览。
        </p>
        <button class="btn primary" @click="onConnect">
          <AppIcon name="link" :size="16" />连接团队
        </button>
      </div>
    </template>
  </article>
</template>

<style scoped>
.member-search { width: min(240px, 45%); margin-left: auto; }
.spread:has(.member-search) { gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.avatar { display: grid; place-items: center; width: 36px; height: 36px; border-radius: 50%; background: #e8eeff; color: #3455c9; font-weight: 700; }
.self { font-size: 12px; margin-left: 8px; color: #395dda; }
.activeMember { color: #09805e; }
.activeMember::before { content: '● '; font-size: 10px; }
:deep(.members) { min-width: 670px; }
:deep(.members td) { padding: 16px 14px; }
:deep(.members th) { padding: 10px 14px; }
summary { cursor: pointer; color: #395dda; }
.permission-list { max-width: 240px; overflow-wrap: anywhere; margin-top: 8px; }
</style>
