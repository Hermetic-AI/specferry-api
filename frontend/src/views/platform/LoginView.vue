<script setup lang="ts">
import { brand } from '@/brand'
import { computed, onMounted, ref, watch } from 'vue'
import { getApiBase, isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import { useRouter } from 'vue-router'
import { isDesktopRuntime } from '@/desktop'
import { desktopPlatformBridge, type DesktopPlatformTestResult } from '@/api/http'
import { usePlatform, platformErrorInfo, type PlatformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'

/**
 * 平台登录页：
 * - 网页端登录后才能进入工作台，桌面端未登录时可使用本地集合。
 * - 桌面端（D06）：未连接团队服务时隐藏不可用登录入口，说明需先配置团队服务；
 *   也支持在登录页直接配置服务地址并检测连接；服务不可达时仍可返回本地工作台。
 */
const router = useRouter()
const platform = usePlatform()
const ui = useUi()

const isDesktop = isDesktopRuntime()
const hasDesktopBridge = !!desktopPlatformBridge()

const registering = ref(false)
const username = ref('admin')
const checkResult = ref('')
const checking = computed(() => platform.checkingServer || !platform.authChecked)
const loggingIn = ref(false)
const error = ref<PlatformErrorInfo | null>(null)

const webInstance = new URL(getApiBase(), window.location.href)
const apiAddress = webInstance.origin + webInstance.pathname
const isDevProxy = import.meta.env.DEV && webInstance.pathname === '/dev-api'
const desktopBase = ref(platform.desktopPlatform.baseUrl || '')
const configuringDesktop = ref(false)
const desktopConfigError = ref('')
const testingDesktop = ref(false)
const desktopTest = ref<DesktopPlatformTestResult | null>(null)

const desktopReady = computed(
  () => platform.desktopPlatform.available && platform.desktopPlatform.configured,
)
const loginBlockedDesktop = computed(() => isDesktop && !platform.loginAvailable)

const connectionText = computed(() => {
  if (checking.value) return '正在检查服务…'
  if (platform.serverStatus === 'down') return '服务连接失败'
  if (platform.serverStatus !== 'ok') return '尚未确认服务状态'
  const session = platform.sessionExpired ? '会话已过期' : platform.isOnline ? '已登录' : '未登录'
  return '服务已连接 · ' + session
})

async function onCheck(): Promise<void> {
  if (checking.value || loggingIn.value) return
  checkResult.value = ''
  const started = performance.now()
  const ok = await platform.refreshMeta()
  const time = new Date().toLocaleTimeString('zh-CN', { hour12: false })
  checkResult.value = ok
    ? `检查通过 · ${time} · ${Math.round(performance.now() - started)} ms`
    : `检查失败 · ${time}`
}

watch(
  () => platform.desktopPlatform.baseUrl,
  (v) => {
    if (v && !desktopBase.value) desktopBase.value = v
  },
)

onMounted(() => {
  if (isDesktop) void platform.refreshDesktopPlatformInfo()
})

function copyTrace(traceId: string): void {
  if (!traceId) return
  void navigator.clipboard
    .writeText(traceId)
    .then(() => ui.toast('已复制 traceId：' + traceId))
    .catch(() => ui.toast('复制失败，请手动选择 traceId'))
}

async function onConfigureDesktop(): Promise<void> {
  if (configuringDesktop.value) return
  desktopConfigError.value = ''
  desktopTest.value = null
  const url = desktopBase.value.trim()
  if (!url) {
    desktopConfigError.value = '请填写团队服务地址（如 https://team.example.com/api）'
    return
  }
  configuringDesktop.value = true
  try {
    const res = await platform.configureDesktop(url)
    if (!res.ok) {
      desktopConfigError.value = res.error || '连接团队服务失败'
      return
    }
    ui.toast(`已连接团队服务：${res.baseUrl ?? url}`)
  } finally {
    configuringDesktop.value = false
  }
}

async function onTestDesktop(): Promise<void> {
  if (testingDesktop.value) return
  testingDesktop.value = true
  desktopTest.value = null
  try {
    const res = await platform.testDesktopConnection()
    desktopTest.value = res
    ui.toast(res.ok ? '连接检测通过（meta / me / CSRF 均正常）' : '连接检测未全部通过，请查看各步骤结果')
  } finally {
    testingDesktop.value = false
  }
}

async function onLogin(event: SubmitEvent): Promise<void> {
  if (loggingIn.value || platform.checkingServer) return
  error.value = null
  checkResult.value = ''
  // 使用提交时的实际表单值，兼容浏览器／密码管理器自动填充。
  const form = event.currentTarget as HTMLFormElement
  const data = new FormData(form)
  const name = String(data.get('username') ?? '').trim()
  const password = String(data.get('password') ?? '')
  if (!name || !password) {
    error.value = platformErrorInfo(new Error('请填写用户名和密码'))
    return
  }
  loggingIn.value = true
  try {
    if (registering.value) {
      if (password !== data.get('confirm')) throw new Error('两次输入的密码不一致')
      await platformApi.register({ username: name, password })
      registering.value = false
      ui.toast('注册成功，正在登录')
    }
    const me = await platform.login(name, password)
    form.reset()
    ui.toast(platform.contextStale
      ? '已登录，项目或权限读取失败，请在设置中刷新'
      : `已登录：${me.displayName}（${me.username}）`)
    const redirect = typeof router.currentRoute.value.query.redirect === 'string'
      ? router.currentRoute.value.query.redirect
      : ''
    const back = /^\/(?![\\/])/.test(redirect) && router.resolve(redirect).name !== 'login'
    await router.replace(back ? redirect : platform.projects.length ? '/api' : '/projects')
  } catch (err) {
    const info = platformErrorInfo(err)
    if (registering.value && info.status === 422) info.message = '用户名已被使用或格式不正确，请检查用户名和密码。'
    if (isApiError(err) && err.path === '/v1/auth/login') {
      if (info.status === 401) info.message = '用户名或密码不正确。请检查账号、密码和服务地址。'
      if (info.status === 429) info.message = '登录尝试过于频繁，请稍后再试，避免连续提交。'
      if (info.status === 422 && info.errors?.length) info.message = info.errors.map(e => e.message).join('；')
    }
    error.value = info
  } finally {
    loggingIn.value = false
  }
}

function enterWorkbench(): void {
  void router.push('/api')
}

async function onLogout(): Promise<void> {
  try {
    await platform.logout()
    ui.toast('已退出登录')
  } catch {
    /* 失败已记录并提示，保留当前状态 */
  }
}
</script>

<template>
  <article class="page loginPage">
    <div class="spread">
      <div>
        <h1>平台登录</h1>
        <p class="sub measured">
          {{ isDesktop ? '登录后自动进入在线项目，本地集合保留在此设备。' : '登录后即可访问团队空间和在线项目。' }}
        </p>
      </div>
      <div v-if="isDesktop && !platform.isOnline" class="row">
        <button class="btn" @click="enterWorkbench">
          <AppIcon name="chevron-left" :size="15" />返回本地工作台
        </button>
      </div>
    </div>

    <p v-if="platform.sessionExpired" class="notice" role="status">
      会话已过期：在线读写已暂停。请重新登录；重新登录后不会自动重发结果未知的写请求，
      按账号隔离的草稿仍保留在本机草稿中，可在重新登录后核对/重试或放弃。
    </p>

    <!-- 桌面端未连接团队服务：隐藏不可用登录入口，先配置并检测连接 -->
    <div v-if="loginBlockedDesktop" class="panel">
      <h3>桌面端尚未连接团队服务</h3>
      <p v-if="!hasDesktopBridge || !platform.desktopPlatform.available" class="notice">
        当前桌面壳未提供平台连接通道（或版本过旧），仅支持本地模式，不能登录团队服务。
        本地集合、环境、场景与历史仍可正常使用。
      </p>
      <template v-else>
        <p class="sub">
          桌面端当前为本地模式：请先填写团队服务地址并连接，连接成功后才显示登录入口。
          服务不可达时仍可返回本地工作台使用本地模式；切换服务实例会清理在线会话，草稿与映射按实例/账号隔离保存。
        </p>
        <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: flex-end; margin-top: 8px">
          <label class="grow" style="min-width: 240px">
            团队服务地址（baseUrl）
            <input
              v-model="desktopBase"
              class="field mono"
              placeholder="https://team.example.com/api"
              :disabled="configuringDesktop"
              @keydown.enter="onConfigureDesktop"
            />
          </label>
          <button class="btn primary" :disabled="configuringDesktop || !desktopBase.trim()" @click="onConfigureDesktop">
            <AppIcon name="arrow-right" :size="15" />{{ configuringDesktop ? '连接配置中…' : '连接团队服务' }}
          </button>
          <button class="btn" :disabled="testingDesktop" @click="onTestDesktop">
            <AppIcon name="refresh-cw" :size="15" />{{ testingDesktop ? '检测中…' : '连接检测' }}
          </button>
        </div>
        <p v-if="desktopConfigError" class="notice">{{ desktopConfigError }}</p>
        <div v-if="desktopTest" class="notice" :class="{ ok: desktopTest.ok }">
          <div>
            <b>{{ desktopTest.ok ? '连接检测通过' : '连接检测未通过' }}</b>
            <template v-if="desktopTest.error"> · {{ desktopTest.error }}</template>
          </div>
          <div class="sub" style="margin-top: 4px; white-space: normal">
            meta（服务元信息）：{{ desktopTest.steps.meta ? '通过' : '失败' }} ·
            me（会话状态）：{{ desktopTest.steps.me ? '通过' : '失败' }} ·
            CSRF Cookie：{{ desktopTest.steps.csrfCookie ? '通过' : '失败' }}
          </div>
        </div>
        <p class="sub" style="margin-top: 8px">
          也可以稍后在「项目设置 → 桌面端平台连接」中配置；未连接时本地模式可正常使用。
        </p>
      </template>
    </div>

    <template v-else>
      <div class="panel">
        <div class="spread">
          <strong role="status">{{ connectionText }}</strong>
          <button class="btn small" type="button" :disabled="checking || loggingIn" @click="onCheck">
            <AppIcon name="refresh-cw" :size="14" />{{ checking ? '检查中…' : '检查连接' }}
          </button>
        </div>
        <p v-if="platform.serverStatus === 'down'" class="notice" role="alert">
          {{ platform.serverError || '无法连接服务端，请检查服务地址。' }}
        </p>
        <p v-else-if="platform.meta" class="sub">
          {{ brand.serverName(platform.meta.name) }} · 服务端 {{ platform.meta.version }} · API {{ platform.meta.apiVersion }}
        </p>
        <p v-if="!isDesktop" class="sub">
          {{ isDevProxy ? '开发代理' : '服务地址' }} · <code>{{ apiAddress }}</code>
        </p>
        <p v-if="checkResult" class="sub" role="status">{{ checkResult }}</p>
        <p v-if="isDesktop && desktopReady" class="sub" style="margin: 4px 0 0">
          桌面端团队服务：<span class="mono">{{ platform.desktopPlatform.baseUrl }}</span>
          （可在「项目设置 → 桌面端平台连接」切换或检测）
        </p>
      </div>

      <div v-if="platform.isOnline && platform.user" class="panel">
        <h3>当前已登录</h3>
        <p class="sub">
          {{ platform.user.displayName }}（{{ platform.user.username }}）
        </p>
        <div class="row" style="flex-wrap: wrap">
          <button class="btn primary" @click="enterWorkbench">进入在线工作台</button>
          <button class="btn" @click="onLogout">退出登录</button>
        </div>
      </div>

      <template v-else>
        <div class="panel">
          <div class="spread">
            <h3>{{ registering ? '注册账号' : '登录' }}</h3>
            <button type="button" class="btn" :disabled="loggingIn" @click="registering = !registering; username = ''; error = null">
              {{ registering ? '返回登录' : '注册账号' }}
            </button>
          </div>
          <p v-if="registering" class="sub">用户名可用英文字母、数字、点、短横线和下划线，最多 48 位。首次登录自动创建个人空间，可直接新建项目。</p>
          <form :key="String(registering)" method="post" class="row" style="flex-wrap: wrap; align-items: flex-end; gap: 12px" @submit.prevent="onLogin">
            <label style="flex: 1 1 220px">
              用户名
              <input
                v-model="username"
                name="username"
                required
                class="field"
                autocomplete="username"
                :pattern="registering ? '[a-zA-Z0-9_.\-]{1,48}' : undefined"
                placeholder="请输入用户名"
              />
            </label>
            <label style="flex: 1 1 220px">
              密码
              <input
                name="password"
                required
                class="field"
                type="password"
                :autocomplete="registering ? 'new-password' : 'current-password'"
                :minlength="registering ? 3 : undefined"
                maxlength="128"
                :placeholder="registering ? '3–128 位密码' : '请输入密码'"
              />
            </label>
            <label v-if="registering" style="flex: 1 1 220px">
              确认密码
              <input class="field" name="confirm" type="password" required autocomplete="new-password" placeholder="再次输入密码" />
            </label>
            <button type="submit" class="btn primary" :disabled="loggingIn || platform.checkingServer">
              <AppIcon name="arrow-right" :size="15" />{{ loggingIn ? '提交中…' : registering ? '注册并登录' : '登录' }}
            </button>
          </form>
          <p v-if="error" class="notice" role="alert">
            <strong>{{ registering ? '注册失败' : '登录失败' }}</strong> · {{ error.message }}
            <span v-if="error.status" class="sub">（HTTP {{ error.status }} · {{ error.code }}）</span>
            <template v-if="error.traceId">
              · traceId <code>{{ error.traceId }}</code>
              <button class="link" @click="copyTrace(error.traceId)">复制</button>
            </template>
          </p>
        </div>

      </template>
    </template>
  </article>
</template>

<style scoped>
.loginPage { width:100%; max-width:830px; margin:0 auto; }
.loginPage .spread { flex-wrap:wrap; gap:10px; }
</style>
