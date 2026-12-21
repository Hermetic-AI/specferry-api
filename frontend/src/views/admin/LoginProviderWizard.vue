<script setup lang="ts">
/**
 * 登录方式向导（三步）：
 * ① 选类型（CUSTOM_HTTP 自定义登录接口 / OIDC OpenID Connect）
 * ② 基本信息 + 新用户默认设置（provision）；接口配置由「编辑 JSON / 高级配置」承载，前端透传不解析
 * ③ 测试连接（测试账号密码 → POST /admin/login-providers/test）→ 保存并启用 / 保存暂不启用
 * 密钥用 password 输入框；编辑时留空表示保持不变；保存后列表只显示「已设置」。
 */
import { computed, onMounted, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { LoginProvider, ProviderKind, ProviderTestResponse } from '@/api/admin'
import { management, type ManagedSpace } from '@/api/management'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import type { RoleOption } from '@/components/domain/members/memberView'

const props = defineProps<{ provider?: LoginProvider | null }>()

const emit = defineEmits<{ saved: [] }>()

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const step = ref(1)
const editing = computed(() => !!props.provider)

const kind = ref<ProviderKind>(props.provider?.kind ?? 'CUSTOM_HTTP')
const code = ref(props.provider?.code ?? '')
const displayName = ref(props.provider?.displayName ?? '')
const secret = ref('')

const CONFIG_EXAMPLES: Record<ProviderKind, string> = {
  CUSTOM_HTTP: `{
  "login": {
    "method": "POST",
    "url": "https://sso.example.com/api/logon",
    "contentType": "JSON",
    "fields": [
      { "name": "account", "from": "USERNAME" },
      { "name": "password", "from": "PASSWORD" }
    ],
    "headers": []
  },
  "success": { "path": "code", "equals": "0" },
  "errorMessage": { "path": "message" },
  "token": { "path": "data.token" },
  "userInfo": {
    "method": "GET",
    "url": "https://sso.example.com/api/userInfo",
    "tokenIn": "HEADER", "tokenName": "token", "tokenPrefix": ""
  },
  "mapping": { "subject": "data.account", "displayName": "data.name", "email": "data.email" }
}`,
  OIDC: `{
  "issuer": "https://sso.example.com",
  "clientId": "specferry",
  "scope": "openid profile email",
  "mapping": { "subject": "sub", "displayName": "name", "email": "email" }
}`,
}
// 列表接口不回读 config：编辑时以示例为底稿整体替换，提示管理员粘贴现有配置再改
const configText = ref(CONFIG_EXAMPLES[props.provider?.kind ?? 'CUSTOM_HTTP'])
const configEdited = ref(false)

function onConfigInput(): void {
  configEdited.value = true
}

/* ---------------- 测试连接（第 3 步） ---------------- */

const testUsername = ref('')
const testPassword = ref('')
const testError = ref('')
const testResult = ref<ProviderTestResponse | null>(null)
const testing = ref(false)

async function runTest(): Promise<void> {
  testError.value = ''
  testResult.value = null
  if (!testUsername.value || !testPassword.value) {
    testError.value = '请填写测试账号与密码'
    return
  }
  testing.value = true
  try {
    testResult.value = await admin.testProvider({
      providerId: props.provider?.id,
      username: testUsername.value,
      password: testPassword.value,
    })
  } catch (err) {
    testError.value = admin.errorInfo(err).message
  } finally {
    testing.value = false
  }
}

const autoCreate = ref(props.provider?.provision?.autoCreate ?? true)
const syncProfile = ref(props.provider?.provision?.syncProfile ?? true)
const joinSpaceId = ref(props.provider?.provision?.joinSpace ?? '')
const spaceRole = ref(props.provider?.provision?.spaceRole ?? '')
const projectRole = ref(props.provider?.provision?.projectRole ?? '')

const spaces = ref<ManagedSpace[]>([])
const spaceRoleOptions = ref<RoleOption[]>([])
const projectRoleOptions = ref<RoleOption[]>([])

onMounted(async () => {
  try {
    spaces.value = (await management.list()).filter((s) => s.state === 'ACTIVE')
  } catch {
    spaces.value = []
  }
  if (joinSpaceId.value) await loadSpaceRoles(joinSpaceId.value)
  if (!configText.value.trim()) configText.value = CONFIG_EXAMPLES[kind.value]
})

async function loadSpaceRoles(id: string): Promise<void> {
  spaceRoleOptions.value = []
  projectRoleOptions.value = []
  spaceRole.value = ''
  projectRole.value = ''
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
    /* 留空 */
  }
}

function pickKind(next: ProviderKind): void {
  kind.value = next
  if (!configEdited.value) configText.value = CONFIG_EXAMPLES[next]
}

/* ---------------- 校验与保存 ---------------- */

const step2Valid = computed(() => {
  if (displayName.value.trim().length < 1) return false
  if (!editing.value && !/^[a-zA-Z0-9_-]{1,32}$/.test(code.value.trim())) return false
  if (secret.value && secret.value.length < 8) return false
  return true
})

function parseConfig(): Record<string, unknown> | null {
  try {
    const parsed = JSON.parse(configText.value) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
    return parsed as Record<string, unknown>
  } catch {
    return null
  }
}

const saveError = ref('')
const saving = ref(false)

async function save(withEnabled: boolean): Promise<void> {
  saveError.value = ''
  const config = parseConfig()
  if (!config) {
    saveError.value = '高级配置不是有效的 JSON 对象，请检查后再保存'
    return
  }
  if (!step2Valid.value) {
    saveError.value = '请检查名称与标识'
    return
  }
  saving.value = true
  try {
    await admin.saveProvider(
      {
        code: code.value.trim(),
        kind: kind.value,
        displayName: displayName.value.trim(),
        enabled: withEnabled,
        config,
        ...(secret.value ? { secret: secret.value } : {}),
        provision: {
          autoCreate: autoCreate.value,
          joinSpace: joinSpaceId.value || null,
          spaceRole: spaceRole.value || null,
          projectRole: projectRole.value || null,
          syncProfile: syncProfile.value,
        },
      },
      props.provider?.id,
    )
    ui.closeModal()
    emit('saved')
    ui.toast(withEnabled ? '已保存并启用，登录页会出现「使用 ×× 登录」入口' : '已保存，暂未启用')
    void platform.refreshMeta()
  } catch (err) {
    saveError.value = admin.errorInfo(err).message
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="wizard">
    <div class="steps" aria-label="向导步骤">
      <span :class="{ on: step === 1, done: step > 1 }"><i>{{ step > 1 ? '✓' : '1' }}</i>选择类型</span>
      <em></em>
      <span :class="{ on: step === 2, done: step > 2 }"><i>{{ step > 2 ? '✓' : '2' }}</i>基本信息与新用户默认</span>
      <em></em>
      <span :class="{ on: step === 3 }"><i>3</i>测试连接与保存</span>
    </div>

    <!-- 第 1 步：选类型 -->
    <div v-if="step === 1">
      <button
        v-for="opt in [
          {
            key: 'CUSTOM_HTTP' as ProviderKind,
            name: '自定义登录接口',
            desc: '有现成的「账号 + 密码」登录接口：在登录页输入对方系统的账号密码。',
          },
          {
            key: 'OIDC' as ProviderKind,
            name: 'OpenID Connect',
            desc: '标准的统一认证协议：点一下跳到对方页面授权，回来就登录了。',
          },
        ]"
        :key="opt.key"
        type="button"
        class="typeCard"
        :class="{ on: kind === opt.key }"
        @click="pickKind(opt.key)"
      >
        <span class="ico"><AppIcon :name="opt.key === 'OIDC' ? 'globe' : 'cable'" :size="18" /></span>
        <span><b>{{ opt.name }}</b><span class="sub">{{ opt.desc }}</span></span>
      </button>
      <div class="foot">
        <button class="btn" type="button" @click="ui.closeModal()">取消</button>
        <button class="btn primary" type="button" @click="step = 2">下一步</button>
      </div>
    </div>

    <!-- 第 2 步：基本信息 + provision -->
    <div v-else-if="step === 2">
      <label
        >显示名称（登录页按钮上的文字）
        <input v-model="displayName" maxlength="64" placeholder="如：企业账号" required />
      </label>
      <label v-if="!editing"
        >标识（创建后不可修改）
        <input v-model="code" maxlength="32" required autocomplete="off" spellcheck="false" placeholder="corp" />
        <small>小写字母、数字、短横线或下划线，只出现在登录地址里。</small>
      </label>
      <label
        >密钥（可选；OpenID Connect 的客户端密钥等）
        <input
          v-model="secret"
          type="password"
          autocomplete="new-password"
          :placeholder="editing ? '已设置 · 留空保持不变' : '按类型填写'"
        />
        <small v-if="editing && props.provider?.secretSet">已设置。不填写表示保持不变。</small>
      </label>

      <details open class="configBox">
        <summary>高级配置（JSON，原样提交给服务端）</summary>
        <p v-if="editing" class="sub">
          列表接口不回读已有配置：保存时会用这里的 JSON 整体替换。请先粘贴现有配置，再做修改。
        </p>
        <textarea
          v-model="configText"
          rows="14"
          spellcheck="false"
          aria-label="登录接口配置 JSON"
          @input="onConfigInput"
        ></textarea>
      </details>

      <fieldset class="group">
        <legend>新用户默认设置</legend>
        <label class="switchRow"
          ><input v-model="autoCreate" type="checkbox" /><span
            ><b>自动创建账号</b><small>第三方账号第一次登录时自动创建一个普通账号；关闭后只有已有账号能登录。</small></span
          ></label
        >
        <label class="switchRow"
          ><input v-model="syncProfile" type="checkbox" /><span
            ><b>每次登录同步显示名和邮箱</b><small>对方改了名字，下次登录后跟着改。</small></span
          ></label
        >
        <label
          >默认加入空间
          <select v-model="joinSpaceId" @change="loadSpaceRoles(joinSpaceId)">
            <option value="">暂不加入</option>
            <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">
              {{ s.displayName === 'default' ? '默认空间' : s.displayName }}
            </option>
          </select>
          <small>不加入的话只有个人空间，什么都看不到。建议指定一个业务空间。</small>
        </label>
        <template v-if="joinSpaceId">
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
          </label>
        </template>
        <p class="sub">平台角色固定为无：第三方登录不会让任何人自动成为平台管理员。</p>
      </fieldset>

      <div class="foot">
        <button class="btn" type="button" @click="step = 1">上一步</button>
        <button class="btn primary" type="button" :disabled="!step2Valid" @click="step = 3">下一步</button>
      </div>
    </div>

    <!-- 第 3 步：测试连接 + 保存 -->
    <div v-else class="testStep">
      <div class="flow">
        <div><b><i>1</i>调用登录接口</b><p>按配置组装账号与密码（密码摘要由服务端计算）。</p></div>
        <div><b><i>2</i>检查成功条件</b><p>不满足一律按失败处理，原因只进审计。</p></div>
        <div><b><i>3</i>读取用户信息</b><p>取出账号标识、显示名与邮箱；令牌用完即弃。</p></div>
        <div><b><i>4</i>找到或创建账号</b><p>按新用户默认设置加入空间、授予项目角色。</p></div>
      </div>
      <label
        >测试账号
        <input v-model="testUsername" autocomplete="off" />
      </label>
      <label
        >测试密码
        <input v-model="testPassword" type="password" autocomplete="off" />
      </label>
      <button
        class="btn"
        type="button"
        :disabled="testing || !testUsername || !testPassword"
        @click="runTest"
      >
        {{ testing ? '测试中…' : '测试连接' }}
      </button>
      <div v-if="testError" class="dangerText" role="alert">{{ testError }}</div>
      <div v-if="testResult" class="testResult" :class="{ ok: testResult.ok }">
        <b>{{ testResult.ok ? '测试通过' : '测试未通过' }}</b>
        <div v-for="(s, i) in testResult.steps" :key="i" class="tStep">
          <span>{{ s.label }}</span>
          <span v-if="s.status" class="sub">{{ s.status }}</span>
          <span v-if="s.ms !== undefined" class="ms">{{ s.ms }} ms</span>
        </div>
        <div v-if="testResult.ok" class="sub">
          读到账号标识 {{ testResult.subject || '—' }}
          <template v-if="testResult.displayName"> · 显示名 {{ testResult.displayName }}</template>
          <template v-if="testResult.email"> · 邮箱 {{ testResult.email }}</template>
        </div>
        <div v-else-if="testResult.msg" class="sub">{{ testResult.msg }}</div>
      </div>

      <p v-if="saveError" class="dangerText" role="alert">{{ saveError }}</p>
      <div class="foot">
        <button class="btn" type="button" @click="step = 2">上一步</button>
        <span class="grow"></span>
        <button class="btn" type="button" :disabled="saving" @click="save(false)">保存暂不启用</button>
        <button class="btn primary" type="button" :disabled="saving" @click="save(true)">
          {{ saving ? '保存中…' : '保存并启用' }}
        </button>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
export default { name: 'LoginProviderWizard' }
</script>

<style scoped lang="less">
.steps {
  display: flex;
  gap: 6px;
  align-items: center;
  padding: 0 0 12px;
  border-bottom: 1px solid var(--line);
  margin-bottom: 14px;
}
.steps span {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  color: var(--muted);
  white-space: nowrap;
}
.steps span.on {
  color: var(--ink);
  font-weight: 600;
}
.steps i {
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--hover);
  color: var(--muted);
  font-style: normal;
  font-size: 11.5px;
  font-weight: 700;
  display: grid;
  place-items: center;
}
.steps span.on i {
  background: var(--accent);
  color: #fff;
}
.steps span.done i {
  background: color-mix(in srgb, var(--accent) 18%, transparent);
  color: var(--accent);
}
.steps em {
  flex: 1;
  height: 1px;
  background: var(--line);
}
.wizard label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
}
.wizard input,
.wizard select {
  width: 100%;
  height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.wizard textarea {
  width: 100%;
  padding: 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: 12px/1.6 Consolas, monospace;
  margin-top: 8px;
}
.configBox summary {
  cursor: pointer;
  color: var(--muted);
  margin-top: 14px;
}
.typeCard {
  display: flex;
  gap: 12px;
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px;
  width: 100%;
  justify-content: flex-start;
  text-align: left;
  margin-top: 10px;
  color: var(--text);
}
.typeCard:hover {
  border-color: var(--accent);
}
.typeCard.on {
  border-color: var(--accent);
  background: color-mix(in srgb, var(--accent) 8%, transparent);
}
.typeCard .ico {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: var(--soft, var(--hover));
  color: var(--accent);
  display: grid;
  place-items: center;
  flex: none;
}
.typeCard b {
  display: block;
}
.typeCard .sub {
  display: block;
  font-size: 13px;
  line-height: 1.55;
  color: var(--muted);
}
.group {
  border: 0;
  padding: 0;
  margin: 18px 0 0;
}
.group legend {
  font-weight: 600;
  padding: 0;
}
.switchRow {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  flex-direction: row !important;
  margin-top: 10px !important;
}
.switchRow input {
  width: auto;
  height: auto;
  margin-top: 4px;
  accent-color: var(--accent);
}
.switchRow b {
  display: block;
}
.sub,
.wizard small {
  color: var(--muted);
  display: block;
}
.foot {
  margin-top: 20px;
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  align-items: center;
}
.foot .grow {
  flex: 1;
}
.flow {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin: 12px 0;
}
.flow > div {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 11px 12px;
  background: var(--soft, var(--hover));
}
.flow b {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  margin-bottom: 4px;
}
.flow b i {
  font-style: normal;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: var(--accent);
  color: #fff;
  font-size: 11px;
  display: grid;
  place-items: center;
  flex: none;
}
.flow p {
  font-size: 12.5px;
  color: var(--muted);
  line-height: 1.55;
}
.testStep label {
  max-width: 360px;
}
.testResult {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 10px 12px;
  background: var(--soft, var(--hover));
  font-size: 13px;
  margin-top: 12px;
  max-width: 480px;
}
.testResult.ok {
  border-color: #0f8a6355;
}
.tStep {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 0;
}
.tStep .ms {
  margin-left: auto;
  color: var(--muted);
  font-size: 12px;
}
.dangerText {
  color: var(--danger, #ce4040);
  margin-top: 8px;
}
@media (max-width: 760px) {
  .flow {
    grid-template-columns: 1fr 1fr;
  }
}
</style>
