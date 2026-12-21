<!--
  自动化测试页 · 运行栏（方案 P0·02/08）
  一行吸顶运行栏：执行方式 / 迭代 / 并发 / 开关 / 认证 chip（含认证弹层）/ 运行与停止。
  所有状态经 v-model 式 update:* 事件回传父层，本组件只持有认证弹层的局部表单状态。
-->
<template>
  <div class="runBar">
    <!-- 执行方式：title 以「模式」开头（e2e 依赖 select[title^="模式"]） -->
    <label class="row" style="gap: 4px">
      <span class="sub" style="margin: 0">执行方式</span>
      <select
        class="field compactField"
        :value="execMode"
        :disabled="running"
        title="模式 × 协议统一支持表：不可用的执行模式对当前计划协议禁用并说明原因"
        @change="emit('update:execMode', ($event.target as HTMLSelectElement).value)"
      >
        <option
          v-for="opt in modeOptions"
          :key="opt.mode"
          :value="opt.mode"
          :disabled="!opt.supported && opt.mode !== execMode"
          :title="opt.reason"
        >
          {{ opt.label }}{{ opt.supported ? '' : '（协议不支持）' }}
        </option>
      </select>
    </label>

    <!-- 迭代次数：label 包裹 input，e2e 用 getByLabel('迭代次数') 定位 -->
    <label class="row" style="gap: 4px">
      <input
        class="field compactField"
        type="number"
        min="1"
        step="1"
        :value="iterations"
        :disabled="running"
        style="width: 64px"
        aria-label="迭代次数"
        @change="emit('update:iterations', intValue($event, 1))"
      />
      <span class="sub">迭代次数</span>
    </label>

    <!-- 并发度：1-8 -->
    <label class="row" style="gap: 4px">
      <input
        class="field compactField"
        type="number"
        min="1"
        max="8"
        step="1"
        :value="concurrency"
        :disabled="running"
        style="width: 64px"
        aria-label="并发度"
        @change="emit('update:concurrency', intValue($event, 1, 8))"
      />
      <span class="sub">并发度</span>
    </label>

    <!-- 断言失败即停 -->
    <label class="row" style="gap: 4px">
      <input
        type="checkbox"
        :checked="assertStop"
        :disabled="running"
        @change="emit('update:assertStop', ($event.target as HTMLInputElement).checked)"
      />
      <span class="sub">断言失败后立即停止</span>
    </label>

    <!-- 写操作显式放行 -->
    <label class="row" style="gap: 4px">
      <input
        type="checkbox"
        :checked="allowWrite"
        :disabled="running"
        @change="emit('update:allowWrite', ($event.target as HTMLInputElement).checked)"
      />
      <span class="sub">允许执行写操作（POST / PUT / PATCH / DELETE，默认不勾选）</span>
    </label>

    <!-- 保留响应正文 -->
    <label class="row" style="gap: 4px">
      <input
        type="checkbox"
        :checked="keepBodies"
        :disabled="running"
        @change="emit('update:keepBodies', ($event.target as HTMLInputElement).checked)"
      />
      <span class="sub">保留响应正文</span>
    </label>

    <!-- 变量保留（P1·17）：默认丢弃本次运行改写的环境变量 -->
    <label class="row" style="gap: 4px" title="运行中脚本 setEnv / 提取改写的环境变量，默认在运行结束后丢弃">
      <input
        type="checkbox"
        :checked="keepVars"
        :disabled="running"
        @change="emit('update:keepVars', ($event.target as HTMLInputElement).checked)"
      />
      <span class="sub">变量保留</span>
    </label>

    <!-- 失败自动重试（P1·15）：仅只读请求，写操作不重试 -->
    <label class="row" style="gap: 4px" title="只读请求（GET / HEAD / OPTIONS）出错后自动重试；写操作不重试；报告保留尝试次数">
      <input
        class="field compactField"
        type="number"
        min="0"
        max="3"
        step="1"
        :value="retry"
        :disabled="running"
        style="width: 52px"
        aria-label="自动重试次数"
        @change="emit('update:retry', intValue($event, 0, 3))"
      />
      <span class="sub">自动重试</span>
    </label>

    <!-- Cookie：查看 / 清空本地 Cookie 容器 + 运行前从空开始（P1·22） -->
    <label class="row" style="gap: 4px" title="勾选后每次运行开始时清空本地 Cookie 容器，从空 Cookie 开始；仅桌面端本地 Agent 保存 Cookie">
      <input
        type="checkbox"
        :checked="cookieIsolated"
        :disabled="running"
        @change="emit('update:cookieIsolated', ($event.target as HTMLInputElement).checked)"
      />
      <span class="sub">从空 Cookie 开始</span>
    </label>
    <button type="button" class="btn small" :disabled="running" title="查看 / 清空本地 Cookie 容器" @click="emit('open-cookies')">
      <AppIcon name="globe" :size="14" />
      Cookie
    </button>

    <!-- 认证 chip + 弹层 -->
    <span class="authWrap">
      <button type="button" class="btn small" :disabled="running" @click="authOpen = !authOpen">
        <AppIcon name="key" :size="14" />
        认证 · {{ authStep ? '先取 token' : authOverrideType ? '临时' + authOverrideType : authType || '无需认证' }}
      </button>

      <div v-if="authOpen" class="authPanel">
        <!-- 第一组：沿用集合 / 目录认证 -->
        <label class="authRow">
          <input type="radio" name="runbar-auth-mode" :checked="!tempOn" @change="pickInherit" />
          <span>沿用集合 / 目录认证</span>
        </label>
        <div v-if="!tempOn" class="sub" style="margin: 2px 0 0 22px">
          生效：{{ authType }} · 来源 {{ authSource }}
        </div>
        <div v-if="!tempOn && online" class="sub" style="margin: 2px 0 0 22px">
          在线项目的集合认证与公共请求头保存在本机、不上传
        </div>

        <!-- 第二组：临时指定，仅本次运行 -->
        <label class="authRow" style="margin-top: 8px">
          <input type="radio" name="runbar-auth-mode" :checked="tempOn" @change="pickTemp" />
          <span>临时指定，仅本次运行</span>
        </label>
        <div v-if="tempOn" class="tempForm">
          <select
            class="field compactField"
            style="width: 100%"
            :value="tempType"
            aria-label="临时认证类型"
            @change="onTempType($event)"
          >
            <option v-for="t in AUTH_TYPES" :key="t" :value="t">{{ t }}</option>
          </select>

          <!-- Bearer / JWT：单个 Token 输入 -->
          <input
            v-if="tempType === 'Bearer Token'"
            class="field compactField"
            type="password"
            style="width: 100%"
            placeholder="粘贴 Token"
            aria-label="临时 Bearer Token"
            :value="tempToken"
            @input="onTempInput('token', $event)"
          />
          <input
            v-else-if="tempType === 'JWT Bearer'"
            class="field compactField"
            type="password"
            style="width: 100%"
            placeholder="粘贴 Token"
            aria-label="临时 JWT Token"
            :value="tempJwt"
            @input="onTempInput('jwt', $event)"
          />

          <!-- Basic：用户名 + 密码 -->
          <template v-else-if="tempType === 'Basic Auth'">
            <input
              class="field compactField"
              style="width: 100%"
              placeholder="用户名"
              aria-label="临时 Basic 用户名"
              :value="tempUser"
              @input="onTempInput('user', $event)"
            />
            <input
              class="field compactField"
              type="password"
              style="width: 100%"
              placeholder="密码"
              aria-label="临时 Basic 密码"
              :value="tempPass"
              @input="onTempInput('pass', $event)"
            />
          </template>

          <!-- API Key：名称 + 值 -->
          <template v-else-if="tempType === 'API Key'">
            <input
              class="field compactField"
              style="width: 100%"
              placeholder="名称（如 X-Api-Key）"
              aria-label="临时 API Key 名称"
              :value="tempKeyName"
              @input="onTempInput('keyName', $event)"
            />
            <input
              class="field compactField"
              type="password"
              style="width: 100%"
              placeholder="值"
              aria-label="临时 API Key 值"
              :value="tempKeyValue"
              @input="onTempInput('keyValue', $event)"
            />
          </template>

          <!-- OAuth 2.0：Access Token -->
          <input
            v-else
            class="field compactField"
            type="password"
            style="width: 100%"
            placeholder="粘贴 Access Token"
            aria-label="临时 OAuth Access Token"
            :value="tempOauth"
            @input="onTempInput('oauth', $event)"
          />
        </div>

        <!-- 隐私说明 -->
        <div class="mute" style="margin-top: 8px">
          不保存；确认框、报告和导出里都不显示；运行结束即清除。接口自己写了
          Authorization 时以接口为准。
        </div>

        <!-- 第三组：运行前先取 token（P1·16） -->
        <label class="authRow" style="margin-top: 10px">
          <input type="radio" name="runbar-auth-mode" :checked="stepRadioOn" @change="pickStep" />
          <span>运行前先取 token</span>
        </label>
        <div v-if="stepRadioOn" class="tempForm">
          <select
            class="field compactField"
            style="width: 100%"
            aria-label="认证步骤接口"
            :value="stepApiId"
            @change="onStepField('apiId', $event)"
          >
            <option value="">选择登录 / 取 token 接口…</option>
            <option v-for="o in authStepOptions" :key="o.id" :value="o.id">{{ o.label }}</option>
          </select>
          <input
            class="field compactField"
            style="width: 100%"
            placeholder="提取路径，如 $.data.token"
            aria-label="认证步骤提取路径"
            :value="stepPath"
            @input="onStepField('path', $event)"
          />
          <input
            class="field compactField"
            style="width: 100%"
            placeholder="存入运行变量名，如 token"
            aria-label="认证步骤变量名"
            :value="stepVar"
            @input="onStepField('var', $event)"
          />
          <div class="mute" style="font-size: 12px">
            该接口最先单独执行；提取值写入运行变量，并自动以 Bearer 注入其余请求；失败则不发送任何业务请求。
          </div>
        </div>

        <button
          class="link"
          type="button"
          style="margin-top: 6px"
          @click="emit('open-collection-settings')"
        >
          <AppIcon name="settings" :size="14" />
          打开集合设置…
        </button>
      </div>
    </span>

    <span class="grow"></span>

    <!-- 运行动作区：窄屏固定到底部（.runActions / .runSummary 为既有移动端布局契约） -->
    <div class="row runActions">
      <span class="runSummary">
        {{ runKind === 'scenario' ? '场景 ' + (selectedCount ?? 0) + ' 步' : '已选 ' + (selectedCount ?? 0) + '/' + (totalRunnable ?? 0) }}
        · {{ envName }} · {{ modeLabel }}
      </span>
      <!-- 运行中：停止按钮 + 实时进度 -->
      <template v-if="running && progress">
        <b>已完成 {{ progress.done }}/{{ progress.total }}</b>
        <span class="sub">
          通过 {{ progress.passed }} · 失败 {{ progress.failed }} · 错误 {{ progress.errors }}
        </span>
        <button type="button" class="btn" @click="emit('stop')">
          <AppIcon name="square" :size="14" />
          停止
        </button>
      </template>

      <!-- 右侧运行按钮 -->
      <button class="btn primary" :disabled="running || !canRun" @click="emit('run')">
        <AppIcon name="play" :size="14" />
        {{ running ? '运行中…' : runKind === 'scenario' ? '运行场景' : '运行集合' }}
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'

/** 执行模式下拉选项（父层按「模式 × 协议统一支持表」算好） */
interface ModeOption {
  mode: string
  label: string
  supported: boolean
  reason: string
}

/** 运行实时进度（running 时由父层传入） */
interface RunProgress {
  done: number
  total: number
  passed: number
  failed: number
  errors: number
}

/** 临时认证覆盖对象；null = 清除临时认证，回到沿用集合 */
interface AuthOverride {
  type: string
  token?: string
  cfg?: Record<string, string | undefined>
}

const props = defineProps<{
  /** 是否运行中 */
  running: boolean
  /** 父层已合并权限与 dataCount 判断 */
  canRun: boolean
  /** 运行对象：集合 / 场景 */
  runKind: 'collection' | 'scenario'
  /** 当前执行方式 */
  execMode: string
  /** 执行方式选项（含协议支持情况与原因） */
  modeOptions: ModeOption[]
  iterations: number
  concurrency: number
  assertStop: boolean
  allowWrite: boolean
  keepBodies: boolean
  /** 运行结束后保留脚本改写的环境变量（P1·17） */
  keepVars?: boolean
  /** 只读请求失败自动重试次数 0-3（P1·15） */
  retry?: number
  /** 实时进度；非运行态为 null */
  progress: RunProgress | null
  /** 集合 / 目录级生效认证类型，如 'Bearer Token' / '无需认证' */
  authType: string
  /** 来源说明，如 '集合配置' / '目录「xx」配置' */
  authSource: string
  /** 是否在线项目 */
  online: boolean
  /** 父层记录的临时认证类型（运行结束后被清除时回到 null；chip 与弹层以此为准） */
  authOverrideType?: string | null
  /** 认证步骤配置（P1·16；null = 未启用） */
  authStep?: { apiId: string; path: string; varName: string } | null
  /** 认证步骤候选（当前计划的接口） */
  authStepOptions?: { id: string; label: string }[]
  /** 运行前清空本地 Cookie 容器（P1·22） */
  cookieIsolated?: boolean
  /** 已选步骤数（移动端 runSummary 摘要用） */
  selectedCount?: number
  /** 可运行接口总数 */
  totalRunnable?: number
  /** 当前环境名 */
  envName?: string
  /** 当前执行方式标签 */
  modeLabel?: string
}>()

const emit = defineEmits<{
  (e: 'update:execMode', v: string): void
  (e: 'update:iterations', v: number): void
  (e: 'update:concurrency', v: number): void
  (e: 'update:assertStop', v: boolean): void
  (e: 'update:allowWrite', v: boolean): void
  (e: 'update:keepBodies', v: boolean): void
  (e: 'update:keepVars', v: boolean): void
  (e: 'update:retry', v: number): void
  (e: 'run'): void
  (e: 'stop'): void
  (e: 'auth-change', ov: AuthOverride | null): void
  (e: 'auth-step-change', v: { apiId: string; path: string; varName: string } | null): void
  (e: 'update:cookieIsolated', v: boolean): void
  (e: 'open-cookies'): void
  (e: 'open-collection-settings'): void
}>()

// —— 认证弹层局部状态（仅表单草稿，确认即经 auth-change 上报，不落盘） ——

/** 临时认证类型选项（与集合设置中的认证类型保持一致） */
const AUTH_TYPES = ['Bearer Token', 'Basic Auth', 'API Key', 'JWT Bearer', 'OAuth 2.0'] as const
type TempKey = 'token' | 'jwt' | 'user' | 'pass' | 'keyName' | 'keyValue' | 'oauth'

/** 认证面板开关 */
const authOpen = ref(false)
/** 是否选中「临时指定，仅本次运行」 */
const tempOn = ref(false)
const tempType = ref<(typeof AUTH_TYPES)[number]>('Bearer Token')
const tempToken = ref('')
const tempJwt = ref('')
const tempUser = ref('')
const tempPass = ref('')
const tempKeyName = ref('')
const tempKeyValue = ref('')
const tempOauth = ref('')

/** 当前临时认证覆盖对象；未选临时或关键字段全空时为 null（即沿用集合） */
const override = computed<AuthOverride | null>(() => {
  if (!tempOn.value) return null
  if (tempType.value === 'Bearer Token') {
    const token = tempToken.value.trim()
    return token ? { type: 'Bearer Token', token } : null
  }
  if (tempType.value === 'JWT Bearer') {
    const jwtToken = tempJwt.value.trim()
    return jwtToken ? { type: 'JWT Bearer', cfg: { jwtToken } } : null
  }
  if (tempType.value === 'Basic Auth') {
    const username = tempUser.value
    const password = tempPass.value
    return username || password ? { type: 'Basic Auth', cfg: { username, password } } : null
  }
  if (tempType.value === 'API Key') {
    const apiKeyName = tempKeyName.value
    const apiKeyValue = tempKeyValue.value
    return apiKeyName || apiKeyValue ? { type: 'API Key', cfg: { apiKeyName, apiKeyValue } } : null
  }
  const oauth2Token = tempOauth.value.trim()
  return oauth2Token ? { type: 'OAuth 2.0', cfg: { oauth2Token } } : null
})

// —— 认证步骤（P1·16）草稿状态 ——
/** 单选按钮的本地选中态（配置尚未填好时也保持展开） */
const stepRadioOn = ref(false)
const stepApiId = ref('')
const stepPath = ref('$.data.token')
const stepVar = ref('token')

/** 认证步骤字段变化：构造配置上报（缺接口或路径为空时视为未启用） */
function onStepField(key: 'apiId' | 'path' | 'var', e: Event) {
  const v = (e.target as HTMLInputElement | HTMLSelectElement).value
  if (key === 'apiId') stepApiId.value = v
  else if (key === 'path') stepPath.value = v
  else stepVar.value = v
  emit('auth-step-change', buildStepCfg())
}

function buildStepCfg(): { apiId: string; path: string; varName: string } | null {
  const apiId = stepApiId.value
  const path = stepPath.value.trim()
  const varName = stepVar.value.trim() || 'token'
  return apiId && path ? { apiId, path, varName } : null
}

/** 选「先取 token」：关闭临时认证，恢复草稿并上报 */
function pickStep() {
  const cur = props.authStep
  if (cur) {
    stepApiId.value = cur.apiId
    stepPath.value = cur.path
    stepVar.value = cur.varName
  }
  stepRadioOn.value = true
  tempOn.value = false
  emit('auth-change', null)
  emit('auth-step-change', buildStepCfg())
}

// 父层覆盖状态（如运行结束被清除）与本组件草稿保持一致；组件挂载时若已有覆盖则恢复临时选中态
watch(
  () => props.authOverrideType ?? null,
  (v) => {
    if (v) {
      tempOn.value = true
      if (AUTH_TYPES.includes(v as (typeof AUTH_TYPES)[number])) tempType.value = v as (typeof AUTH_TYPES)[number]
    } else {
      tempOn.value = false
      tempToken.value = ''
      tempJwt.value = ''
      tempUser.value = ''
      tempPass.value = ''
      tempKeyName.value = ''
      tempKeyValue.value = ''
      tempOauth.value = ''
    }
  },
  { immediate: true },
)

/** 选「沿用」：清除临时认证与认证步骤 */
function pickInherit() {
  tempOn.value = false
  stepRadioOn.value = false
  emit('auth-change', null)
  emit('auth-step-change', null)
}

/** 选「临时指定」：按当前草稿上报（可能为 null，等填完再生效），并关闭认证步骤 */
function pickTemp() {
  tempOn.value = true
  stepRadioOn.value = false
  emit('auth-change', override.value)
  emit('auth-step-change', null)
}

/** 切换临时认证类型后立即上报 */
function onTempType(e: Event) {
  const v = (e.target as HTMLSelectElement).value as (typeof AUTH_TYPES)[number]
  tempType.value = v
  emit('auth-change', override.value)
}

/** 临时认证输入变化：写入草稿并按形状构造对象上报 */
function onTempInput(key: TempKey, e: Event) {
  const v = (e.target as HTMLInputElement).value
  if (key === 'token') tempToken.value = v
  else if (key === 'jwt') tempJwt.value = v
  else if (key === 'user') tempUser.value = v
  else if (key === 'pass') tempPass.value = v
  else if (key === 'keyName') tempKeyName.value = v
  else if (key === 'keyValue') tempKeyValue.value = v
  else tempOauth.value = v
  emit('auth-change', override.value)
}

/** 数字输入取整并夹紧到 [min, max]（并发度上限 8） */
function intValue(e: Event, min: number, max?: number): number {
  const raw = Number((e.target as HTMLInputElement).value)
  let v = Number.isFinite(raw) ? Math.trunc(raw) : min
  if (v < min) v = min
  if (max !== undefined && v > max) v = max
  return v
}
</script>

<style scoped>
/* 吸顶运行栏：一行放下全部运行设置，滚动时固定在顶部 */
.runBar {
  position: sticky;
  top: 0;
  z-index: 4;
  background: var(--bg);
  border-bottom: 1px solid var(--line);
  padding: 8px 12px;
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
}

/* 认证弹层的定位锚点 */
.authWrap {
  position: relative;
  display: inline-flex;
}

/* 认证弹层：贴在 chip 下方的小卡片 */
.authPanel {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  width: 340px;
  z-index: 30;
  background: var(--bg);
  border: 1px solid var(--edge);
  border-radius: 8px;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.18);
  padding: 10px 12px;
}

/* 弹层内 radio 行 */
.authRow {
  display: flex;
  gap: 6px;
  align-items: flex-start;
  cursor: pointer;
}

/* 临时认证表单：竖排紧凑输入 */
.tempForm {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 6px 0 0 22px;
}

/* 运行摘要：桌面端由运行栏直接可见性代替（隐藏），窄屏显示（沿用旧版 .runSummary 契约） */
.runSummary {
  display: none;
}
@media (max-width: 760px) {
  .runSummary {
    display: block;
    font-size: 13px;
    overflow-wrap: anywhere;
  }
}
</style>
