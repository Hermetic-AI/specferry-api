<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { compareHandoff } from '@/utils/handoff'
import { getApiBase } from '@/api/http'
import { useRouter } from 'vue-router'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useSync } from '@/stores/sync'
import { useUi } from '@/stores/ui'
import { useWorkspace } from '@/stores/workspace'
import { desktopApi } from '@/desktop'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import SyncConflictModal from './SyncConflictModal.vue'
import { CHANGE_ROWS, IS_DEMO, SCAN_DIFF_ROWS } from '@/mocks/project'
import { shortDigest } from '@/utils/merge3'
import type { SyncBinding, SyncPlanChange } from '@/api/sync'

/**
 * 版本与同步页：
 * - 桌面端在线：真实 Git 双向同步链路（绑定管理 / plan 预览 / 三方合并冲突 / 本地落盘 + Git 快进 + ACK / 恢复与放弃）；
 * - 网页端在线：只读展示当前协作线同步状态与说明，不操作本机 Git、不伪造同步完成；
 * - 本地未登录：演示空间（明确标注演示，移除了模拟同步入口）与个人工作区引导。
 */
const TABS = ['Git 双向同步', '代码生成文档', '版本记录']

const router = useRouter()
const project = useProject()
const session = useSession()
const platform = usePlatform()
const sync = useSync()
const ui = useUi()
const workspace = useWorkspace()

const isDesktop = computed(() => !!desktopApi())
const online = computed(() => platform.isOnline)
const mode = computed<'desktop' | 'web' | 'local'>(() => {
  if (online.value) return isDesktop.value ? 'desktop' : 'web'
  return 'local'
})
const demo = computed(() => IS_DEMO && !online.value)
const space = ref<'demo' | 'personal'>('demo')

const canSync = computed(() => online.value && platform.can('project.sync'))

const handoff = ref('')
const handoffResult = ref('')
const checking = ref(false)
watch([() => platform.projectId, () => platform.lineId, () => platform.currentLine?.rev,
  () => platform.user?.userId, handoff], () => { handoffResult.value = '' }, {flush:'sync'})

function instanceUrl() {
  const url = new URL(getApiBase(),location.href)
  return url.origin + url.pathname.replace(/\/+$/, '')
}

async function reviewHandoff(copy: boolean) {
  if (checking.value || !platform.currentLine) return
  checking.value = true
  const projectId = platform.projectId
  const lineId = platform.lineId
  const instance = instanceUrl()
  try {
    const latest = await platform.refreshLines()
    if (!latest.ok || platform.projectId !== projectId || platform.lineId !== lineId || instance !== instanceUrl()) {
      handoffResult.value = '无法核对当前协作线，请刷新后重试'
      return
    }
    const line = latest.lines.find(l=>l.lineId===lineId)
    if (!line) { handoffResult.value = '当前协作线不可用'; return }
    const summary = {instance, projectId, project:platform.currentProject?.displayName, lineId,
      line:line.name,rev:line.rev,rootHash:line.rootHash}
    if (copy) {
      handoff.value = JSON.stringify(summary)
      try {
        await navigator.clipboard.writeText(handoff.value)
        handoffResult.value = '已复制，请在桌面端同步页粘贴核对'
      } catch { handoffResult.value = '无法访问剪贴板，请手动复制下方摘要' }
      return
    }
    handoffResult.value = compareHandoff(handoff.value, summary)
  } catch { handoffResult.value = '无法核对，请检查交接摘要及连接状态' }
  finally { checking.value = false }
}

const newRef = ref('refs/heads/main')
const newSubdir = ref('')

const STEP_LABELS: Record<string, string> = {
  idle: '空闲',
  planning: '正在生成计划',
  'merge-conflict': '待解决冲突',
  ready: '待应用',
  applying: '正在提交 apply',
  'apply-unknown': 'apply 结果未知（待核对）',
  'db-applied': '服务端已落库（待本地生效与 ACK）',
  'local-written': '本地已写入（待 Git 快进）',
  'git-done': 'Git 已快进（待 ACK）',
  'ack-unknown': 'ACK 结果未知（待核对）',
  acked: '本次同步已完成',
  'base-expired': '基线已过期（需重新 plan）',
  failed: '失败 / 待处理',
}

const stepLabel = computed(() => STEP_LABELS[sync.step] ?? sync.step)

const applyBlockReason = computed(() => {
  if (!online.value) return '请先连接团队服务并登录'
  if (!canSync.value) return '当前账号无 project.sync 权限'
  if (sync.hasPendingRun) return '存在未完成同步 run，请先「核对并继续」或放弃该 run'
  if (sync.baseExpired) return '同步基线已过期，请重新生成计划'
  if (sync.conflicts.length > 0 && sync.unresolvedCount > 0) {
    return `仍有 ${sync.unresolvedCount} 项冲突未解决，请先解决冲突`
  }
  if (sync.step === 'acked') return '本次同步已完成，如需继续请重新生成计划'
  if (!sync.applyReady) return '请先生成同步计划'
  if (!workspace.root || workspace.status !== 'valid') return '请先打开本地工作区'
  if (workspace.conflict?.open) return '本地工作区存在未解决冲突，请先处理'
  if (!sync.gitInfo.available) return sync.gitInfo.error || '桌面端 Git 桥接不可用'
  if (sync.gitInfo.loading) return '正在检查本地 Git 状态…'
  if (!sync.gitInfo.repoReady) return sync.gitInfo.error || '本地工作区不是 Git 仓库或尚无提交'
  if (sync.gitInfo.dirty) return '本地 Git 工作树有未提交修改，请先提交或清理后再应用（可继续预览）'
  return ''
})

const canApplyNow = computed(() => applyBlockReason.value === '' && !sync.busy)

const pendingRunHint = computed(() => {
  const step = sync.step
  switch (step) {
    case 'applying':
    case 'apply-unknown':
      return 'apply 请求可能已到达服务端。点击「核对服务端状态」或「核对并继续」会先查询 run：PLANNED 时以相同输入重试，DB_APPLIED/ACKED 不重复写入。'
    case 'db-applied':
      return '服务端已落库但本地尚未完成写入 / Git 快进 / ACK。继续恢复会跳过 apply，只补做本地步骤。'
    case 'local-written':
    case 'git-done':
      return '本机已写入合并结果，但 Git 快进或 ACK 尚未完成。继续恢复不会重复写入或 apply。'
    case 'ack-unknown':
      return 'ACK 结果未知。继续恢复会先查询服务端 run：ACKED 时不再重复确认；DB_APPLIED 时以相同参数幂等重试 ACK。'
    case 'failed':
      return '服务端可能已落库该 run（例如摘要不一致或 ACK 被拒）。可先核对状态；如无法安全继续，请放弃 run 后重新生成计划。'
    default:
      return '检测到未完成的同步 run，可先核对服务端状态再继续。'
  }
})

const workspaceLabel = computed(() => {
  if (!workspace.root) return '未打开本地工作区'
  return `${workspace.root}（${workspace.status || '未知'}）`
})

const runSummary = computed(() => {
  const r = sync.run
  if (!r) return null
  return {
    runId: r.runId,
    remoteState: r.remoteState || '未核对',
    serverRev: r.serverResult?.rev,
    serverRoot: r.serverResult?.rootHash,
    localWritten: !!r.localWritten,
    gitDone: !!r.gitDone,
    resultHead: r.resultHead || '',
    hasAckRequest: !!r.ackRequest,
  }
})

function changeTitle(change: SyncPlanChange): string {
  const payload = change.payload
  if (!change.deleted && payload && typeof payload === 'object') {
    const contract = payload.contract
    if (contract && typeof contract === 'object' && !Array.isArray(contract)) {
      const c = contract as Record<string, unknown>
      if (typeof c.method === 'string' && typeof c.path === 'string') {
        return `${c.method} ${c.path}`
      }
    }
    const manual = payload.manual
    if (manual && typeof manual === 'object' && !Array.isArray(manual)) {
      const m = manual as Record<string, unknown>
      if (typeof m.summary === 'string' && m.summary) return m.summary
    }
    if (typeof payload.name === 'string' && payload.name) return payload.name
  }
  return change.objectId
}

function changeKindLabel(change: SyncPlanChange): string {
  return `${change.kind || 'object'}${change.parentId ? ' · 子对象' : ''}`
}

function uploadTitle(change: { op: string; id?: string; object?: Record<string, unknown> }): string {
  if (change.op === 'delete') return change.id || '—'
  const obj = change.object
  if (obj) {
    const contract = obj.contract
    if (contract && typeof contract === 'object' && !Array.isArray(contract)) {
      const c = contract as Record<string, unknown>
      if (typeof c.method === 'string' && typeof c.path === 'string') {
        return `${c.method} ${c.path}`
      }
    }
    if (typeof obj.name === 'string') return obj.name
    if (typeof obj.id === 'string') return obj.id
  }
  return '—'
}

/* ---------------- 生命周期 ---------------- */

onMounted(() => {
  project.view = 0
  void sync.refreshGitInfo()
})

watch(
  () => [
    platform.projectId,
    platform.lineId,
    platform.user?.userId ?? '',
    platform.isOnline,
    isDesktop.value,
    canSync.value,
  ],
  () => {
    if (mode.value === 'desktop' && canSync.value && platform.projectId && platform.lineId) {
      void sync.initialize(platform.projectId, platform.lineId)
    } else if (mode.value !== 'desktop' || !canSync.value) {
      sync.reset()
    }
  },
  { immediate: true },
)

watch(
  () => [workspace.root, workspace.status],
  () => {
    if (mode.value === 'desktop') void sync.refreshGitInfo()
  },
)

/* ---------------- 操作 ---------------- */

async function onOpenWorkspace(): Promise<void> {
  if (!isDesktop.value) {
    ui.toast('打开本地工作区需要桌面客户端')
    return
  }
  const ok = await workspace.open()
  if (ok) {
    await sync.refreshGitInfo()
    ui.toast('本地工作区已打开')
  } else if (workspace.errors.length) {
    ui.toast(workspace.errors[0] ?? '打开本地工作区失败')
  }
}

async function onRefreshBindings(): Promise<void> {
  await sync.loadBindings()
  await sync.refreshGitInfo()
}

async function onCreateBinding(): Promise<void> {
  if (sync.busy) return
  const res = await sync.createBinding(newRef.value, newSubdir.value)
  if (res.ok) ui.toast('同步绑定已建立')
}

function onDisableBinding(binding: SyncBinding): void {
  if (!binding.bindingId) return
  ui.openModal({
    title: '禁用同步绑定',
    component: ConfirmDialog,
    props: {
      message: `确认禁用绑定 ${binding.ref}${binding.subdir ? ' / ' + binding.subdir : ''}？`,
      details: [
        '禁用后该绑定的 plan / apply / ack 会被服务端以 BASE_EXPIRED 拒绝。',
        '不会删除本地工作区文件与已保存的同步快照；如需继续同步需重新建立绑定。',
      ],
      confirmText: '禁用绑定',
      danger: true,
      onConfirm: () => {
        void sync.disableBinding(binding.bindingId as string).then((r) => {
          if (r.ok) ui.toast('绑定已禁用')
        })
      },
    },
  })
}

function openConflictModal(): void {
  if (!sync.conflicts.length) return
  ui.openModal('解决同步冲突', SyncConflictModal)
}

async function onPreparePlan(): Promise<void> {
  if (sync.busy) return
  const res = await sync.preparePlan()
  if (res.ok && (res.conflictCount ?? 0) > 0) {
    openConflictModal()
  } else if (res.ok) {
    ui.toast(sync.lastMessage || '同步计划已生成')
  }
}

async function onApply(): Promise<void> {
  if (sync.busy) return
  if (applyBlockReason.value) {
    ui.toast(applyBlockReason.value)
    return
  }
  const res = await sync.applyAndComplete()
  if (res.ok) ui.toast(sync.lastMessage || '同步完成')
}

async function onReconcile(): Promise<void> {
  const res = await sync.reconcilePendingRun()
  if (res.ok) ui.toast(`服务端 run 状态：${res.state || '已核对'}`)
}

async function onResume(): Promise<void> {
  if (sync.busy) return
  const res = await sync.resumePendingRun()
  if (res.ok) ui.toast(sync.lastMessage || '同步恢复完成')
}

function onAbandon(): void {
  const hasRun = !!sync.run?.runId
  const localTouched = !!sync.run?.localWritten || !!sync.run?.gitDone
  const details = hasRun
    ? [
        '放弃仅将服务端 run 标记为 ABANDONED，阻止后续 ACK；不会撤销服务端已落库的版本。',
        localTouched
          ? '不会回滚本机已写入的同步快照与本地工作区文件改动；绑定基线不会推进。'
          : '绑定基线不会推进，本机同步快照保持不变。',
        '放弃后可重新生成同步计划继续同步（可能与已落库版本产生冲突）。',
      ]
    : ['尚未向服务端提交 apply，也未写入本地工作区；仅清除本地待应用的计划与冲突选择。']
  ui.openModal({
    title: hasRun ? '放弃未完成同步 run' : '放弃本次同步计划',
    component: ConfirmDialog,
    props: {
      message: hasRun
        ? `确认放弃 run ${sync.run?.runId}？`
        : '确认放弃当前待应用的同步计划？',
      details,
      confirmText: '确认放弃',
      danger: true,
      onConfirm: () => {
        void sync.abandonRun().then((r) => {
          if (r.ok) ui.toast('已放弃本次同步')
        })
      },
    },
  })
}

function onGoFormats(): void {
  if (!project.guard('go:formats')) return
  router.push('/formats')
}

function onConnect(): void {
  void router.push('/login')
}
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>版本与同步</h1>
        <p v-if="online" class="sub measured">
          {{ platform.currentProject?.displayName || platform.currentProject?.slug || '未选择项目' }} /
          {{ platform.currentLine?.name || '未选择协作线' }}
          <template v-if="platform.currentLine">
            · 协作版本 r{{ platform.currentLine.rev }} · root {{ shortDigest(platform.currentLine.rootHash) }}
          </template>
          <span class="badge">{{ mode === 'desktop' ? '桌面端在线' : '网页端只读' }}</span>
        </p>
        <p v-else-if="space === 'demo'" class="sub measured">
          订单中心 / main · 协作版本 r{{ project.revision }}
          <span class="badge">演示协作数据</span>
        </p>
        <p v-else class="sub measured">个人工作区 · 仅本机数据，未连接团队</p>
      </div>
      <div class="row">
        <button
          v-if="session.permitted('go:formats')"
          class="btn"
          title="导入 / 导出"
          @click="onGoFormats"
        >
          <AppIcon name="arrow-left-right" :size="16" />导入 / 导出
        </button>
      </div>
    </div>

    <details v-if="online" class="panel">
      <summary>Git 交接 · {{ isDesktop ? '核对网页端摘要' : '复制到桌面端' }}</summary>
      <p class="sub">核对服务地址、项目、协作线与最新版本。不会自动切换或应用变更。</p>
      <textarea v-if="isDesktop || handoff" class="field" rows="3" v-model="handoff" :readonly="!isDesktop" placeholder="粘贴网页端交接摘要"></textarea>
      <button class="btn" :disabled="checking || !platform.currentLine || (isDesktop && !handoff.trim())" @click="reviewHandoff(!isDesktop)">{{ isDesktop ? '核对交接摘要' : '复制交接摘要' }}</button>
      <p role="status">{{ handoffResult }}</p>
    </details>

    <!-- ================= 网页端在线：仅展示同步状态与只读说明 ================= -->
    <template v-if="mode === 'web'">
      <div class="notice">
        Git 双向同步需要在桌面端运行并打开已授权的本地工作区；网页端无法读写本机 Git 与工作区文件，
        因此仅展示当前协作线的同步状态，不提供绑定/计划/应用/ACK 操作，也不会显示或提交模拟同步结果。
      </div>
      <div class="panel">
        <div class="spread">
          <div class="row"><AppIcon name="cloud" :size="18" /><strong>Web 协作库状态</strong></div>
          <span class="badge">只读</span>
        </div>
        <div class="spread sub">
          <span>项目：{{ platform.currentProject?.displayName || platform.currentProject?.slug || '未选择' }}</span>
          <span>协作线：{{ platform.currentLine?.name || '未选择' }}</span>
          <span>版本：r{{ platform.currentLine?.rev ?? '—' }}</span>
          <span class="mono">root：{{ platform.currentLine?.rootHash || '—' }}</span>
        </div>
        <p class="sub measured" style="margin-top: 8px">
          当前账号同步能力：
          <span class="tag">{{ canSync ? '拥有 project.sync 权限' : '无 project.sync 权限' }}</span>
          · 请在桌面端打开本地工作区后执行 Git 同步。
        </p>
      </div>
    </template>

    <!-- ================= 桌面端在线：真实 Git 双向同步链路 ================= -->
    <template v-else-if="mode === 'desktop'">
      <div v-if="!canSync" class="notice">
        当前账号没有 project.sync 权限，无法查看或执行 Git 同步绑定与计划；请联系项目管理员授权，或切换到有权限的账号。
      </div>

      <template v-else>
        <!-- 本地工作区与 Git 状态 -->
        <div class="panel">
          <div class="spread">
            <div class="row">
              <AppIcon name="folder-git-2" :size="18" /><strong>本地工作区与 Git</strong>
            </div>
            <div class="row">
              <button class="btn" type="button" :disabled="workspace.syncing" @click="onOpenWorkspace">
                {{ workspace.root ? '切换/重新打开工作区' : '打开本地工作区' }}
              </button>
              <button class="btn" type="button" :disabled="sync.gitInfo.loading" @click="sync.refreshGitInfo()">
                刷新 Git 状态
              </button>
            </div>
          </div>
          <div class="sub measured" style="margin-top: 6px">
            工作区：<code>{{ workspaceLabel }}</code>
          </div>
          <div v-if="sync.gitInfo.loading" class="sub">正在检查 Git…</div>
          <template v-else>
            <div v-if="!sync.gitInfo.available" class="notice">
              {{ sync.gitInfo.error || '桌面端 Git 桥接不可用' }}
            </div>
            <template v-else>
              <div class="spread sub" style="margin-top: 6px; flex-wrap: wrap">
                <span>Git {{ sync.gitInfo.version || '未知版本' }}</span>
                <span>分支：{{ sync.gitInfo.branch || '—' }}</span>
                <span class="mono">HEAD：{{ sync.gitInfo.head ? shortDigest(sync.gitInfo.head, 16) : '—' }}</span>
                <span>
                  工作树：
                  <span v-if="!sync.gitInfo.repoReady" class="badge">仓库未就绪</span>
                  <span v-else-if="sync.gitInfo.dirty" class="badge">有未提交修改</span>
                  <span v-else class="tag">干净</span>
                </span>
              </div>
              <div v-if="sync.gitInfo.error" class="notice" style="margin-top: 6px">
                {{ sync.gitInfo.error }}
              </div>
              <pre v-else-if="sync.gitInfo.dirty" class="git-status">{{ sync.gitInfo.statusText }}</pre>
              <p v-if="workspace.conflict?.open" class="notice" style="margin-top: 6px">
                本地工作区存在未解决冲突，请先在设置中处理工作区冲突后再生成/应用同步。
              </p>
            </template>
          </template>
        </div>

        <!-- 绑定管理 -->
        <div class="panel">
          <div class="spread">
            <div class="row"><AppIcon name="git-branch" :size="18" /><strong>同步绑定</strong></div>
            <button class="btn" type="button" :disabled="sync.bindingsLoading" @click="onRefreshBindings">
              刷新绑定
            </button>
          </div>
          <PlatformErrorBox v-if="sync.bindingsError" :info="sync.bindingsError" />
          <div v-if="sync.bindingsLoading" class="sub">正在读取绑定…</div>
          <div v-else-if="!sync.bindings.length" class="notice" style="margin-top: 6px">
            当前协作线尚未建立同步绑定。填写 Git 引用后点击「建立绑定」。
          </div>
          <div v-else class="binding-list">
            <label
              v-for="b in sync.bindings"
              :key="b.bindingId || b.ref + b.subdir"
              class="binding-item"
              :class="{ disabled: b.disabled, active: sync.selectedBindingId === b.bindingId }"
            >
              <input
                type="radio"
                name="sync-binding"
                :checked="sync.selectedBindingId === b.bindingId"
                :disabled="!!b.disabled || !b.bindingId || sync.busy || sync.hasPendingRun"
                @change="b.bindingId && sync.selectBinding(b.bindingId)"
              />
              <div class="binding-main">
                <div class="row">
                  <strong>{{ b.ref }}</strong>
                  <span v-if="b.subdir" class="tag">子目录 {{ b.subdir }}</span>
                  <span v-if="b.disabled" class="badge">已禁用</span>
                </div>
                <div class="sub mono">
                  base r{{ b.baseRev }} · {{ shortDigest(b.baseRoot) }} · generation {{ b.generation }}
                  · baseHead {{ b.baseHead ? shortDigest(b.baseHead, 12) : '—' }}
                </div>
              </div>
              <button
                v-if="!b.disabled && b.bindingId"
                type="button"
                class="link"
                @click.prevent="onDisableBinding(b)"
              >
                禁用
              </button>
            </label>
          </div>
          <div class="row" style="margin-top: 10px; flex-wrap: wrap; align-items: flex-end">
            <label>
              Git 引用
              <input v-model="newRef" class="field" placeholder="refs/heads/main" />
            </label>
            <label>
              仓库子目录（可空）
              <input v-model="newSubdir" class="field" placeholder="如 apis（空表示整个仓库）" />
            </label>
            <button
              class="btn primary"
              type="button"
              :disabled="sync.busy || !newRef.trim()"
              @click="onCreateBinding"
            >
              建立绑定
            </button>
          </div>
        </div>

        <!-- 同步计划与冲突 -->
        <div class="panel">
          <div class="spread">
            <div class="row">
              <AppIcon name="refresh-cw" :size="18" /><strong>同步计划与三方合并</strong>
              <span class="tag">状态：{{ stepLabel }}</span>
            </div>
            <div class="row">
              <button
                class="btn"
                type="button"
                :disabled="sync.busy || !sync.selectedBinding || sync.hasPendingRun"
                @click="onPreparePlan"
              >
                生成同步计划
              </button>
              <button
                v-if="sync.plan || sync.conflicts.length || sync.run"
                class="btn"
                type="button"
                :disabled="sync.busy"
                title="放弃本次计划/run"
                @click="onAbandon"
              >
                放弃本次同步
              </button>
              <button
                v-if="!sync.hasPendingRun"
                class="btn primary"
                type="button"
                :disabled="sync.busy || !canApplyNow || !sync.applyReady"
                :title="applyBlockReason || '应用并完成同步'"
                @click="onApply"
              >
                应用并完成同步
              </button>
            </div>
          </div>

          <div v-if="mode === 'desktop' && workspace.ready === false" class="notice" style="margin-top: 8px">
            尚未打开本地工作区：可生成计划预览，但应用前必须打开工作区并确保 Git 仓库就绪。
          </div>
          <div
            v-if="applyBlockReason && (sync.plan || sync.step === 'merge-conflict') && !sync.hasPendingRun"
            class="sub"
            style="margin-top: 6px"
          >
            应用前置条件：{{ applyBlockReason }}
          </div>

          <div v-if="sync.baseExpired" class="notice" style="margin-top: 8px" role="alert">
            同步基线已过期（BASE_EXPIRED）：绑定基线/代次/计划令牌或绑定状态已变化。本地同步快照已保留，
            请确认绑定未被禁用后点击「生成同步计划」重新 plan；如绑定已禁用需重新建立绑定。
          </div>
          <PlatformErrorBox v-if="sync.error" :info="sync.error" />
          <div v-if="sync.storageError" class="notice" style="margin-top: 6px">{{ sync.storageError }}</div>
          <div v-if="sync.lastMessage" class="notice" style="margin-top: 6px">{{ sync.lastMessage }}</div>

          <!-- 计划摘要 -->
          <template v-if="sync.plan">
            <div class="syncContext">
              <strong>{{ workspaceLabel }} · {{ sync.selectedBinding?.ref }} / {{ sync.selectedBinding?.subdir || '根目录' }}</strong>
              <div>绑定 {{ sync.plan.bindingId }} · {{ platform.currentProject?.displayName || platform.projectId }} / {{ platform.currentLine?.name || platform.lineId }}</div>
              <div>基准 r{{ sync.plan.baseRev }} → 远端目标 r{{ sync.plan.remoteRev }}</div>
            </div>
            <div class="spread sub" style="margin-top: 10px; flex-wrap: wrap">
              <span>基线 r{{ sync.plan.baseRev }}（{{ shortDigest(sync.plan.baseRoot) }}）</span>
              <span>远端 r{{ sync.plan.remoteRev }}（{{ shortDigest(sync.plan.remoteRoot) }}）</span>
              <span>代次 {{ sync.plan.generation }}</span>
              <span class="mono">planToken {{ shortDigest(sync.plan.planToken) }}</span>
              <span>远端变更 {{ sync.plan.changes.length }} 项</span>
              <span>本地上行 {{ sync.changesToUpload.length }} 项</span>
              <span v-if="sync.resultRoot" class="mono">合并根摘要 {{ shortDigest(sync.resultRoot) }}</span>
            </div>
            <div class="sub" style="margin-top: 4px">
              本地同步快照相对基线改动：{{ sync.localChangeCount }} 项
              <template v-if="sync.ours"> · 本地快照对象 {{ Object.keys(sync.ours).length }} 个</template>
            </div>

            <h2 style="margin-top: 10px">远端差量（BASE → THEIRS）</h2>
            <STable v-if="sync.plan.changes.length" :heads="['对象', '种类', '变更', '摘要']">
              <tr v-for="c in sync.plan.changes" :key="c.objectId">
                <td>
                  <div>{{ changeTitle(c) }}</div>
                  <div class="sub mono">{{ c.objectId }}</div>
                </td>
                <td>{{ changeKindLabel(c) }}</td>
                <td>
                  <span v-if="c.deleted" class="badge">远端删除（墓碑）</span>
                  <span v-else class="tag">远端写入 / 更新</span>
                </td>
                <td class="mono">{{ shortDigest(c.digest) }}</td>
              </tr>
            </STable>
            <div v-else class="notice ok">远端与基线一致，无下行变更。</div>
          </template>

          <!-- 冲突 -->
          <template v-if="sync.conflicts.length">
            <div class="notice" style="margin-top: 10px">
              发现 {{ sync.conflicts.length }} 项冲突，已解决 {{ sync.resolvedConflictCount }} 项，未解决
              {{ sync.unresolvedCount }} 项。请在应用前逐项或批量选择保留本地 / 采用远端 / 手动编辑。
              <div style="margin-top: 6px">
                <button class="btn primary" type="button" @click="openConflictModal">解决冲突</button>
              </div>
              <ul style="margin: 8px 0 0 18px; padding: 0">
                <li v-for="c in sync.conflicts.slice(0, 8)" :key="c.key">
                  <code>{{ c.pointer || '（整个对象）' }}</code> · {{ c.objectId }}
                  <span class="tag">{{ sync.resolutions[c.key]?.resolution || '未解决' }}</span>
                </li>
                <li v-if="sync.conflicts.length > 8">… 其余 {{ sync.conflicts.length - 8 }} 项请打开冲突弹窗查看</li>
              </ul>
            </div>
          </template>

          <!-- 待上传变更 -->
          <template v-if="sync.step === 'ready' && sync.applyReady">
            <h2 style="margin-top: 10px">本地上行变更（OURS → 远端）</h2>
            <STable v-if="sync.changesToUpload.length" :heads="['操作', '对象', 'ifDigest']">
              <tr v-for="(c, i) in sync.changesToUpload" :key="i">
                <td>
                  <span v-if="c.op === 'delete'" class="badge">delete</span>
                  <span v-else class="tag">upsert</span>
                </td>
                <td>
                  <div>{{ uploadTitle(c) }}</div>
                  <div class="sub mono">{{ c.op === 'delete' ? c.id : c.object?.id }}</div>
                </td>
                <td class="mono">{{ shortDigest(c.ifDigest) }}</td>
              </tr>
            </STable>
            <div v-else class="notice ok">本地无上行改动（纯下行同步，apply 将提交空变更并推进基线）。</div>
          </template>
        </div>

        <!-- 未完成 run 恢复 / 放弃 -->
        <div v-if="sync.run?.runId" class="panel">
          <div class="spread">
            <div class="row">
              <AppIcon name="history" :size="18" /><strong>未完成同步 run（可恢复）</strong>
              <span class="badge">{{ runSummary?.remoteState || '未核对' }}</span>
            </div>
            <div class="row">
              <button class="btn" type="button" :disabled="sync.busy" @click="onReconcile">
                核对服务端状态
              </button>
              <button class="btn primary" type="button" :disabled="sync.busy" @click="onResume">
                核对并继续
              </button>
            </div>
          </div>
          <p class="sub measured" style="margin-top: 6px">{{ pendingRunHint }}</p>
          <div class="sub mono" style="margin-top: 4px; word-break: break-all">
            runId：{{ runSummary?.runId }}
          </div>
          <div class="spread sub" style="margin-top: 4px; flex-wrap: wrap">
            <span>服务端结果：{{ runSummary?.serverRev != null ? 'r' + runSummary.serverRev : '—' }}</span>
            <span>结果根摘要：{{ shortDigest(runSummary?.serverRoot) }}</span>
            <span>本地写入：{{ runSummary?.localWritten ? '已完成' : '未完成' }}</span>
            <span>Git 快进：{{ runSummary?.gitDone ? '已完成' : '未完成' }}</span>
            <span class="mono">resultHead：{{ runSummary?.resultHead ? shortDigest(runSummary.resultHead, 16) : '—' }}</span>
            <span>ACK 已发送：{{ runSummary?.hasAckRequest ? '是' : '否' }}</span>
          </div>
        </div>

        <!-- 已完成提示 -->
        <div v-if="sync.step === 'acked'" class="notice ok">
          同步已完成：服务端基线已推进到 r{{ sync.base?.rev }}（{{ shortDigest(sync.base?.root) }}）。可点击「生成同步计划」开始下一轮。
        </div>
      </template>
    </template>

    <!-- ================= 本地未登录：演示空间 / 个人工作区 ================= -->
    <template v-else-if="demo">
      <div class="segment" role="tablist" aria-label="视图空间切换">
        <button :class="{ active: space === 'demo' }" @click="space = 'demo'">演示空间</button>
        <button :class="{ active: space === 'personal' }" @click="space = 'personal'">
          个人工作区
        </button>
      </div>

      <template v-if="space === 'demo'">
        <div class="notice">
          以下版本、待同步变更与代码扫描均为演示数据，不代表真实同步状态；本地演示不提供「模拟同步完成」，
          真实 Git 双向同步请登录后在桌面端打开本地工作区执行。
        </div>

        <div class="tabs">
          <button
            v-for="(n, i) in TABS"
            :key="n"
            :class="{ active: project.view === i }"
            @click="project.view = i"
          >
            {{ n }}
          </button>
        </div>

        <!-- 代码生成文档（演示） -->
        <template v-if="project.view === 1">
          <div class="panel">
            <div class="spread">
              <strong>Spring Boot · order-service</strong>
              <span class="badge">演示数据</span>
            </div>
            <p class="sub mono">src/main/java / OrderController.java</p>
            <div class="actions">
              <button
                v-if="!project.scan && session.permitted('scan')"
                class="btn"
                title="演示扫描（仅演示数据）"
                @click="project.startScan()"
              >
                <AppIcon name="scan-line" :size="16" />演示扫描
              </button>
              <span v-if="project.scan" class="tag">已生成演示结构差异</span>
            </div>
          </div>
          <template v-if="project.scan">
            <h2>结构差异（演示）</h2>
            <STable :heads="['来源', '字段', '变更']">
              <tr v-for="r in SCAN_DIFF_ROWS" :key="r[1]">
                <td>{{ r[0] }}</td>
                <td>{{ r[1] }}</td>
                <td>
                  <span v-if="r[2] === 'add'" class="badge">+ 新增字段</span>
                  <span v-else class="tag">保留原文</span>
                </td>
              </tr>
            </STable>
            <div class="actions">
              <span v-if="project.applied" class="badge">演示提案已接受</span>
              <button
                v-else-if="session.permitted('applyscan')"
                class="btn primary"
                title="演示接受提案（仅演示数据）"
                @click="project.applyScan()"
              >
                <AppIcon name="check" :size="16" />演示接受提案
              </button>
            </div>
          </template>
        </template>

        <!-- 版本记录（演示） -->
        <STable v-else-if="project.view === 2" :heads="['版本', '来源', '提交说明']">
          <tr>
            <td>{{ project.revision }}</td>
            <td>Web</td>
            <td>更新订单查询契约</td>
          </tr>
          <tr>
            <td>{{ project.revision - 1 }}</td>
            <td>Git</td>
            <td>调整支付字段</td>
          </tr>
          <tr>
            <td>{{ project.revision - 2 }}</td>
            <td>Spring Boot</td>
            <td>导入订单接口</td>
          </tr>
        </STable>

        <!-- Git 双向同步（演示只读） -->
        <template v-else>
          <div class="panel">
            <div class="spread">
              <div class="row"><AppIcon name="folder-git-2" :size="21" /><strong>本地 Git（演示）</strong></div>
              <AppIcon name="arrow-left-right" :size="16" />
              <div class="row"><AppIcon name="cloud" :size="16" /><strong>Web 协作库（演示）</strong></div>
            </div>
            <div class="spread sub">
              <code>orders / main</code>
              <code>r{{ project.revision }}</code>
            </div>
          </div>
          <h2>待同步变更（演示） {{ project.changes }}</h2>
          <STable v-if="project.changes" :heads="['文件', '来源', '状态']">
            <tr v-for="r in CHANGE_ROWS" :key="r[0]">
              <td>{{ r[0] }}</td>
              <td>{{ r[1] }}</td>
              <td>
                <template v-if="r[2] === 'conflict'">
                  <span v-if="project.conflict" class="badge">演示已选择{{ project.conflict }}</span>
                  <span v-else class="tag">演示冲突（只读展示，不提供模拟解决）</span>
                </template>
                <span v-else-if="r[2] === 'upload'" class="tag">待上传</span>
                <span v-else class="tag">待拉取</span>
              </td>
            </tr>
          </STable>
          <div v-else class="notice ok">本地与 Web 的接口定义一致（演示）。</div>
          <div class="notice">
            「模拟同步完成」入口已移除：本地演示数据不会伪造版本号推进或 ACK。请登录后在桌面端打开工作区执行真实同步。
          </div>
        </template>
      </template>

      <div v-else class="panel">
        <div class="row"><AppIcon name="cloud" :size="18" /><strong>个人工作区</strong></div>
        <p class="sub measured">
          登录后管理团队成员、权限与同步。当前你是唯一成员，接口仅保存在本机。
        </p>
        <button class="btn primary" @click="onConnect">
          <AppIcon name="link" :size="16" />连接团队
        </button>
      </div>
    </template>
  </article>
</template>

<style scoped>
.binding-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 8px;
}
.binding-item {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  padding: 8px;
  border: 1px solid var(--border, rgba(127, 127, 127, 0.25));
  border-radius: 8px;
}
.binding-item.active {
  border-color: var(--primary, #2563eb);
}
.binding-item.disabled {
  opacity: 0.65;
}
.binding-main {
  flex: 1;
  min-width: 0;
}
.git-status {
  margin: 6px 0 0;
  padding: 8px;
  max-height: 140px;
  overflow: auto;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--bg-subtle, rgba(127, 127, 127, 0.08));
  border-radius: 6px;
}
</style>

<style scoped>
.syncContext { position:sticky; top:0; z-index:2; padding:12px; margin-block:12px; background:var(--light); border-left:3px solid var(--accent); line-height:1.7; overflow-wrap:anywhere; }
</style>
