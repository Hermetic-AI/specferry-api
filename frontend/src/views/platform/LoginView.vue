<script setup lang="ts">
import { brand } from '@/brand'
import { computed, onMounted, ref, watch } from 'vue'
import { isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { LoginProviderSummary } from '@/api/types'
import { useRouter } from 'vue-router'
import { isDesktopRuntime } from '@/desktop'
import { desktopPlatformBridge, type DesktopPlatformTestResult } from '@/api/http'
import { usePlatform, platformErrorInfo, type PlatformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import AppLogo from '@/components/base/AppLogo.vue'

/**
 * 平台登录页：
 * - 网页端登录后才能进入工作台，桌面端未登录时可使用本地集合。
 * - 桌面端（D06）：未连接团队服务时隐藏不可用登录入口，说明需先配置团队服务；
 *   也支持在登录页直接配置服务地址并检测连接；服务不可达时仍可返回本地工作台。
 * - 第三方登录（25 号方案）：按 /meta 的 loginProviders 渲染「使用 ×× 登录」；
 *   自定义登录接口在卡片内切换成账号密码表单，OpenID Connect 整页跳转 /start。
 * - allowRegister=false 时隐藏「注册账号」入口。
 */
const router = useRouter()
const platform = usePlatform()
const ui = useUi()

const isDesktop = isDesktopRuntime()
const hasDesktopBridge = !!desktopPlatformBridge()

const registering = ref(false)
const username = ref('')
const visible = ref({ password: false, confirm: false })
const passwordFields = computed(() =>
  registering.value ? (['password', 'confirm'] as const) : (['password'] as const),
)
const loggingIn = ref(false)
const error = ref<PlatformErrorInfo | null>(null)

/* ---------------- 第三方登录 ---------------- */

const providers = computed<LoginProviderSummary[]>(() => platform.meta?.loginProviders ?? [])
const canRegister = computed(() => platform.meta?.allowRegister !== false)

/** 正在用第三方账号密码登录的方式（卡片内切换成表单） */
const activeProvider = ref<LoginProviderSummary | null>(null)
const providerUsername = ref('')
const providerPassword = ref('')
const providerBusy = ref(false)
const providerError = ref('')

function openProviderForm(p: LoginProviderSummary): void {
  activeProvider.value = p
  providerUsername.value = ''
  providerPassword.value = ''
  providerError.value = ''
}

function cancelProviderForm(): void {
  activeProvider.value = null
  providerError.value = ''
}

async function enterAfterLogin(account: { displayName?: string; username?: string }): Promise<void> {
  const redirect = typeof router.currentRoute.value.query.redirect === 'string'
    ? router.currentRoute.value.query.redirect
    : ''
  const back = /^\/(?![\\/])/.test(redirect) && router.resolve(redirect).name !== 'login'
  await router.replace(back ? redirect : platform.projects.length ? '/api' : '/projects')
  ui.toast(`已登录：${account.displayName ?? ''}（${account.username ?? ''}）`)
}

async function onProviderLogin(): Promise<void> {
  const provider = activeProvider.value
  if (!provider || providerBusy.value) return
  if (!providerUsername.value.trim() || !providerPassword.value) {
    providerError.value = '请填写第三方账号与密码'
    return
  }
  providerBusy.value = true
  providerError.value = ''
  try {
    const account = await platformApi.externalLogin(provider.code, {
      username: providerUsername.value.trim(),
      password: providerPassword.value,
    })
    await platform.completeExternalLogin(account)
    await enterAfterLogin(account)
  } catch (err) {
    const info = platformErrorInfo(err)
    // 失败对外统一 401：不区分「账号不存在 / 已停用 / 密码错 / 对方系统故障」
    providerError.value =
      info.status === 401 || info.status === 0
        ? '登录失败，请稍后重试或联系管理员'
        : info.message
  } finally {
    providerBusy.value = false
  }
}

function startOidc(p: LoginProviderSummary): void {
  window.location.href = platformApi.providerStartUrl(p.code)
}

const desktopBase = ref(platform.desktopPlatform.baseUrl || '')
const configuringDesktop = ref(false)
const desktopConfigError = ref('')
const testingDesktop = ref(false)
const desktopTest = ref<DesktopPlatformTestResult | null>(null)

const loginBlockedDesktop = computed(() => isDesktop && !platform.loginAvailable)
// 品牌构建不展示默认的纸船场景：有品牌背景图时使用它，否则退回主题色渐变
const hasScene = computed(() => !brand.custom || !!brand.scene)
const sceneStyle = computed(() =>
  brand.custom ? { '--scene': brand.scene ? `url("${brand.scene}")` : 'none' } : undefined,
)

function switchMode(): void {
  registering.value = !registering.value
  username.value = ''
  error.value = null
  visible.value = { password: false, confirm: false }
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
  visible.value = { password: false, confirm: false }
  error.value = null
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
  <article class="loginPage" :class="{ registering, scene: hasScene }" :style="sceneStyle">
    <!-- 品牌构建（未提供背景图时）：大号半透明标志水印 + 版权页脚，参照企业门户样式 -->
    <img v-if="brand.custom && !brand.scene" class="watermark" :src="brand.logoLight" alt="" />
    <header class="loginHeader">
      <div class="identity"><AppLogo lockup />{{ brand.name }}</div>
      <button v-if="isDesktop && !platform.isOnline" class="back" @click="enterWorkbench">
        <AppIcon name="chevron-left" :size="16" />返回本地工作台
      </button>
      <button class="theme" aria-label="切换主题" title="切换主题" @click="ui.toggleTheme()">
        <AppIcon :name="ui.theme === 'dark' ? 'sun' : 'moon'" :size="19" />
      </button>
    </header>

    <div class="intro">
      <p v-if="brand.custom" class="slogan">{{ brand.slogan ?? '欢迎使用' + brand.name }}</p>
      <p v-else>让 <span>API</span> 协作更简单</p>
      <p v-if="brand.custom && brand.sloganNote" class="note">{{ brand.sloganNote }}</p>
      <ul>
        <li><AppIcon name="braces" :size="19" />接口设计</li>
        <li><AppIcon name="terminal" :size="19" />在线调试</li>
        <li><AppIcon name="book-open" :size="19" />文档共享</li>
      </ul>
    </div>

    <section class="loginCard">
      <p v-if="platform.sessionExpired" class="notice" role="status">
        会话已过期，在线读写已暂停。请重新登录并核对本机草稿。系统不会自动重发结果未知的写请求。
      </p>

      <div v-if="loginBlockedDesktop" class="actions">
        <h1>连接团队服务</h1>
        <p v-if="!hasDesktopBridge || !platform.desktopPlatform.available" class="notice">
          当前桌面版本仅支持本地模式，可继续使用本地集合、环境、场景与历史。
        </p>
        <template v-else>
          <p class="sub">
            连接团队服务后即可登录。切换服务会清除在线会话，草稿与映射按服务和账号分别保存。
          </p>
          <label>
            团队服务地址
            <input
              v-model="desktopBase"
              class="field mono"
              placeholder="https://team.example.com/api"
              :disabled="configuringDesktop"
              @keydown.enter="onConfigureDesktop"
            />
          </label>
          <button class="btn primary" :disabled="configuringDesktop || !desktopBase.trim()" @click="onConfigureDesktop">
            {{ configuringDesktop ? '连接配置中…' : '连接团队服务' }}<AppIcon name="arrow-right" :size="16" />
          </button>
          <button class="btn" :disabled="testingDesktop" @click="onTestDesktop">
            <AppIcon name="refresh-cw" :size="15" />{{ testingDesktop ? '检测中…' : '连接检测' }}
          </button>
          <p v-if="desktopConfigError" class="notice" role="alert">{{ desktopConfigError }}</p>
          <div v-if="desktopTest" class="notice" :class="{ ok: desktopTest.ok }" role="status">
            <b>{{ desktopTest.ok ? '连接检测通过' : '连接检测未通过' }}</b>
            <template v-if="desktopTest.error"> · {{ desktopTest.error }}</template>
            <p class="sub">
              meta（服务元信息）{{ desktopTest.steps.meta ? '通过' : '失败' }} ·
              me（会话状态）{{ desktopTest.steps.me ? '通过' : '失败' }} ·
              CSRF Cookie {{ desktopTest.steps.csrfCookie ? '通过' : '失败' }}
            </p>
          </div>
          <p class="sub">也可以先使用本地工作台，稍后在「项目设置 → 桌面端平台连接」中配置。</p>
        </template>
      </div>

      <template v-else>
        <div v-if="platform.isOnline && platform.user" class="actions">
          <h1>当前已登录</h1>
          <p>{{ platform.user.displayName }}（{{ platform.user.username }}）</p>
          <button class="btn primary" @click="enterWorkbench">进入在线工作台</button>
          <button class="btn" @click="onLogout">退出登录</button>
        </div>

        <template v-else>
          <!-- 第三方登录（自定义登录接口）：卡片内切换成对方的账号密码表单 -->
          <template v-if="activeProvider">
            <h1>使用{{ activeProvider.displayName }}登录</h1>
            <p class="description">输入 {{ activeProvider.displayName }} 的账号密码，登录后进入工作台。</p>
            <form method="post" @submit.prevent="onProviderLogin">
              <div>
                <label for="provider-username">账号</label>
                <div class="inputBox">
                  <AppIcon name="user" :size="18" />
                  <input
                    id="provider-username"
                    v-model="providerUsername"
                    name="username"
                    required
                    class="field"
                    autocomplete="username"
                    autocapitalize="none"
                    spellcheck="false"
                    placeholder="第三方账号"
                  />
                </div>
              </div>
              <div>
                <label for="provider-password">密码</label>
                <div class="inputBox">
                  <AppIcon name="lock-keyhole" :size="18" />
                  <input
                    id="provider-password"
                    v-model="providerPassword"
                    name="password"
                    required
                    class="field secret"
                    type="password"
                    autocomplete="current-password"
                    maxlength="128"
                    placeholder="第三方密码"
                  />
                </div>
              </div>
              <p v-if="providerError" class="notice" role="alert">
                <strong>登录失败</strong> · {{ providerError }}
              </p>
              <button type="submit" class="btn primary" :disabled="providerBusy">
                {{ providerBusy ? '登录中…' : '登录' }}
                <AppIcon v-if="!providerBusy" name="arrow-right" :size="18" />
              </button>
            </form>
            <p class="switchMode">
              <button type="button" class="link" :disabled="providerBusy" @click="cancelProviderForm">
                返回账号密码登录
              </button>
            </p>
          </template>

          <template v-else>
          <h1>{{ registering ? '注册账号' : '平台登录' }}</h1>
          <p v-if="registering" class="description">首次登录后将自动创建个人空间。</p>
          <p v-else class="description">
            {{ isDesktop ? '登录后进入在线项目，本地集合保留在此设备。' : '登录后即可访问团队空间和在线项目。' }}
          </p>
          <form :key="String(registering)" method="post" @submit.prevent="onLogin">
            <div>
              <label for="login-username">用户名</label>
              <div class="inputBox">
                <AppIcon name="user" :size="18" />
                <input
                  id="login-username"
                  v-model="username"
                  name="username"
                  required
                  class="field"
                  autocomplete="username"
                  autocapitalize="none"
                  spellcheck="false"
                  :pattern="registering ? '[a-zA-Z0-9_.\\-]{1,48}' : undefined"
                  :aria-describedby="registering ? 'username-help' : undefined"
                  placeholder="请输入用户名"
                />
              </div>
              <p v-if="registering" id="username-help" class="sub">
                最多 48 位，可用英文字母、数字、点、短横线和下划线。
              </p>
            </div>
            <div v-for="field in passwordFields" :key="field">
              <label :for="'login-' + field">{{ field === 'confirm' ? '确认密码' : '密码' }}</label>
              <div class="inputBox">
                <AppIcon name="lock-keyhole" :size="18" />
                <input
                  :id="'login-' + field"
                  :name="field"
                  required
                  class="field secret"
                  :type="visible[field] ? 'text' : 'password'"
                  :autocomplete="registering ? 'new-password' : 'current-password'"
                  :minlength="registering ? 3 : undefined"
                  maxlength="128"
                  :placeholder="field === 'confirm' ? '请再次输入密码' : registering ? '请输入 3–128 位密码' : '请输入密码'"
                />
                <button
                  type="button"
                  class="reveal"
                  :aria-label="(visible[field] ? '隐藏' : '显示') + (field === 'confirm' ? '确认密码' : '密码')"
                  @click="visible[field] = !visible[field]"
                >
                  <svg class="ic" width="18" height="18" viewBox="0 0 24 24" aria-hidden="true">
                    <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12Z" />
                    <circle cx="12" cy="12" r="3" />
                    <path v-if="visible[field]" d="m3 3 18 18" />
                  </svg>
                </button>
              </div>
            </div>
            <p v-if="error" class="notice" role="alert">
              <strong>{{ registering ? '注册失败' : '登录失败' }}</strong> · {{ error.message }}
              <span v-if="error.status" class="sub">（HTTP {{ error.status }} · {{ error.code }}）</span>
              <template v-if="error.traceId">
                · traceId <code>{{ error.traceId }}</code>
                <button type="button" class="link" @click="copyTrace(error.traceId)">复制</button>
              </template>
            </p>
            <button type="submit" class="btn primary" :disabled="loggingIn || platform.checkingServer">
              {{ loggingIn ? '提交中…' : registering ? '注册并登录' : '登录' }}
              <AppIcon v-if="!loggingIn" name="arrow-right" :size="18" />
            </button>
          </form>
          <p class="switchMode">
            <template v-if="registering">已有账号？<button type="button" class="link" :disabled="loggingIn" @click="switchMode">返回登录</button></template>
            <template v-else-if="canRegister">还没有账号？<button type="button" class="link" :disabled="loggingIn" @click="switchMode">注册账号</button></template>
            <template v-else>还没有账号？请联系平台管理员开通。</template>
          </p>
          <!-- 第三方登录入口：按 /meta 的 loginProviders 渲染 -->
          <template v-if="providers.length && !registering">
            <div class="divider" role="separator">或使用以下方式登录</div>
            <button
              v-for="p in providers"
              :key="p.code"
              type="button"
              class="btn providerBtn"
              @click="p.kind === 'OIDC' ? startOidc(p) : openProviderForm(p)"
            >
              <AppIcon :name="p.kind === 'OIDC' ? 'globe' : 'link'" :size="16" />
              使用{{ p.displayName }}登录
            </button>
          </template>
          </template>
        </template>
      </template>
    </section>    <footer v-if="brand.custom && brand.copyright" class="copyright">{{ brand.copyright }}</footer>
  </article>
</template>

<style scoped>
.loginPage {
  --gutter: clamp(24px, 3.8vw, 76px);
  --scene: url('@/assets/login-bay.webp');
  position: relative;
  isolation: isolate;
  flex: none;
  min-height: 100%;
  display: grid;
  grid-template-columns: 56% 44%;
  align-items: center;
  background: var(--light);
  padding-block: 90px;
  font-family: 'Segoe UI', 'Microsoft YaHei UI', 'PingFang SC', sans-serif;
}
.loginPage::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  background: var(--scene) 28% 42% / cover no-repeat;
}
:global(body.dark .loginPage.scene::before) {
  background-color: #355887;
  background-blend-mode: multiply;
}
.loginPage:not(.scene) {
  /* 品牌主色的柔和光斑渐变，替代默认照片场景 */
  background:
    radial-gradient(46% 60% at 82% 12%, color-mix(in srgb, var(--solid) 13%, transparent), transparent 72%),
    radial-gradient(56% 52% at 8% 92%, color-mix(in srgb, var(--brand-mark, var(--accent)) 8%, transparent), transparent 70%),
    linear-gradient(168deg, color-mix(in srgb, var(--solid) 10%, var(--bg)), var(--bg) 56%, color-mix(in srgb, var(--solid) 7%, var(--bg)));
}
.watermark {
  position: absolute;
  left: 4%;
  bottom: -6%;
  width: min(44vw, 600px);
  opacity: .07;
  pointer-events: none;
  user-select: none;
}
.copyright {
  position: absolute;
  inset: auto 0 12px;
  text-align: center;
  font-size: 12px;
  color: var(--muted);
}
.loginHeader {
  position: absolute;
  inset: clamp(20px, 4vh, 44px) var(--gutter) auto;
  display: flex;
  align-items: center;
  gap: 18px;
}
.identity {
  --logo-sail: var(--accent);
  --logo-hull: var(--accent);
  display: flex;
  align-items: center;
  gap: 8px;
  margin-right: auto;
  color: var(--ink);
  font-size: 25px;
  font-weight: 700;
  letter-spacing: -.9px;
}
.theme {
  width: 38px;
  height: 38px;
  border-radius: 50%;
  background: color-mix(in srgb, var(--bg) 58%, transparent);
  box-shadow: var(--control-shadow);
}
.theme:hover {
  background: var(--bg);
}
.intro {
  position: absolute;
  top: 26%;
  left: 28%;
  transform: translate(-50%, -50%);
  color: var(--ink);
  white-space: nowrap;
  text-align: center;
}
.intro p {
  font-size: clamp(34px, 3.25vw, 58px);
  line-height: 1.25;
  letter-spacing: -.035em;
  font-weight: 700;
}
.intro span, .intro .ic {
  color: var(--brand-mark, var(--accent));
}
/* 品牌标语：比默认字号收敛一档，副标题用宽字距的企业门户样式 */
.intro p.slogan {
  font-size: clamp(26px, 2.6vw, 46px);
  letter-spacing: -.01em;
}
.intro p.note {
  margin-top: clamp(10px, 1.6vh, 18px);
  font-size: clamp(13px, 1.05vw, 18px);
  font-weight: 500;
  letter-spacing: .32em;
  text-indent: .32em;
  color: var(--muted);
}
.intro ul, .intro li {
  display: flex;
  align-items: center;
  justify-content: center;
}
.intro ul {
  margin: clamp(16px, 2.4vh, 26px) 0 0;
  padding: 0;
  color: var(--text);
  font-size: clamp(14px, 1.08vw, 18px);
}
.intro li {
  gap: 8px;
  padding-inline: 1.3em;
  line-height: 1.05;
}
.intro li + li {
  border-left: 1px solid color-mix(in srgb, var(--muted) 35%, transparent);
}
.loginCard {
  grid-column: 2;
  width: min(clamp(410px, 32vw, 464px), 100% - var(--gutter));
  margin-left: clamp(0px, 10vw - 110px, 88px);
  padding: clamp(32px, 3vw, 44px) clamp(32px, 3vw, 44px) 24px;
  border-radius: 24px;
  background: color-mix(in srgb, var(--bg) 96%, transparent);
  box-shadow: 0 20px 65px -15px color-mix(in srgb, var(--accent) 19%, transparent),
              0 4px 16px color-mix(in srgb, var(--rail) 4%, transparent);
  overflow-wrap: anywhere;
}
h1 {
  font-size: 30px;
  font-weight: 700;
}
.description, .switchMode {
  color: var(--muted);
  margin-top: 8px;
}
form, .actions {
  display: grid;
  gap: 21px;
  grid-template-columns: minmax(0, 1fr);
}
form {
  margin-top: 30px;
}
.actions {
  margin-bottom: 14px;
}
label {
  display: block;
  color: var(--ink);
  font-weight: 600;
  font-size: 14px;
}
.inputBox {
  position: relative;
  margin-top: 9px;
}
.inputBox > .ic, .reveal {
  position: absolute;
  top: 50%;
  transform: translateY(-50%);
  color: var(--muted);
}
.inputBox > .ic {
  left: 15px;
  pointer-events: none;
}
.inputBox:focus-within > .ic, .reveal:hover {
  color: var(--accent);
}
.inputBox .field {
  padding-inline: 44px 14px;
  height: 48px;
  font-size: 15px;
  border-radius: 10px;
}
.inputBox .secret {
  padding-right: 48px;
}
.field::placeholder {
  color: var(--faint);
  font-size: 14px;
}
.reveal {
  right: 2px;
  width: 44px;
  height: 44px;
  border-radius: var(--r);
}
.reveal .ic {
  --sz: 18px;
}
.secret::-ms-reveal {
  display: none;
}
#username-help {
  margin-top: 6px;
}
.loginCard .primary {
  gap: 10px;
  height: 48px;
  margin-top: 7px;
  font-size: 16px;
  font-weight: 600;
  border-radius: 10px;
  box-shadow: 0 5px 12px color-mix(in srgb, var(--solid) 19%, transparent);
  outline-offset: 3px;
}
button {
  transition: var(--control-transition), transform .15s;
}
.primary:enabled:active {
  transform: translateY(1px);
}
.switchMode {
  margin-top: 20px;
  text-align: center;
}
.switchMode .link {
  font-size: inherit;
  font-weight: 600;
  padding-block: 4px;
}
.divider {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--muted);
  font-size: 12.5px;
  margin-top: 18px;
}
.divider::before,
.divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--line);
}
.providerBtn {
  width: 100%;
  height: 42px;
  gap: 8px;
  margin-top: 12px;
  font-size: 14px;
  border-radius: 10px;
}
.link:hover {
  text-decoration: underline;
  text-underline-offset: 4px;
}
.notice {
  margin: 0;
  line-height: 1.7;
}
.loginCard > .notice {
  margin-bottom: 18px;
}
.notice[role='alert'] {
  background: color-mix(in srgb, var(--red) 7%, var(--bg));
}
.notice[role='alert'] strong {
  color: var(--red);
}
@media (max-height: 850px) {
  .loginPage {
    padding-block: 82px 28px;
  }
  .registering .loginCard {
    padding-block: 28px 16px;
  }
  .registering form {
    margin-top: 20px;
    gap: 16px;
  }
}
@media (max-width: 960px) {
  .loginPage {
    display: flex;
    flex-direction: column;
    justify-content: center;
    padding: 120px 20px 48px;
  }
  .intro {
    display: none;
  }
  .watermark {
    display: none;
  }
  .loginCard {
    margin: 0;
    width: min(100%, 440px);
  }
  .loginPage::before {
    background-position: right center;
  }
}
@media (max-width: 600px) {
  .loginPage {
    --gutter: 18px;
    padding: 80px 16px 28px;
  }
  .loginHeader {
    top: 18px;
    gap: 8px;
  }
  .identity {
    gap: 4px;
    font-size: 20px;
  }
  .identity svg, .identity img, .theme {
    width: 32px;
    height: 32px;
  }
  .back {
    font-size: 12px;
  }
  .loginCard {
    border-radius: 20px;
    padding: 28px clamp(18px, 6vw, 32px) 16px;
  }
  h1 {
    font-size: 26px;
  }
  form {
    margin-top: 24px;
    gap: 18px;
  }
  .inputBox .field {
    font-size: 16px;
  }
}
@media (max-width: 960px) and (min-height: 740px) and (max-aspect-ratio: 3/4) {
  .loginPage:not(.registering) {
    --mast: clamp(190px, 100svh - 580px, 380px);
    padding-top: var(--mast);
    justify-content: flex-start;
  }
  .loginPage:not(.registering)::before {
    /* Keep the sailboat above the form, with the hull just above its top edge. */
    height: calc(var(--mast) * 1.22);
    background-size: auto 140%;
    background-position: min(0px, 50vw - var(--mast) * .86) bottom;
    mask-image: linear-gradient(to bottom, black 64%, transparent);
  }
}
</style>
