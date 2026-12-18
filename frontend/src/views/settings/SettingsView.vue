<script setup lang="ts">
import { brand } from '@/brand'
import { computed, defineAsyncComponent, onMounted, ref, watch } from 'vue'
import { useRouter,useRoute } from 'vue-router'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { usePlatform, type RefreshContextStatus } from '@/stores/platform'
import {
  clearAll,
  exportAll,
  flush,
  importAll,
  usageBytes,
  type ImportReport,
} from '@/storage/persist'
import STable from '@/components/data/STable.vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import DemoModal from '@/components/feedback/DemoModal.vue'
import KeysModal from '@/components/feedback/KeysModal.vue'
import { capabilitySummary } from '@/utils/capabilities'
import { desktopApi, isDesktopRuntime } from '@/desktop'

// F16：设置页在线面板与工作区面板按需加载，避免首屏/设置入口静态打包全部在线编辑逻辑
const SnapshotPanel = defineAsyncComponent(() => import('@/views/settings/SnapshotPanel.vue'))
const OnlineEditPanel = defineAsyncComponent(() => import('@/views/settings/OnlineEditPanel.vue'))
const MappingPanel = defineAsyncComponent(() => import('@/views/settings/MappingPanel.vue'))
const WorkspacePanel = defineAsyncComponent(() => import('@/views/settings/WorkspacePanel.vue'))
import {
  desktopSettings,
  loadPfxPassword,
  pfxSecretState,
  resetDesktopSettings,
  setPfxPassword,
} from '@/desktop/settings'
import { desktopPlatformBridge, type DesktopPlatformTestResult } from '@/api/http'
import { type ExecMode, EXEC_MODE_LABEL, execModeSupport } from '@/exec'

/**
 * 项目设置页：
 * - 平台连接：在线登录、项目/协作线上下文、有效权限、会话过期与刷新结果准确提示（W05/F09）。
 * - 桌面端平台连接（D06）：配置团队服务 baseUrl、连接检测（meta/me/CSRF）、切换实例隔离说明。
 * - 本地数据：first-local 集合保存在浏览器，可导出备份、导入恢复、重置演示数据；诚实说明密钥存储差异（F02/F18）。
 */
const project = useProject()
const session = useSession()
const ui = useUi()
const apis = useApis()
const platform = usePlatform()
const router = useRouter()
const route = useRoute()
const advanced = ref(route.query.panel==='online')
watch(()=>route.query.panel,v=>{advanced.value=v==='online'})

/* —— 平台连接（在线会话与项目上下文） —— */
const metaText = computed(() => {
  const m = platform.meta
  if (!m)
    return platform.serverStatus === 'down'
      ? '服务端不可达：' + (platform.serverError || '无法连接')
      : platform.serverStatus === 'unknown'
        ? '尚未检查服务端'
        : '服务端信息缺失'
  return `${brand.serverName(m.name)} · 服务端 ${m.version} · API ${m.apiVersion}`
})

const refreshNotice = ref<{ ok: boolean; status: RefreshContextStatus; text: string } | null>(null)

function onLoginLink(): void {
  void router.push('/login')
}

watch(
  () => [platform.projectId, platform.lineId],
  () => {
    refreshNotice.value = null
  },
)

async function onRefreshPlatform(): Promise<void> {
  const res = await platform.refreshContext()
  refreshNotice.value = { ok: res.ok, status: res.status, text: res.message }
  // 仅在完整成功（ok）时提示“已刷新项目与权限”；其他状态给准确提示
  ui.toast(res.message)
}

function onLogout(): void {
  void platform
    .logout()
    .then(() => ui.toast('已退出登录'))
    .catch(() => {
      /* 失败已记录并提示，保留当前状态 */
    })
}

function copyTrace(traceId: string): void {
  if (!traceId) return
  void navigator.clipboard
    .writeText(traceId)
    .then(() => ui.toast('已复制 traceId：' + traceId))
    .catch(() => ui.toast('复制失败，请手动选择 traceId'))
}

/** 桌面壳能力：平台连接 / 原生网络设置 / 密钥存储 */
const desktop = isDesktopRuntime()

/** F18：能力边界说明统一由能力注册表驱动（与 README 同一真源） */
const capabilityRows = computed(() => capabilitySummary(isDesktopRuntime() ? 'desktop' : 'web'))
const desktopBridgeAvailable = !!desktopPlatformBridge()
const secretOk = ref<boolean | null>(null)
if (desktop) {
  const d = desktopApi()
  void d?.secrets.available().then((v) => {
    secretOk.value = v
  })
  void platform.refreshDesktopPlatformInfo()
}

/* —— 桌面端平台连接（D06） —— */
const desktopBaseInput = ref(platform.desktopPlatform.baseUrl || '')
const desktopConfiguring = ref(false)
const desktopConfigError = ref('')
const desktopTesting = ref(false)
const desktopTest = ref<DesktopPlatformTestResult | null>(null)
const desktopReady = computed(
  () => platform.desktopPlatform.available && platform.desktopPlatform.configured,
)

watch(
  () => platform.desktopPlatform.baseUrl,
  (v) => {
    if (v) desktopBaseInput.value = v
  },
)

async function onConfigureDesktop(): Promise<void> {
  if (desktopConfiguring.value) return
  desktopConfigError.value = ''
  desktopTest.value = null
  const url = desktopBaseInput.value.trim()
  if (!url) {
    desktopConfigError.value = '请填写团队服务地址（如 https://team.example.com/api）'
    return
  }
  desktopConfiguring.value = true
  try {
    const res = await platform.configureDesktop(url)
    if (!res.ok) {
      desktopConfigError.value = res.error || '配置团队服务失败'
      ui.toast(desktopConfigError.value)
      return
    }
    desktopBaseInput.value = res.baseUrl ?? url
    refreshNotice.value = null
    ui.toast(`已切换平台服务：${res.baseUrl ?? url}（在线会话已清理，草稿/映射按实例与账号隔离）`)
  } finally {
    desktopConfiguring.value = false
  }
}

async function onTestDesktop(): Promise<void> {
  if (desktopTesting.value) return
  desktopTesting.value = true
  desktopTest.value = null
  try {
    desktopTest.value = await platform.testDesktopConnection()
  } finally {
    desktopTesting.value = false
  }
}

/* —— PFX 密码（系统密钥存储 / 仅本次会话 / Web 本机明文说明） —— */
const pfxInput = ref('')
const pfxSessionOnly = ref(false)
const pfxSaving = ref(false)
const pfxMessage = ref('')
const pfxHasValue = ref(false)

const pfxStatusText = computed(() => {
  if (pfxSecretState.available === false) {
    return '系统密钥存储不可用'
  }
  if (pfxSecretState.sessionOnly) return '仅本次会话（不落盘）'
  if (pfxSecretState.persisted) return '系统密钥存储（safeStorage）'
  if (pfxHasValue.value) return '已设置（未持久化或仅本次会话）'
  return '未设置'
})

watch(
  () => [pfxSecretState.persisted, pfxSecretState.sessionOnly] as const,
  ([persisted, sessionOnly]) => {
    if (persisted || sessionOnly) pfxHasValue.value = true
  },
)

onMounted(() => {
  if (!desktop) return
  void loadPfxPassword()
    .then((v) => {
      pfxHasValue.value = !!v
    })
    .catch(() => {
      /* 读取失败按未设置展示，不回显明文 */
    })
})

async function onSavePfx(): Promise<void> {
  if (pfxSaving.value) return
  const value = pfxInput.value
  if (!value) {
    pfxMessage.value = '请输入 PFX 密码'
    return
  }
  const persist = !pfxSessionOnly.value && pfxSecretState.available !== false
  pfxSaving.value = true
  pfxMessage.value = ''
  try {
    const res = await setPfxPassword(value, { persist })
    if (!res.ok) {
      pfxMessage.value = res.error || 'PFX 密码保存失败'
      ui.toast(pfxMessage.value)
      return
    }
    pfxInput.value = ''
    pfxHasValue.value = true
    pfxMessage.value = res.persisted
      ? '已保存到系统密钥存储（safeStorage）'
      : '已设为仅本次会话使用（不落盘）'
    ui.toast(pfxMessage.value)
  } finally {
    pfxSaving.value = false
  }
}

async function onClearPfx(): Promise<void> {
  if (pfxSaving.value) return
  pfxSaving.value = true
  pfxMessage.value = ''
  try {
    const res = await setPfxPassword('', { persist: pfxSecretState.available !== false })
    if (!res.ok) {
      pfxMessage.value = res.error || '清除 PFX 密码失败'
      ui.toast(pfxMessage.value)
      return
    }
    await setPfxPassword('', { persist: false })
    pfxInput.value = ''
    pfxHasValue.value = false
    pfxMessage.value = '已清除 PFX 密码'
    ui.toast(pfxMessage.value)
  } finally {
    pfxSaving.value = false
  }
}

function resetNetSettings(): void {
  resetDesktopSettings()
  ui.toast('桌面网络设置已恢复默认')
}

const modes: ExecMode[] = ['browser', 'proxy', 'agent', 'sim']
function onExec(e: Event): void {
  if (!project.guard('agent')) return
  const next = (e.target as HTMLSelectElement).value as ExecMode
  if (!execModeSupport(apis.execKind, next).supported) return
  apis.setExecMode(next)
  if (apis.execMode !== next) return
  ui.toast(
    next === 'browser'
      ? '已切换为浏览器直连 · 受 CORS 限制'
      : next === 'proxy'
        ? '已切换为开发代理 · 经 Vite 转发，绕过浏览器 CORS'
        : next === 'agent'
          ? '已切换为本地 Agent · 桌面原生网络栈'
          : '已切换为模拟执行',
  )
}

/** 切换界面主题（原型 action "theme"，走 ui store 主题机制） */
function onTheme(): void {
  ui.toggleTheme()
}

/** 关于演示（原型 action "demo"） */
function onDemo(): void {
  ui.openModal({ title: brand.about, component: DemoModal })
}

/** 全部快捷键（原型 action "keys"） */
function onKeys(): void {
  ui.openModal({ title: '快捷键', component: KeysModal })
}

/* —— 本地数据管理 —— */
const localSize = computed(() => {
  const b = usageBytes()
  return b >= 1024 ? (b / 1024).toFixed(1) + ' KB' : b + ' B'
})

/** 完整备份是否包含明文密钥（默认脱敏；勾选后导出前需显式确认） */
const includeSecretsExport = ref(false)
/** 最近一次导入失败原因（失败时不刷新页面，保留旧状态） */
const lastImportError = ref('')

function doExport(includeSecrets: boolean): void {
  const name = 'specferry-backup-' + new Date().toISOString().slice(0, 10) + '.json'
  project.downloadFile(name, exportAll({ includeSecrets }))
  ui.toast(
    includeSecrets
      ? '已导出完整备份（包含明文密钥，请妥善保管）'
      : '已导出备份（secret 已脱敏为占位值）',
  )
}

/** 导出全部本地数据为 JSON 文件（默认脱敏；完整备份需确认包含明文） */
function onExport(): void {
  if (includeSecretsExport.value) {
    ui.openModal({
      title: '导出明文密钥备份',
      component: ConfirmDialog,
      props: {
        message:
          '完整备份会包含本地数据中的 secret 明文（环境变量等）。请仅在本地离线备份时使用，不要分享或同步到公开位置。',
        details: ['默认备份已将 secret 替换为占位值（********）', '明文备份恢复后可直接使用原密钥'],
        confirmText: '包含明文并导出',
        danger: true,
        onConfirm: () => doExport(true),
      },
    })
    return
  }
  doExport(false)
}

/** 导入备份：校验全部数据域后写入；任一写入失败保留旧状态、指出失败项且不刷新 */
const fileInput = ref<HTMLInputElement | null>(null)
async function onImportFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  lastImportError.value = ''
  let text: string
  try {
    text = await file.text()
  } catch (err) {
    lastImportError.value = '读取文件失败：' + (err instanceof Error ? err.message : '未知错误')
    ui.toast('导入失败：' + lastImportError.value)
    return
  }
  flush() // 先清空防抖窗口，避免 pagehide 时把内存中的旧状态写回覆盖刚导入的数据
  const report: ImportReport = { ok: false }
  const ok = importAll(text, report)
  if (ok) {
    ui.toast('导入成功，即将刷新页面')
    setTimeout(() => location.reload(), 600)
    return
  }
  lastImportError.value = report.failedKey
    ? `${report.error ?? '导入失败'}（失败的数据域：${report.failedKey}）`
    : (report.error ?? '导入失败：文件不是 SpecFerry 备份')
  ui.toast('导入失败，已保留原有数据：' + (report.error ?? '格式不正确'))
}

/** 重置：二次点击确认（3 秒内），清空 localStorage 后刷新恢复种子数据 */
const resetArmed = ref(false)
let resetTimer: number | undefined
function onReset(): void {
  if (!resetArmed.value) {
    resetArmed.value = true
    resetTimer = window.setTimeout(() => (resetArmed.value = false), 3000)
    ui.toast('再次点击确认恢复演示数据')
    return
  }
  window.clearTimeout(resetTimer)
  resetArmed.value = false
  // 先落盘防抖窗口内的待写键，避免 pagehide flush 把已删除的数据写回（清空复活 bug）
  flush()
  // clearAll 覆盖全部 specferry.* 键位（接口集合 specferry.workbench.v1、
  // 环境变量 specferry.project.v1、文档说明等），无需逐键枚举
  clearAll()
  try {
    sessionStorage.removeItem('specferry.previewRole') // 角色预览一并还原为管理员
  } catch {
    /* 无痕模式等场景忽略 */
  }
  ui.toast('已清空本地数据，即将刷新')
  setTimeout(() => location.reload(), 600)
}
</script>

<template>
  <article class="page">
    <div class="spread">
      <div>
        <h1>项目设置</h1>
        <p class="sub measured">管理平台连接和当前设备的调试偏好。</p>
      </div>
      <div class="row"></div>
    </div>

    <!-- 平台连接：在线登录、项目/协作线上下文、有效权限（受控联调入口） -->
    <div class="panel">
      <div class="spread">
        <h3>平台与项目</h3>
        <span class="tag">{{ platform.connectionLabel }}</span>
      </div>
      <p v-if="advanced" class="sub">{{ metaText }}</p>
      <p v-if="platform.serverStatus === 'down'" class="notice">
        服务端不可达：{{ platform.serverError || '无法连接' }}。请检查网络后重新连接。
      </p>

      <!-- 会话过期：取消旧读取、清空在线对象/权限、暂停写操作，提供重新登录入口 -->
      <div v-if="platform.sessionExpired" class="notice" role="status">
        <b>会话已过期</b>
        <template v-if="platform.user"
          >（原用户：{{ platform.user.displayName }} · {{ platform.user.username }}）</template
        >
        ：已取消旧读取、清空在线对象与权限，并暂停在线写操作（不会自动重发结果未知的请求）。
        本地集合与按账号隔离的草稿仍保留，可在重新登录后恢复/核对。
        <div class="row" style="margin-top: 8px; gap: 8px; flex-wrap: wrap">
          <button class="btn primary small" @click="onLoginLink">
            <AppIcon name="arrow-right" :size="14" />重新登录
          </button>
          <button class="btn small" @click="onLogout">退出登录</button>
        </div>
      </div>

      <template v-else-if="platform.isOnline && platform.user">
        <div class="row" style="flex-wrap: wrap; gap: 10px; align-items: center">
          <span>
            登录账号　<b>{{ platform.user.username }}</b>
          </span>
          <button class="btn small" :disabled="platform.sessionExpired" @click="onRefreshPlatform">
            <AppIcon name="refresh-cw" :size="14" />刷新项目/权限
          </button>
          <button class="btn small" @click="onLogout">
            <AppIcon name="arrow-right" :size="14" />退出登录
          </button>
        </div>
      </template>
      <div v-else class="row" style="flex-wrap: wrap; gap: 10px">
        <span class="sub">未登录 · 当前为本地模式（本地集合不会被上传或覆盖）</span>
        <button v-if="platform.loginAvailable" class="btn primary small" @click="onLoginLink">
          <AppIcon name="cloud" :size="14" />去登录
        </button>
        <span v-else-if="desktop" class="notice" style="margin: 0">
          <template v-if="!desktopBridgeAvailable || !platform.desktopPlatform.available">
            当前桌面壳未提供平台连接通道，仅支持本地模式，不能登录团队服务。
          </template>
          <template v-else>
            桌面端当前为本地模式（未连接团队服务）：请先在下方「桌面端平台连接」配置团队服务地址并检测连接，
            连接成功后才可使用登录入口；服务不可达时仍可本地使用。
          </template>
        </span>
        <button class="btn small" @click="platform.refreshMeta()">
          <AppIcon name="refresh-cw" :size="14" />检查服务端
        </button>
      </div>

      <p v-if="refreshNotice" class="notice" :class="{ ok: refreshNotice.ok }" role="status">
        {{ refreshNotice.text }}
        <span v-if="refreshNotice.status !== 'ok'" class="mute">（未显示为成功）</span>
      </p>
      <p v-if="platform.isOnline && platform.contextStale" class="notice">
        上次刷新存在失败项：对应旧权限/协作线状态已清空并标记过期，请重新点击「刷新项目/权限」确认。
      </p>

      <template v-if="platform.isOnline">
        <div class="projectSummary">
          <strong>{{platform.currentProject?.displayName || '尚未选择项目'}}</strong>
          <span v-if="platform.currentProject">{{platform.can('contract.write')?'可以编辑接口':'只读'}}</span>
          <button class="btn" @click="router.push('/projects')">空间与项目</button>
          <button v-if="platform.currentProject" class="btn" @click="router.push('/team')">项目成员</button>
          <button v-if="platform.currentProject" class="btn" @click="router.push('/envs')">环境变量</button>
          <button v-if="platform.currentProject" class="btn" @click="router.push('/formats?target=online')">导入与导出</button>
        </div>
        <p v-if="platform.lastError && !platform.sessionExpired" class="notice">
          {{ platform.lastError.message }}
          <template v-if="advanced && platform.lastError.traceId">
            · traceId <code>{{ platform.lastError.traceId }}</code>
            <button class="link" @click="copyTrace(platform.lastError.traceId)">复制</button>
          </template>
        </p>
      </template>
    </div>

    <!-- 桌面端平台连接（D06）：配置团队服务 / 检测连接 / 切换实例隔离说明 -->
    <div v-if="desktop" class="panel" style="margin-top: 12px">
      <div class="spread">
        <h3>桌面端 · 平台连接</h3>
        <span class="tag">{{ desktopReady ? '连接团队服务' : '本地模式' }}</span>
      </div>
      <p v-if="!desktopBridgeAvailable || !platform.desktopPlatform.available" class="notice">
        当前桌面壳未提供平台连接通道（或版本过旧），仅支持本地模式，不能连接/登录团队服务。
      </p>
      <template v-else>
        <p class="sub" style="margin-top: 6px">
          团队服务：
          <template v-if="desktopReady">
            <span class="mono">{{ platform.desktopPlatform.baseUrl }}</span>
          </template>
          <template v-else
            >尚未配置，登录前可使用本地集合。</template
          >
        </p>
        <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: flex-end; margin-top: 8px">
          <label class="grow" style="min-width: 260px">
            团队服务地址（baseUrl）
            <input
              v-model="desktopBaseInput"
              class="field mono"
              placeholder="https://team.example.com/api"
              :disabled="desktopConfiguring"
              @keydown.enter="onConfigureDesktop"
            />
          </label>
          <button
            class="btn primary"
            :disabled="desktopConfiguring || !desktopBaseInput.trim()"
            @click="onConfigureDesktop"
          >
            <AppIcon name="refresh-cw" :size="15" />{{
              desktopConfiguring ? '配置中…' : '配置并连接'
            }}
          </button>
          <button class="btn" :disabled="desktopTesting" @click="onTestDesktop">
            <AppIcon name="check" :size="15" />{{ desktopTesting ? '检测中…' : '连接检测' }}
          </button>
        </div>
        <p class="sub" style="margin-top: 6px">
          切换服务实例会清理在线会话与上下文；草稿与映射按「服务实例 / 账号 / 本地集合 / 项目 /
          协作线」键位隔离保存，
          不会自动复用或绑定到其他实例/账号。服务不可达时仍可返回本地工作台使用本地模式。
        </p>
        <p v-if="desktopConfigError" class="notice">{{ desktopConfigError }}</p>
        <div v-if="desktopTest" class="notice" :class="{ ok: desktopTest.ok }" role="status">
          <div>
            <b>{{ desktopTest.ok ? '连接检测通过' : '连接检测未全部通过' }}</b>
            <template v-if="desktopTest.error"> · {{ desktopTest.error }}</template>
          </div>
          <div class="sub" style="margin-top: 4px; white-space: normal">
            <span>meta（服务元信息）：{{ desktopTest.steps.meta ? '通过' : '失败' }}</span> ·
            <span>me（会话状态）：{{ desktopTest.steps.me ? '通过' : '失败' }}</span> ·
            <span>CSRF Cookie：{{ desktopTest.steps.csrfCookie ? '通过' : '失败' }}</span>
          </div>
        </div>
      </template>
    </div>

    <details v-if="platform.isOnline" class="panel" :open="advanced" @toggle="advanced=($event.target as HTMLDetailsElement).open">
      <summary style="cursor:pointer">高级工具 · 版本对比与同步</summary>
      <template v-if="advanced">
        <SnapshotPanel />
        <OnlineEditPanel />
        <MappingPanel />
      </template>
    </details>

    <section class="panel preferences">
      <h3>本机偏好</h3>
      <div class="settingRow">
        <div>
          <b>调试执行位置</b>
          <p class="sub">适用于当前协议。模拟执行不会发出网络请求。</p>
        </div>
        <select
          class="field"
          aria-label="调试执行位置"
          :value="apis.execMode"
          :disabled="!session.permitted('agent')"
          @change="onExec"
        >
          <option
            v-for="m in modes"
            :key="m"
            :value="m"
            :disabled="!execModeSupport(apis.execKind, m).supported"
            :title="execModeSupport(apis.execKind, m).reason"
          >
            {{ EXEC_MODE_LABEL[m] }}
          </option>
        </select>
      </div>
      <div class="settingRow">
        <b>界面主题</b>
        <div class="row" role="group" aria-label="界面主题">
          <button
            v-for="(label, key) in { light: '浅色', dark: '深色' }"
            :key="key"
            class="btn small"
            :aria-pressed="ui.theme === key"
            @click="ui.theme !== key && onTheme()"
          >
            {{ label }}
          </button>
        </div>
      </div>
      <div class="settingRow">
        <details>
          <summary>支持哪些协议</summary>
          <p class="sub">
            HTTP、SSE、WS、Socket.IO、MCP 和 A2A 支持真实请求。浏览器直连受 CORS
            限制。TCP、gRPC、Dubbo 需要桌面端。
          </p>
        </details>
        <button class="btn small" @click="onDemo">了解详情</button>
      </div>
      <div class="settingRow">
        <div>
          <b>快捷键</b>
          <p class="sub">按 Ctrl + K 打开命令面板</p>
        </div>
        <button class="btn small" @click="onKeys">全部快捷键</button>
      </div>
    </section>
    <template v-if="desktop && !platform.isOnline">
    <section class="panel preferences">
      <h3>数据与备份</h3>
      <div class="settingRow">
        <div>
          <b>导出本地备份</b>
          <p class="sub">本机存储 {{ localSize }} · 默认隐藏密钥，请妥善保管含明文的文件。</p>
        </div>
        <div class="row">
          <label class="row"><input v-model="includeSecretsExport" type="checkbox" />含明文</label>
          <button
            class="btn small"
            title="导出全部本地数据为 JSON 备份（默认脱敏）"
            @click="onExport"
          >
            导出
          </button>
        </div>
      </div>
      <div class="settingRow">
        <div>
          <b>导入 JSON 备份</b>
          <p class="sub">会覆盖本机对应数据，建议先导出备份。</p>
        </div>
        <button class="btn small" @click="fileInput?.click()">导入</button>
        <input
          ref="fileInput"
          type="file"
          accept="application/json,.json"
          hidden
          @change="onImportFile"
        />
      </div>
    </section>

    <p v-if="lastImportError" class="notice">
      <b>导入失败，原有数据未改动</b>
      {{ lastImportError }}
    </p>

    <p class="sub measured" style="margin-top: 12px">
      <AppIcon name="check" :size="13" />
      接口集合、环境变量、测试场景与请求历史保存在本机浏览器（localStorage，本机明文，不加密），不依赖服务端与账号；响应正文不落盘。
      备份导出默认将 secret 替换为占位值（********），完整备份需勾选「含明文」并二次确认。
    </p>
    <p class="sub measured" style="margin-top: 6px">
      桌面端可使用系统密钥存储。
    </p>
    </template>

    <details><summary style="cursor:pointer">查看运行环境与功能支持</summary>
    <!-- F18：能力边界（单一真源：src/utils/capabilities.ts，与 README 一致） -->
    <div class="panel" style="margin-top: 12px">
      <h3>能力边界</h3>
      <p class="sub">
        当前为{{ desktop ? '桌面端' : '网页端' }} ·
        {{ platform.isOnline ? '已登录团队服务' : '未登录团队服务，仅本机操作可用' }}
        <template v-if="platform.isOnline">
          · 当前项目权限 {{ platform.capabilities.join('、') || '尚未获取或未授权' }}</template
        >
      </p>
      <STable :heads="['能力', '说明', '状态', '边界说明']">
        <tr v-for="row in capabilityRows" :key="row.id">
          <td>{{ row.label }}</td>
          <td>{{ row.description }}</td>
          <td>
            <span class="tag">{{ row.stateLabel }}</span>
          </td>
          <td class="sub" style="white-space: normal">{{ row.note || '—' }}</td>
        </tr>
      </STable>
    </div>

    </details>
    <!-- 桌面端 · 本地工作区（工作区/存储 Agent 提供的 WorkspacePanel） -->
    <WorkspacePanel v-if="desktop && !platform.isOnline" />

    <div v-if="desktop" class="panel" style="margin-top: 12px">
      <div class="spread">
        <h3>桌面端 · 原生网络栈（本地 Agent）</h3>
        <button class="btn small" @click="resetNetSettings">恢复默认</button>
      </div>
      <p class="sub">
        本地 Agent 走 Node 原生网络（不受浏览器 CORS 限制），支持代理、自签证书 /
        客户端证书与任意请求头。
      </p>
      <div class="netGrid">
        <label>
          代理地址（HTTP Proxy，如 http://127.0.0.1:7890）
          <input
            v-model="desktopSettings.proxyUrl"
            class="field mono"
            placeholder="留空 = 不使用代理"
          />
        </label>
        <label>
          默认超时（毫秒）
          <input
            v-model.number="desktopSettings.timeoutMs"
            type="number"
            class="field"
            min="100"
            max="600000"
          />
        </label>
        <label>
          自定义 CA 证书路径（PEM）
          <input v-model="desktopSettings.caPath" class="field mono" placeholder="可选" />
        </label>
        <label>
          客户端证书路径（PEM）
          <input v-model="desktopSettings.certPath" class="field mono" placeholder="mTLS 可选" />
        </label>
        <label>
          客户端私钥路径（PEM）
          <input v-model="desktopSettings.keyPath" class="field mono" placeholder="mTLS 可选" />
        </label>
        <label>
          PFX/P12 证书路径
          <input v-model="desktopSettings.pfxPath" class="field mono" placeholder="可选" />
        </label>
        <label>
          本地 Mock 端口
          <input
            v-model.number="desktopSettings.mockPort"
            type="number"
            class="field"
            min="1024"
            max="65535"
          />
        </label>
      </div>

      <div class="pfxBlock">
        <div class="spread" style="flex-wrap: wrap; gap: 8px">
          <strong>PFX 密码</strong>
          <span class="tag">{{ pfxStatusText }}</span>
        </div>
        <p class="sub" style="margin: 4px 0 6px">
          密码不会显示在页面上。系统密钥存储不可用时，密码仅在本次会话中有效。
        </p>
        <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: flex-end">
          <label class="grow" style="min-width: 200px">
            新 PFX 密码（输入后保存）
            <input
              v-model="pfxInput"
              type="password"
              class="field"
              autocomplete="new-password"
              :placeholder="pfxHasValue ? '已设置（不回显，留空不变）' : '可选'"
              :disabled="pfxSaving"
              @keydown.enter="onSavePfx"
            />
          </label>
          <label class="row" style="gap: 4px; align-self: center">
            <input
              v-model="pfxSessionOnly"
              type="checkbox"
              :disabled="pfxSaving || pfxSecretState.available === false"
            />
            <span>仅本次会话</span>
          </label>
          <button class="btn small" :disabled="pfxSaving || !pfxInput" @click="onSavePfx">
            {{ pfxSaving ? '保存中…' : '保存 PFX 密码' }}
          </button>
          <button class="btn small" :disabled="pfxSaving || !pfxHasValue" @click="onClearPfx">
            清除已保存密码
          </button>
        </div>
        <p v-if="pfxMessage" class="sub" style="margin-top: 4px">{{ pfxMessage }}</p>
      </div>

      <label class="row" style="margin-top: 8px; gap: 6px">
        <input v-model="desktopSettings.rejectUnauthorized" type="checkbox" />
        <span>校验 TLS 证书（关闭仅用于调试自签证书服务，存在中间人风险）</span>
      </label>
      <p
        v-if="!desktopSettings.rejectUnauthorized"
        class="notice"
        style="color: var(--orange, #d97706)"
      >
        TLS 证书校验已关闭：仅建议对自签测试环境临时开启。
      </p>
      <p class="sub" style="margin-top: 8px">
        系统安全密钥存储（safeStorage）：{{
          secretOk === null
            ? '检测中…'
            : secretOk
              ? '可用（secret 变量可加密保存）'
              : '不可用（不会静默回退为明文文件；敏感值仅在本次会话使用或按提示处理）'
        }}
      </p>
    </div>
    <div v-if="desktop && !platform.isOnline" class="panel settingRow resetLocal">
      <div>
        <b>重置本地数据</b>
        <p class="sub">
          清空本机集合、环境、历史及本地设置并重新加载演示数据。请先导出备份，在线项目不受影响。
        </p>
      </div>
      <button class="btn small" @click="onReset">
        {{ resetArmed ? '确认恢复？' : '恢复演示数据' }}
      </button>
    </div>
  </article>
</template>

<style scoped>
.preferences,
.resetLocal {
  margin-top: 16px;
}
.settingRow {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 12px;
  align-items: center;
  padding-block: 14px;
}
.settingRow + .settingRow {
  border-top: 1px solid var(--line);
}
.settingRow p {
  margin: 4px 0 0;
  white-space: normal;
  overflow-wrap: anywhere;
}
.settingRow select {
  width: 155px;
}
.settingRow [aria-pressed='true'] {
  background: var(--light);
  border-color: var(--accent);
  color: var(--accent);
}
.settingRow summary {
  cursor: pointer;
  font-weight: 600;
}
.resetLocal button {
  color: var(--red);
}
@media (max-width: 640px) {
  .settingRow {
    grid-template-columns: minmax(0, 1fr);
    justify-items: start;
  }
  .panel,
  .panel .sub {
    overflow-wrap: anywhere;
    white-space: normal;
  }
  .panel .spread {
    flex-wrap: wrap;
  }
}

.netGrid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(280px, 100%), 1fr));
  gap: 10px;
  margin-top: 8px;
}
.netGrid label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--mute);
}
.pfxBlock {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--border, #2a2f3a);
}
.btn.small {
  padding: 3px 8px;
  font-size: 12px;
}
</style>

<style scoped>.projectSummary{display:flex;align-items:center;gap:12px;flex-wrap:wrap;border-top:1px solid var(--line);margin-top:18px;padding-top:16px}.projectSummary span{color:var(--muted);margin-right:auto}</style>