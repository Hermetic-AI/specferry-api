<script setup lang="ts">
/**
 * 集合设置页（独立页面，非弹窗）：
 * 概览 / 基本设置 / 公共请求配置 / 变量 / 认证 / 前置操作 / 后置操作 / 目录设置 / 高级。
 * 所有修改即时写入 apis.collection（随 workbench.v1 持久化）；目录配置写入 folderConfigs。
 * 目录设置入口通过 `/collection?folder=<g/path>` 直达。
 */
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import AuthConfigFields from '@/components/domain/AuthConfigFields.vue'
import CollectionActionList from '@/components/domain/CollectionActionList.vue'
import { useApis, useOnlineApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import {
  groups,
  type ActionBlock,
  type ActionType,
  type AssertRule,
  type AuthConfig,
  type AuthType,
  type DocVisibility,
  type MatchKey,
  type RequestDefaults,
  type VariableRow,
} from '@/mocks/apis'
import { configIssues, normalizeVariableRows } from '@/utils/collectionConfig'

const route = useRoute()
const router = useRouter()

// 在线项目编辑在线集合（配置按账号存本机，不上传；P0·08）；本地项目保持原逻辑
const apis = usePlatform().isOnline ? useOnlineApis() : useApis()
const project = useProject()
const session = useSession()
const ui = useUi()

const c = computed(() => apis.collection)
const designer = computed(() => session.can('design'))

/** 直达目录设置：/collection?folder=<g/path> */
const folderQuery = computed(() =>
  typeof route.query.folder === 'string' ? route.query.folder : '',
)

type TabKey =
  | 'overview'
  | 'basic'
  | 'common'
  | 'variables'
  | 'auth'
  | 'pre'
  | 'post'
  | 'folder'
  | 'advanced'

/** 左侧导航按职责分组，避免平铺造成层级混乱 */
const navGroups: { title: string; items: { key: TabKey; label: string; icon: string }[] }[] = [
  {
    title: '集合',
    items: [
      { key: 'overview', label: '概览', icon: 'list' },
      { key: 'basic', label: '基本设置', icon: 'pencil' },
    ],
  },
  {
    title: '请求配置',
    items: [
      { key: 'common', label: '公共请求配置', icon: 'sliders-horizontal' },
      { key: 'variables', label: '变量', icon: 'braces' },
      { key: 'auth', label: '认证', icon: 'lock-keyhole' },
    ],
  },
  {
    title: '执行流程',
    items: [
      { key: 'pre', label: '前置操作', icon: 'zap' },
      { key: 'post', label: '后置操作', icon: 'check' },
    ],
  },
  {
    title: '目录与高级',
    items: [
      { key: 'folder', label: '目录设置', icon: 'folder' },
      { key: 'advanced', label: '高级', icon: 'settings' },
    ],
  },
]

const activeTab = ref<TabKey>(folderQuery.value ? 'folder' : 'overview')

const collectionAuthOptions: AuthType[] = [
  '无需认证',
  'Bearer Token',
  'Basic Auth',
  'API Key',
  'JWT Bearer',
  'OAuth 2.0',
  'Digest Auth',
]

const ruleTypes = [
  { value: 'status', label: '状态码' },
  { value: 'statusText', label: '状态文本' },
  { value: 'time', label: '耗时(ms)' },
  { value: 'header', label: '响应头' },
  { value: 'jsonPath', label: 'JSONPath' },
  { value: 'bodyContains', label: '正文包含' },
  { value: 'bodyRegex', label: '正文正则' },
] as const

const ruleOps = ['eq', 'neq', 'lt', 'gt', 'contains', 'notContains', 'matches', 'exists', 'notExists']

const matchKeyOptions: { value: MatchKey; label: string }[] = [
  { value: 'methodPath', label: 'Method & Path（推荐）' },
  { value: 'operationId', label: 'OperationId' },
  { value: 'query', label: 'Query 参数' },
  { value: 'body', label: 'Body 参数' },
  { value: 'header', label: 'Header 参数' },
]

/* ---------------- 概览统计 ---------------- */
const apiCount = computed(() => apis.items.filter((x) => !x.scratch).length)
const enabledHeaderCount = computed(() => c.value.headers.filter((r) => !r[4] && r[0]).length)
const enabledQueryCount = computed(() => c.value.query.filter((r) => !r[4] && r[0]).length)
const enabledVarCount = computed(
  () => normalizeVariableRows(c.value.variables).filter((r) => r.enabled !== false && r.key).length,
)
const preCount = computed(() => c.value.preActions.filter((a) => a.enabled !== false).length)
const postCount = computed(
  () =>
    c.value.postActions.filter((a) => a.enabled !== false).length +
    (c.value.assertRules ?? []).filter((r) => r.enabled !== false).length,
)
const activeEnv = computed(() => project.envs?.[project.envIndex] ?? project.envs?.[0])
const hasBaseUrlVar = computed(
  () => !!activeEnv.value?.vars?.some((v) => v.key === 'baseUrl' && v.enabled !== false),
)

/** 导航数量徽标（无计数的页签返回 null，保持标签左对齐、数量右对齐） */
function tabCount(key: TabKey): number | null {
  if (key === 'common') return enabledHeaderCount.value + enabledQueryCount.value
  if (key === 'variables') return enabledVarCount.value
  if (key === 'pre') return preCount.value
  if (key === 'post') return postCount.value
  return null
}

/* ---------------- 校验提示 ---------------- */
const collectionIssues = computed(() => configIssues(c.value))
const folderIssues = computed(() =>
  pickedFolder.value ? configIssues(apis.folderConfigAt(pickedFolder.value)) : [],
)

/* ---------------- 变量引用检查 ---------------- */
const collectionUnresolved = computed(() => {
  const strs: string[] = []
  for (const r of c.value.headers) strs.push(r[0], r[1])
  for (const r of c.value.query) strs.push(r[0], r[1])
  for (const r of normalizeVariableRows(c.value.variables)) strs.push(r.value)
  strs.push(c.value.token ?? '')
  const ac = c.value.authConfig ?? {}
  strs.push(
    ac.username ?? '',
    ac.password ?? '',
    ac.apiKeyName ?? '',
    ac.apiKeyValue ?? '',
    ac.jwtToken ?? '',
    ac.jwtSecret ?? '',
    ac.jwtPayload ?? '',
    ac.oauth2Token ?? '',
    ac.oauth2TokenType ?? '',
  )
  for (const b of [...c.value.preActions, ...c.value.postActions])
    strs.push(b.script ?? '', b.value ?? '', b.extractExpr ?? '', b.key ?? '')
  for (const r of c.value.assertRules) strs.push(r.expected ?? '', r.expr ?? '')
  const missing = new Map<string, string>()
  for (const s of strs) {
    if (!s || !s.includes('{{')) continue
    const res = apis.resolveDetail(s)
    for (const u of res.unresolved) missing.set(u.raw, u.reason ?? 'missing')
  }
  return [...missing.entries()].map(([raw, reason]) => ({ raw, reason }))
})

/* ---------------- 认证字段 ---------------- */
function setCollectionAuth(auth: string): void {
  apis.updateCollection({ auth: auth as AuthType })
}
function setCollectionAuthConfig(patch: Partial<AuthConfig>): void {
  apis.updateCollection({ authConfig: { ...c.value.authConfig, ...patch } })
}
function setFolderAuth(auth: string): void {
  if (!pickedFolder.value) return
  apis.updateFolderConfig(pickedFolder.value, { auth: (auth || undefined) as AuthType | undefined })
}
function setFolderAuthConfig(patch: Partial<AuthConfig>): void {
  if (!pickedFolder.value) return
  apis.updateFolderConfig(pickedFolder.value, {
    authConfig: { ...folderCfg.value.authConfig, ...patch },
  })
}

function authPreview(type: string, token: string, cfg: AuthConfig): string {
  if (type === 'Bearer Token') return 'Authorization: Bearer ' + (token ? '••••••' : '（未填写 Token）')
  if (type === 'Basic Auth')
    return `Authorization: Basic ${cfg.username || cfg.password ? '••••••（Base64 编码）' : '（未填写用户名 / 密码）'}`
  if (type === 'API Key') {
    const name = cfg.apiKeyName || '（未填写名称）'
    const loc = cfg.apiKeyIn === 'query' ? 'Query' : cfg.apiKeyIn === 'cookie' ? 'Cookie' : 'Header'
    return `${name}: ••••••（${loc}）`
  }
  if (type === 'JWT Bearer') {
    if (cfg.jwtToken) return 'Authorization: Bearer ••••••（使用已填写 JWT）'
    if (cfg.jwtSecret && cfg.jwtPayload) return 'Authorization: Bearer ••••••（HS256 本地签名）'
    return '未配置 JWT Token 或 Payload + Secret'
  }
  if (type === 'OAuth 2.0')
    return `Authorization: ${cfg.oauth2TokenType || 'Bearer'} ${cfg.oauth2Token ? '••••••' : '（未填写 Access Token）'}`
  if (type === 'Digest Auth')
    return cfg.username || cfg.password
      ? '首次请求收到 401 质询后自动生成 Authorization: Digest …'
      : '（未填写用户名 / 密码）'
  return '不注入认证头'
}

/* ---------------- 变量 / 请求默认值辅助 ---------------- */
function setVarType(i: number, type: VariableRow['type'], folderKey = ''): void {
  apis.updateVar(i, { type, secret: type === 'secret' }, folderKey)
}
function setDefaults(
  field: keyof RequestDefaults,
  raw: string,
  folderKey = '',
): void {
  let value: number | boolean | string | undefined
  if (field === 'timeoutMs' || field === 'maxRedirects') {
    value = raw.trim() === '' ? undefined : Number(raw)
  } else if (field === 'followRedirects' || field === 'encodeUrl') {
    value = raw === '' ? undefined : raw === 'true'
  } else {
    value = raw.trim() === '' ? undefined : raw.trim()
  }
  apis.updateRequestDefaults({ [field]: value } as Partial<RequestDefaults>, folderKey)
}

/* ---------------- 目录设置 ---------------- */
const pickedFolder = ref(folderQuery.value)
type FolderSection = 'common' | 'variables' | 'auth' | 'pre' | 'post' | 'defaults' | 'advanced'
const folderSection = ref<FolderSection>('common')

watch(folderQuery, (v) => {
  if (v) {
    pickedFolder.value = v
    activeTab.value = 'folder'
  }
})

const folderPaths = computed(() => apis.folderPaths)
function folderLabel(pathKey: string): string {
  const i = pathKey.indexOf('/')
  if (i < 0) return pathKey
  const g = Number(pathKey.slice(0, i))
  const path = pathKey.slice(i + 1)
  return `${groups[g] ?? '分组'} / ${path}`
}
const folderCfg = computed(() => (pickedFolder.value ? apis.folderConfigAt(pickedFolder.value) : {}))
const folderVars = computed(() => normalizeVariableRows(folderCfg.value.variables))
const folderEffective = computed(() =>
  pickedFolder.value ? apis.effectiveFolderConfigAt(pickedFolder.value) : null,
)
const folderHasConfig = computed(() => {
  const f = folderCfg.value
  return (
    (f.headers?.length ?? 0) > 0 ||
    (f.query?.length ?? 0) > 0 ||
    (f.variables?.length ?? 0) > 0 ||
    !!f.auth ||
    !!f.token ||
    Object.keys(f.authConfig ?? {}).length > 0 ||
    Object.keys(f.requestDefaults ?? {}).length > 0 ||
    (f.preActions?.length ?? 0) > 0 ||
    (f.postActions?.length ?? 0) > 0
  )
})

function onPickFolder(e: Event): void {
  const v = (e.target as HTMLSelectElement).value
  pickedFolder.value = v
  folderSection.value = 'common'
  // 地址栏同步目录，便于刷新 / 分享直达
  void router.replace({ path: '/collection', query: v ? { folder: v } : {} })
}
function clearFolderConfig(): void {
  if (!pickedFolder.value) return
  apis.removeFolderConfig(pickedFolder.value)
  ui.toast('已清除该目录的公共配置')
}

const folderAuthOptions: { value: string; label: string }[] = [
  { value: '', label: '继承上级 / 集合' },
  ...collectionAuthOptions.map((a) => ({ value: a, label: a })),
]

/* ---------------- 操作块事件 ---------------- */
function addAction(phase: 'pre' | 'post', type: ActionType, folderKey = ''): void {
  apis.addActionBlock(phase, type, folderKey)
}
function updateAction(
  phase: 'pre' | 'post',
  i: number,
  patch: Partial<ActionBlock>,
  folderKey = '',
): void {
  apis.updateActionBlock(phase, i, patch, folderKey)
}
function moveAction(phase: 'pre' | 'post', i: number, delta: number, folderKey = ''): void {
  apis.moveActionBlock(phase, i, delta, folderKey)
}
function removeAction(phase: 'pre' | 'post', i: number, folderKey = ''): void {
  apis.delActionBlock(phase, i, folderKey)
}

function updateRule(i: number, patch: Partial<AssertRule>): void {
  apis.updateCollectionRule(i, patch)
}

/* ---------------- 其他 ---------------- */
function switchTab(tab: TabKey): void {
  activeTab.value = tab
  void nextTick(() => {
    const heading = document.querySelector<HTMLElement>('.settingsMain .pane h3')
    if (!heading) return
    heading.tabIndex = -1
    heading.focus()
  })
}
function goApi(): void {
  void router.push('/api')
}
</script>

<template>
  <article class="page collectionPage">
    <div class="spread">
      <div>
        <h1>集合设置 <select class="field sectionPicker" aria-label="集合设置分区" :value="activeTab"
          @change="switchTab(($event.target as HTMLSelectElement).value as TabKey)">
          <optgroup v-for="g in navGroups" :key="g.title" :label="g.title">
            <option v-for="t in g.items" :key="t.key" :value="t.key">{{ t.label }}</option>
          </optgroup>
        </select></h1>
        <p class="sub measured">
          集合级公共请求头 / Query、变量、认证与前后置操作；目录可单独覆盖。所有修改即时保存。
        </p>
      </div>
      <div class="row">
        <span v-if="collectionIssues.length" class="mute">
          配置检查 {{ collectionIssues.length }} 条提示
        </span>
        <button type="button" class="btn" @click="goApi">返回接口文档</button>
      </div>
    </div>

    <div class="settingsBody">
      <!-- 左侧导航：按职责分组 -->
      <aside
        class="settingsNav"
        role="tablist"
        aria-orientation="vertical"
        aria-label="集合设置导航"
      >
        <div v-for="g in navGroups" :key="g.title" class="navGroup">
          <div class="navGroupTitle">{{ g.title }}</div>
          <button
            v-for="t in g.items"
            :key="t.key"
            type="button"
            class="navItem"
            :class="{ active: activeTab === t.key }"
            role="tab"
            :aria-selected="activeTab === t.key"
            @click="switchTab(t.key)"
          >
            <AppIcon class="navIcon" :name="t.icon" :size="16" />
            <span class="navLabel">{{ t.label }}</span>
            <em v-if="tabCount(t.key) !== null" class="navCount">{{ tabCount(t.key) }}</em>
          </button>
        </div>
      </aside>

      <!-- 右侧内容 -->
      <main class="settingsMain">
        <!-- 校验 / 未解析提示 -->
        <div
          v-if="activeTab !== 'overview' && activeTab !== 'folder' && collectionIssues.length"
          class="issueBox"
        >
          <b>配置检查（{{ collectionIssues.length }}）</b>
          <div v-for="(msg, i) in collectionIssues" :key="i">· {{ msg }}</div>
        </div>

        <!-- 概览 -->
        <section v-if="activeTab === 'overview'" class="pane">
          <h3>集合概览</h3>
          <div class="overviewHead">
            <div>
              <div class="ovName">{{ c.name || '未命名集合' }}</div>
              <div class="mute">{{ c.description || '暂无说明' }}</div>
            </div>
            <button type="button" class="btn small" @click="switchTab('basic')">编辑基本信息</button>
          </div>
          <div class="statGrid">
            <div class="statCard">
              <span class="statNum">{{ apiCount }}</span><span class="mute">接口</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ folderPaths.length }}</span><span class="mute">子目录</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ enabledHeaderCount }}</span><span class="mute">公共请求头</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ enabledQueryCount }}</span><span class="mute">公共 Query</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ enabledVarCount }}</span><span class="mute">集合变量</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ c.auth || '无需认证' }}</span><span class="mute">集合认证</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ preCount }}</span><span class="mute">前置操作</span>
            </div>
            <div class="statCard">
              <span class="statNum">{{ postCount }}</span><span class="mute">后置操作 / 断言</span>
            </div>
          </div>
          <p class="sub">子目录包含空目录，不计入顶层分组。</p>

          <h3 style="margin-top: 20px">继承与合并规则</h3>
          <div class="notice" style="margin: 0">
            <div><b>变量优先级：</b>全局 &lt; 集合 &lt; 目录（远→近）&lt; 环境 &lt; 运行 / 提取变量</div>
            <div><b>请求头 / Query：</b>集合 &lt; 目录（远→近）&lt; 本接口（同名后者覆盖）</div>
            <div><b>认证：</b>本接口显式配置 &gt; 最近目录显式配置 &gt; 集合配置；显式「无需认证」阻断继承</div>
            <div><b>前置 / 后置操作：</b>集合 → 目录（远→近）→ 请求；后置断言与提取按列表顺序执行</div>
            <div><b>请求默认值：</b>本接口 &gt; 目录 &gt; 集合 &gt; 系统默认（超时 60s / 跟随重定向）</div>
          </div>
          <div v-if="collectionIssues.length" class="issueBox" style="margin-top: 12px">
            <b>配置检查（{{ collectionIssues.length }}）</b>
            <div v-for="(msg, i) in collectionIssues" :key="i">· {{ msg }}</div>
          </div>
        </section>

        <!-- 基本设置 -->
        <section v-else-if="activeTab === 'basic'" class="pane">
          <h3>基本信息</h3>
          <label class="stackLabel">
            集合名称
            <input
              class="field"
              :value="c.name"
              :disabled="!designer"
              @input="apis.updateCollection({ name: ($event.target as HTMLInputElement).value })"
            />
          </label>
          <label class="stackLabel">
            说明
            <textarea
              class="field"
              rows="3"
              :value="c.description"
              :disabled="!designer"
              @input="
                apis.updateCollection({ description: ($event.target as HTMLTextAreaElement).value })
              "
            ></textarea>
          </label>
          <label class="stackLabel">
            默认环境
            <select
              class="field"
              style="max-width: 320px"
              :disabled="!designer"
              :value="project.envIndex"
              @change="project.setEnvIndex(Number(($event.target as HTMLSelectElement).value))"
            >
              <option v-for="(e, i) in project.envs" :key="e.id" :value="i">{{ e.name }}</option>
            </select>
          </label>
          <div class="notice" style="margin-top: 4px">
            <div>
              当前环境：<b>{{ activeEnv?.name ?? '未选择' }}</b>
              · 内置 <code v-pre>{{baseUrl}}</code>
              {{ hasBaseUrlVar ? '已定义' : '未定义，请在环境变量页补充' }}
            </div>
            <div class="mute">
              环境变量在「环境」页统一维护；集合变量优先级低于环境变量，高于全局变量。
            </div>
          </div>
        </section>

        <!-- 公共请求配置 -->
        <section v-else-if="activeTab === 'common'" class="pane">
          <h3>公共请求头</h3>
          <p class="sub" style="margin-top: 0">
            所有请求默认携带；与目录 / 请求同名时按优先级覆盖，认证生成的请求头不覆盖显式配置。
          </p>
          <div class="tablebox">
            <table class="cfgTable">
              <thead>
                <tr>
                  <th style="width: 46px">启用</th>
                  <th style="width: 24%">名称</th>
                  <th>值</th>
                  <th style="width: 20%">说明</th>
                  <th style="width: 40px">
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加公共请求头"
                      aria-label="添加公共请求头"
                      @click="apis.addCommonParam('header')"
                    >
                      <AppIcon name="plus" :size="14" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in c.headers" :key="i">
                  <td style="text-align: center">
                    <input
                      type="checkbox"
                      :checked="!r[4]"
                      :disabled="!designer"
                      @change="
                        apis.updateCommonParam('header', i, 4, ($event.target as HTMLInputElement).checked ? '' : '1')
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r[0]"
                      :disabled="!designer"
                      placeholder="Header 名称"
                      @input="
                        apis.updateCommonParam('header', i, 0, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r[1]"
                      :disabled="!designer"
                      placeholder="值，支持 {{变量}}"
                      @input="
                        apis.updateCommonParam('header', i, 1, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field"
                      :value="r[3]"
                      :disabled="!designer"
                      placeholder="说明"
                      @input="
                        apis.updateCommonParam('header', i, 3, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除"
                      aria-label="删除公共请求头"
                      @click="apis.delCommonParam('header', i)"
                    >
                      <AppIcon name="trash-2" :size="13" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!c.headers.length">
                  <td colspan="5" class="mute">暂无公共请求头</td>
                </tr>
              </tbody>
            </table>
          </div>

          <h3 style="margin-top: 20px">公共 Query 参数</h3>
          <p class="sub" style="margin-top: 0">所有请求默认追加到 URL 查询串；同名时请求级 Query 覆盖。</p>
          <div class="tablebox">
            <table class="cfgTable">
              <thead>
                <tr>
                  <th style="width: 46px">启用</th>
                  <th style="width: 24%">名称</th>
                  <th>值</th>
                  <th style="width: 20%">说明</th>
                  <th style="width: 40px">
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加公共 Query 参数"
                      aria-label="添加公共 Query 参数"
                      @click="apis.addCommonParam('query')"
                    >
                      <AppIcon name="plus" :size="14" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in c.query" :key="i">
                  <td style="text-align: center">
                    <input
                      type="checkbox"
                      :checked="!r[4]"
                      :disabled="!designer"
                      @change="
                        apis.updateCommonParam('query', i, 4, ($event.target as HTMLInputElement).checked ? '' : '1')
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r[0]"
                      :disabled="!designer"
                      placeholder="参数名"
                      @input="
                        apis.updateCommonParam('query', i, 0, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r[1]"
                      :disabled="!designer"
                      placeholder="参数值，支持 {{变量}}"
                      @input="
                        apis.updateCommonParam('query', i, 1, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <input
                      class="field"
                      :value="r[3]"
                      :disabled="!designer"
                      placeholder="说明"
                      @input="
                        apis.updateCommonParam('query', i, 3, ($event.target as HTMLInputElement).value)
                      "
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除"
                      aria-label="删除公共 Query 参数"
                      @click="apis.delCommonParam('query', i)"
                    >
                      <AppIcon name="trash-2" :size="13" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!c.query.length">
                  <td colspan="5" class="mute">暂无公共 Query 参数</td>
                </tr>
              </tbody>
            </table>
          </div>

          <h3 style="margin-top: 20px">请求默认值</h3>
          <p class="sub" style="margin-top: 0">
            请求级显式配置 &gt; 目录配置 &gt; 集合配置 &gt; 系统默认；留空表示继承。
          </p>
          <div class="defaultsGrid">
            <label class="stackLabel">
              超时时间（ms）
              <input
                class="field"
                type="number"
                min="100"
                max="600000"
                placeholder="60000"
                :disabled="!designer"
                :value="c.requestDefaults?.timeoutMs ?? ''"
                @change="setDefaults('timeoutMs', ($event.target as HTMLInputElement).value)"
              />
            </label>
            <label class="stackLabel">
              跟随重定向
              <select
                class="field"
                :disabled="!designer"
                :value="c.requestDefaults?.followRedirects === undefined ? '' : String(c.requestDefaults.followRedirects)"
                @change="setDefaults('followRedirects', ($event.target as HTMLSelectElement).value)"
              >
                <option value="">继承系统默认（跟随）</option>
                <option value="true">跟随</option>
                <option value="false">不跟随</option>
              </select>
            </label>
            <label class="stackLabel">
              最大重定向次数
              <input
                class="field"
                type="number"
                min="0"
                max="50"
                placeholder="默认"
                :disabled="!designer"
                :value="c.requestDefaults?.maxRedirects ?? ''"
                @change="setDefaults('maxRedirects', ($event.target as HTMLInputElement).value)"
              />
            </label>
            <label class="stackLabel">
              URL 编码
              <select
                class="field"
                :disabled="!designer"
                :value="c.requestDefaults?.encodeUrl === undefined ? '' : String(c.requestDefaults.encodeUrl)"
                @change="setDefaults('encodeUrl', ($event.target as HTMLSelectElement).value)"
              >
                <option value="">继承系统默认</option>
                <option value="true">自动编码</option>
                <option value="false">不编码</option>
              </select>
            </label>
            <label class="stackLabel">
              默认 Content-Type
              <input
                class="field mono"
                placeholder="如 application/json"
                :disabled="!designer"
                :value="c.requestDefaults?.defaultContentType ?? ''"
                @input="setDefaults('defaultContentType', ($event.target as HTMLInputElement).value)"
              />
            </label>
          </div>
          <p class="sub" style="margin-bottom: 0">
            说明：最大重定向次数 / URL 编码为跨执行端配置项，本地 Agent 使用原生网络栈时生效；
            浏览器直连受 fetch 行为限制。
          </p>
        </section>

        <!-- 变量 -->
        <section v-else-if="activeTab === 'variables'" class="pane">
          <h3>集合变量</h3>
          <p class="sub" style="margin-top: 0">
            优先级：全局 &lt; 集合 &lt; 目录（远→近）&lt; 环境 &lt; 运行 / 提取变量。
            敏感变量使用 <code v-pre>{{secret:name}}</code> 引用，并在日志 / 导出时脱敏。
          </p>
          <div class="tablebox">
            <table class="cfgTable">
              <thead>
                <tr>
                  <th style="width: 46px">启用</th>
                  <th style="width: 20%">名称</th>
                  <th style="width: 100px">类型</th>
                  <th>值</th>
                  <th style="width: 20%">说明</th>
                  <th style="width: 40px">
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加集合变量"
                      aria-label="添加集合变量"
                      @click="apis.addVar()"
                    >
                      <AppIcon name="plus" :size="14" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in normalizeVariableRows(c.variables)" :key="r.id ?? i">
                  <td style="text-align: center">
                    <input
                      type="checkbox"
                      :checked="r.enabled !== false"
                      :disabled="!designer"
                      @change="apis.updateVar(i, { enabled: ($event.target as HTMLInputElement).checked })"
                    />
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r.key"
                      :disabled="!designer"
                      placeholder="变量名"
                      @input="apis.updateVar(i, { key: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <select
                      class="field"
                      :disabled="!designer"
                      :value="r.type ?? 'string'"
                      @change="
                        setVarType(
                          i,
                          ($event.target as HTMLSelectElement).value as VariableRow['type'],
                        )
                      "
                    >
                      <option value="string">字符串</option>
                      <option value="number">数字</option>
                      <option value="secret">敏感（secret）</option>
                    </select>
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :type="r.secret || r.type === 'secret' ? 'password' : 'text'"
                      :value="r.value"
                      :disabled="!designer"
                      placeholder="值，支持 {{变量}}"
                      @input="apis.updateVar(i, { value: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <input
                      class="field"
                      :value="r.note ?? ''"
                      :disabled="!designer"
                      placeholder="说明"
                      @input="apis.updateVar(i, { note: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除"
                      aria-label="删除集合变量"
                      @click="apis.delVar(i)"
                    >
                      <AppIcon name="trash-2" :size="13" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!normalizeVariableRows(c.variables).length">
                  <td colspan="6" class="mute">暂无集合变量</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="collectionUnresolved.length" class="issueBox" style="margin-top: 12px">
            <b>未解析变量引用（{{ collectionUnresolved.length }}）</b>
            <div v-for="(u, i) in collectionUnresolved" :key="i" class="mono">
              · {{ u.raw }}（{{ u.reason === 'cycle' ? '循环引用' : u.reason === 'depth' ? '嵌套超限' : '未定义' }}）
            </div>
            <div class="mute" style="margin-top: 4px">
              可在全局变量 / 集合变量 / 目录变量 / 环境变量中补充定义。
            </div>
          </div>
        </section>

        <!-- 认证 -->
        <section v-else-if="activeTab === 'auth'" class="pane">
          <h3>集合级认证</h3>
          <p class="sub" style="margin-top: 0">
            生效优先级：本接口显式配置 &gt; 最近目录显式配置 &gt; 集合配置；请求选择「继承集合」时生效。
          </p>
          <div class="authRow">
            <select
              class="field"
              style="width: 220px"
              aria-label="集合认证方式"
              :disabled="!designer"
              :value="c.auth || '无需认证'"
              @change="setCollectionAuth(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="a in collectionAuthOptions" :key="a" :value="a">{{ a }}</option>
            </select>
          </div>
          <AuthConfigFields
            :auth="c.auth || '无需认证'"
            :token="c.token"
            :config="c.authConfig ?? {}"
            :disabled="!designer"
            @update:auth="setCollectionAuth"
            @update:token="apis.updateCollection({ token: $event })"
            @update:config="setCollectionAuthConfig"
          />
          <div class="previewBox">
            <div class="subLabel" style="margin-top: 0">认证头预览</div>
            <div class="mono">{{ authPreview(c.auth || '无需认证', c.token, c.authConfig ?? {}) }}</div>
            <div class="mute" style="margin-top: 4px">
              支持使用环境变量引用（如 <code v-pre>{{accessToken}}</code> /
              <code v-pre>{{secret:apiKey}}</code>），避免把真实凭据写入集合配置。
            </div>
          </div>
        </section>

        <!-- 前置操作 -->
        <section v-else-if="activeTab === 'pre'" class="pane">
          <h3>前置操作</h3>
          <p class="sub" style="margin-top: 0">
            每个请求发送前按顺序执行：集合 → 目录（远→近）→ 请求本接口脚本。
            支持受限脚本（无 eval）：<code>setRun('k', v)</code> <code>setEnv('k', v)</code>
            <code>getEnv('k')</code> <code>log(...)</code>。
          </p>
          <CollectionActionList
            :actions="c.preActions"
            phase="pre"
            :disabled="!designer"
            @add="(t) => addAction('pre', t)"
            @update="(i, p) => updateAction('pre', i, p)"
            @remove="(i) => removeAction('pre', i)"
            @move="(i, d) => moveAction('pre', i, d)"
          />
        </section>

        <!-- 后置操作 -->
        <section v-else-if="activeTab === 'post'" class="pane">
          <h3>后置操作</h3>
          <p class="sub" style="margin-top: 0">
            每个请求收到响应后按顺序执行：集合 → 目录（远→近）→ 请求脚本 / 断言；
            提取变量立即写入运行变量或当前环境变量，可供后续请求引用。
          </p>
          <CollectionActionList
            :actions="c.postActions"
            phase="post"
            :disabled="!designer"
            @add="(t) => addAction('post', t)"
            @update="(i, p) => updateAction('post', i, p)"
            @remove="(i) => removeAction('post', i)"
            @move="(i, d) => moveAction('post', i, d)"
          />

          <h3 style="margin-top: 22px">集合级断言规则</h3>
          <p class="sub" style="margin-top: 0">结构化断言在每次请求响应后求值，失败会在断言结果页签标记。</p>
          <div class="tablebox">
            <table class="cfgTable">
              <thead>
                <tr>
                  <th style="width: 46px">启用</th>
                  <th style="width: 110px">类型</th>
                  <th>表达式 / 名称</th>
                  <th style="width: 110px">运算符</th>
                  <th style="width: 150px">期望</th>
                  <th style="width: 18%">说明</th>
                  <th style="width: 40px">
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="添加断言规则"
                      aria-label="添加断言规则"
                      @click="apis.addCollectionRule()"
                    >
                      <AppIcon name="plus" :size="14" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in c.assertRules" :key="r.id">
                  <td style="text-align: center">
                    <input
                      type="checkbox"
                      :checked="r.enabled !== false"
                      :disabled="!designer"
                      @change="updateRule(i, { enabled: ($event.target as HTMLInputElement).checked })"
                    />
                  </td>
                  <td>
                    <select
                      class="field"
                      :disabled="!designer"
                      :value="r.type"
                      @change="
                        updateRule(i, {
                          type: ($event.target as HTMLSelectElement).value as AssertRule['type'],
                        })
                      "
                    >
                      <option v-for="t in ruleTypes" :key="t.value" :value="t.value">{{ t.label }}</option>
                    </select>
                  </td>
                  <td>
                    <input
                      class="field mono"
                      placeholder="如 $.data.orderId / X-Trace-Id"
                      :value="r.expr"
                      :disabled="!designer || r.type === 'status' || r.type === 'time'"
                      @input="updateRule(i, { expr: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <select
                      class="field"
                      :disabled="!designer"
                      :value="r.op"
                      @change="
                        updateRule(i, {
                          op: ($event.target as HTMLSelectElement).value as AssertRule['op'],
                        })
                      "
                    >
                      <option v-for="o in ruleOps" :key="o" :value="o">{{ o }}</option>
                    </select>
                  </td>
                  <td>
                    <input
                      class="field mono"
                      :value="r.expected"
                      :disabled="!designer || r.op === 'exists' || r.op === 'notExists'"
                      @input="updateRule(i, { expected: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <input
                      class="field"
                      placeholder="说明"
                      :value="r.note ?? ''"
                      :disabled="!designer"
                      @input="updateRule(i, { note: ($event.target as HTMLInputElement).value })"
                    />
                  </td>
                  <td>
                    <button
                      v-if="designer"
                      type="button"
                      class="icon"
                      title="删除断言"
                      aria-label="删除断言规则"
                      @click="apis.delCollectionRule(i)"
                    >
                      <AppIcon name="trash-2" :size="13" />
                    </button>
                  </td>
                </tr>
                <tr v-if="!c.assertRules.length">
                  <td colspan="7" class="mute">暂无集合级断言规则</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <!-- 目录设置 -->
        <section v-else-if="activeTab === 'folder'" class="pane">
          <div class="spread folderHead">
            <h3 style="margin: 0">目录设置</h3>
            <button
              v-if="pickedFolder && folderHasConfig && designer"
              type="button"
              class="btn small"
              @click="clearFolderConfig"
            >
              清除该目录配置
            </button>
          </div>
          <div class="row" style="margin: 10px 0 14px; flex-wrap: wrap">
            <select
              class="field"
              style="width: 320px"
              :value="pickedFolder"
              aria-label="选择目录"
              @change="onPickFolder"
            >
              <option value="">选择要配置的目录…</option>
              <option v-for="p in folderPaths" :key="p" :value="p">{{ folderLabel(p) }}</option>
            </select>
            <span v-if="!folderPaths.length" class="mute">当前集合还没有子目录</span>
            <span v-else-if="pickedFolder" class="mute">目录级配置覆盖集合，嵌套目录由近到远生效</span>
          </div>

          <template v-if="pickedFolder">
            <div v-if="folderIssues.length" class="issueBox">
              <b>目录配置检查（{{ folderIssues.length }}）</b>
              <div v-for="(msg, i) in folderIssues" :key="i">· {{ msg }}</div>
            </div>

            <div class="segment folderSeg" role="tablist" aria-label="目录配置子页签">
              <button
                v-for="s in [
                  ['common', '公共请求'],
                  ['variables', '变量'],
                  ['auth', '认证'],
                  ['pre', '前置操作'],
                  ['post', '后置操作'],
                  ['defaults', '请求默认'],
                  ['advanced', '高级'],
                ]"
                :key="s[0]"
                type="button"
                :class="{ active: folderSection === s[0] }"
                @click="folderSection = s[0] as FolderSection"
              >
                {{ s[1] }}
              </button>
            </div>

            <!-- 目录：公共请求 -->
            <template v-if="folderSection === 'common'">
              <h4>目录公共请求头</h4>
              <div class="tablebox">
                <table class="cfgTable">
                  <thead>
                    <tr>
                      <th style="width: 46px">启用</th>
                      <th style="width: 24%">名称</th>
                      <th>值</th>
                      <th style="width: 20%">说明</th>
                      <th style="width: 40px">
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="添加目录请求头"
                          aria-label="添加目录请求头"
                          @click="apis.addCommonParam('header', pickedFolder)"
                        >
                          <AppIcon name="plus" :size="14" />
                        </button>
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, i) in folderCfg.headers ?? []" :key="i">
                      <td style="text-align: center">
                        <input
                          type="checkbox"
                          :checked="!r[4]"
                          :disabled="!designer"
                          @change="
                            apis.updateCommonParam(
                              'header',
                              i,
                              4,
                              ($event.target as HTMLInputElement).checked ? '' : '1',
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :value="r[0]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'header',
                              i,
                              0,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :value="r[1]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'header',
                              i,
                              1,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field"
                          :value="r[3]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'header',
                              i,
                              3,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="删除"
                          aria-label="删除目录请求头"
                          @click="apis.delCommonParam('header', i, pickedFolder)"
                        >
                          <AppIcon name="trash-2" :size="13" />
                        </button>
                      </td>
                    </tr>
                    <tr v-if="!(folderCfg.headers ?? []).length">
                      <td colspan="5" class="mute">未设置目录公共请求头（继承集合）</td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <h4 style="margin-top: 16px">目录公共 Query 参数</h4>
              <div class="tablebox">
                <table class="cfgTable">
                  <thead>
                    <tr>
                      <th style="width: 46px">启用</th>
                      <th style="width: 24%">名称</th>
                      <th>值</th>
                      <th style="width: 20%">说明</th>
                      <th style="width: 40px">
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="添加目录 Query 参数"
                          aria-label="添加目录 Query 参数"
                          @click="apis.addCommonParam('query', pickedFolder)"
                        >
                          <AppIcon name="plus" :size="14" />
                        </button>
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, i) in folderCfg.query ?? []" :key="i">
                      <td style="text-align: center">
                        <input
                          type="checkbox"
                          :checked="!r[4]"
                          :disabled="!designer"
                          @change="
                            apis.updateCommonParam(
                              'query',
                              i,
                              4,
                              ($event.target as HTMLInputElement).checked ? '' : '1',
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :value="r[0]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'query',
                              i,
                              0,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :value="r[1]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'query',
                              i,
                              1,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field"
                          :value="r[3]"
                          :disabled="!designer"
                          @input="
                            apis.updateCommonParam(
                              'query',
                              i,
                              3,
                              ($event.target as HTMLInputElement).value,
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="删除"
                          aria-label="删除目录 Query 参数"
                          @click="apis.delCommonParam('query', i, pickedFolder)"
                        >
                          <AppIcon name="trash-2" :size="13" />
                        </button>
                      </td>
                    </tr>
                    <tr v-if="!(folderCfg.query ?? []).length">
                      <td colspan="5" class="mute">未设置目录公共 Query 参数（继承集合）</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>

            <!-- 目录：变量 -->
            <template v-else-if="folderSection === 'variables'">
              <h4>目录变量</h4>
              <p class="sub" style="margin-top: 0">同名变量覆盖集合变量，仍低于环境变量与运行变量。</p>
              <div class="tablebox">
                <table class="cfgTable">
                  <thead>
                    <tr>
                      <th style="width: 46px">启用</th>
                      <th style="width: 20%">名称</th>
                      <th style="width: 100px">类型</th>
                      <th>值</th>
                      <th style="width: 20%">说明</th>
                      <th style="width: 40px">
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="添加目录变量"
                          aria-label="添加目录变量"
                          @click="apis.addVar(pickedFolder)"
                        >
                          <AppIcon name="plus" :size="14" />
                        </button>
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(r, i) in folderVars" :key="r.id ?? i">
                      <td style="text-align: center">
                        <input
                          type="checkbox"
                          :checked="r.enabled !== false"
                          :disabled="!designer"
                          @change="
                            apis.updateVar(
                              i,
                              { enabled: ($event.target as HTMLInputElement).checked },
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :value="r.key"
                          :disabled="!designer"
                          @input="
                            apis.updateVar(
                              i,
                              { key: ($event.target as HTMLInputElement).value },
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <select
                          class="field"
                          :disabled="!designer"
                          :value="r.type ?? 'string'"
                          @change="
                            setVarType(
                              i,
                              ($event.target as HTMLSelectElement).value as VariableRow['type'],
                              pickedFolder,
                            )
                          "
                        >
                          <option value="string">字符串</option>
                          <option value="number">数字</option>
                          <option value="secret">敏感（secret）</option>
                        </select>
                      </td>
                      <td>
                        <input
                          class="field mono"
                          :type="r.secret || r.type === 'secret' ? 'password' : 'text'"
                          :value="r.value"
                          :disabled="!designer"
                          @input="
                            apis.updateVar(
                              i,
                              { value: ($event.target as HTMLInputElement).value },
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <input
                          class="field"
                          :value="r.note ?? ''"
                          :disabled="!designer"
                          @input="
                            apis.updateVar(
                              i,
                              { note: ($event.target as HTMLInputElement).value },
                              pickedFolder,
                            )
                          "
                        />
                      </td>
                      <td>
                        <button
                          v-if="designer"
                          type="button"
                          class="icon"
                          title="删除"
                          aria-label="删除目录变量"
                          @click="apis.delVar(i, pickedFolder)"
                        >
                          <AppIcon name="trash-2" :size="13" />
                        </button>
                      </td>
                    </tr>
                    <tr v-if="!folderVars.length">
                      <td colspan="6" class="mute">未设置目录变量（继承集合）</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>

            <!-- 目录：认证 -->
            <template v-else-if="folderSection === 'auth'">
              <h4>目录级认证</h4>
              <p class="sub" style="margin-top: 0">
                留空表示继承上级 / 集合；显式选择「无需认证」会关闭认证并阻断向父级继承。
              </p>
              <div class="authRow">
                <select
                  class="field"
                  style="width: 240px"
                  aria-label="目录认证方式"
                  :disabled="!designer"
                  :value="folderCfg.auth ?? ''"
                  @change="setFolderAuth(($event.target as HTMLSelectElement).value)"
                >
                  <option v-for="a in folderAuthOptions" :key="a.value" :value="a.value">
                    {{ a.label }}
                  </option>
                </select>
              </div>
              <template v-if="folderCfg.auth">
                <AuthConfigFields
                  :auth="folderCfg.auth"
                  :token="folderCfg.token ?? ''"
                  :config="folderCfg.authConfig ?? {}"
                  :disabled="!designer"
                  @update:auth="setFolderAuth"
                  @update:token="
                    pickedFolder &&
                      apis.updateFolderConfig(pickedFolder, { token: $event })
                  "
                  @update:config="setFolderAuthConfig"
                />
                <div class="previewBox">
                  <div class="subLabel" style="margin-top: 0">认证头预览</div>
                  <div class="mono">
                    {{ authPreview(folderCfg.auth, folderCfg.token ?? '', folderCfg.authConfig ?? {}) }}
                  </div>
                </div>
              </template>
              <div v-else class="notice" style="margin-top: 10px">
                当前继续向上继承：{{ folderEffective?.auth.source }} ·
                <b>{{ folderEffective?.auth.type || '无需认证' }}</b>
              </div>
            </template>

            <!-- 目录：前置操作 -->
            <template v-else-if="folderSection === 'pre'">
              <h4>目录前置操作</h4>
              <p class="sub" style="margin-top: 0">在集合前置操作之后、请求本接口前置脚本之前执行。</p>
              <CollectionActionList
                :actions="folderCfg.preActions ?? []"
                phase="pre"
                :disabled="!designer"
                @add="(t) => addAction('pre', t, pickedFolder)"
                @update="(i, p) => updateAction('pre', i, p, pickedFolder)"
                @remove="(i) => removeAction('pre', i, pickedFolder)"
                @move="(i, d) => moveAction('pre', i, d, pickedFolder)"
              />
            </template>

            <!-- 目录：后置操作 -->
            <template v-else-if="folderSection === 'post'">
              <h4>目录后置操作</h4>
              <p class="sub" style="margin-top: 0">
                在集合后置操作之后、请求本接口脚本 / 断言之前执行；可添加目录级断言与变量提取。
              </p>
              <CollectionActionList
                :actions="folderCfg.postActions ?? []"
                phase="post"
                :disabled="!designer"
                @add="(t) => addAction('post', t, pickedFolder)"
                @update="(i, p) => updateAction('post', i, p, pickedFolder)"
                @remove="(i) => removeAction('post', i, pickedFolder)"
                @move="(i, d) => moveAction('post', i, d, pickedFolder)"
              />
            </template>

            <!-- 目录：请求默认值 -->
            <template v-else-if="folderSection === 'defaults'">
              <h4>目录请求默认值</h4>
              <p class="sub" style="margin-top: 0">覆盖集合默认值；留空表示继续继承集合。</p>
              <div class="defaultsGrid">
                <label class="stackLabel">
                  超时时间（ms）
                  <input
                    class="field"
                    type="number"
                    min="100"
                    max="600000"
                    :placeholder="`继承 (${folderEffective?.defaults.timeoutMs ?? 60000})`"
                    :disabled="!designer"
                    :value="folderCfg.requestDefaults?.timeoutMs ?? ''"
                    @change="setDefaults('timeoutMs', ($event.target as HTMLInputElement).value, pickedFolder)"
                  />
                </label>
                <label class="stackLabel">
                  跟随重定向
                  <select
                    class="field"
                    :disabled="!designer"
                    :value="folderCfg.requestDefaults?.followRedirects === undefined ? '' : String(folderCfg.requestDefaults.followRedirects)"
                    @change="setDefaults('followRedirects', ($event.target as HTMLSelectElement).value, pickedFolder)"
                  >
                    <option value="">继承上级</option>
                    <option value="true">跟随</option>
                    <option value="false">不跟随</option>
                  </select>
                </label>
                <label class="stackLabel">
                  最大重定向次数
                  <input
                    class="field"
                    type="number"
                    min="0"
                    max="50"
                    placeholder="继承"
                    :disabled="!designer"
                    :value="folderCfg.requestDefaults?.maxRedirects ?? ''"
                    @change="setDefaults('maxRedirects', ($event.target as HTMLInputElement).value, pickedFolder)"
                  />
                </label>
                <label class="stackLabel">
                  URL 编码
                  <select
                    class="field"
                    :disabled="!designer"
                    :value="folderCfg.requestDefaults?.encodeUrl === undefined ? '' : String(folderCfg.requestDefaults.encodeUrl)"
                    @change="setDefaults('encodeUrl', ($event.target as HTMLSelectElement).value, pickedFolder)"
                  >
                    <option value="">继承上级</option>
                    <option value="true">自动编码</option>
                    <option value="false">不编码</option>
                  </select>
                </label>
                <label class="stackLabel">
                  默认 Content-Type
                  <input
                    class="field mono"
                    placeholder="继承"
                    :disabled="!designer"
                    :value="folderCfg.requestDefaults?.defaultContentType ?? ''"
                    @input="setDefaults('defaultContentType', ($event.target as HTMLInputElement).value, pickedFolder)"
                  />
                </label>
              </div>
            </template>

            <!-- 目录：高级 -->
            <template v-else-if="folderSection === 'advanced'">
              <h4>目录高级配置</h4>
              <div class="defaultsGrid">
                <label class="stackLabel">
                  导入匹配唯一标识
                  <select
                    class="field"
                    :disabled="!designer"
                    :value="folderCfg.matchKey ?? ''"
                    @change="
                      pickedFolder &&
                        apis.updateFolderConfig(pickedFolder, {
                          matchKey:
                            (($event.target as HTMLSelectElement).value as MatchKey) || undefined,
                        })
                    "
                  >
                    <option value="">继承集合</option>
                    <option v-for="m in matchKeyOptions" :key="m.value" :value="m.value">
                      {{ m.label }}
                    </option>
                  </select>
                </label>
                <label class="stackLabel">
                  文档可见性
                  <select
                    class="field"
                    :disabled="!designer"
                    :value="folderCfg.visibility ?? ''"
                    @change="
                      pickedFolder &&
                        apis.updateFolderConfig(pickedFolder, {
                          visibility:
                            (($event.target as HTMLSelectElement).value as DocVisibility) || undefined,
                        })
                    "
                  >
                    <option value="">继承集合</option>
                    <option value="shared">共享</option>
                    <option value="private">私有</option>
                  </select>
                </label>
              </div>
              <p class="sub">
                导入接口文件时按唯一标识匹配已有接口，避免重复创建；可见性仅作为文档发布时的默认范围提示。
              </p>
            </template>

            <!-- 目录生效配置预览 -->
            <div v-if="folderEffective" class="previewBox" style="margin-top: 18px">
              <div class="spread">
                <div class="subLabel" style="margin: 0">生效配置预览（继承自集合 / 上级目录）</div>
              </div>
              <div class="effGrid">
                <div>
                  <b>认证：</b>{{ folderEffective.auth.type }}
                  <span class="mute">（来源：{{ folderEffective.auth.source }}）</span>
                </div>
                <div>
                  <b>请求默认值：</b>超时 {{ folderEffective.defaults.timeoutMs }}ms ·
                  重定向 {{ folderEffective.defaults.followRedirects ? '跟随' : '不跟随' }}
                  <span class="mute">（来源：{{ folderEffective.defaults.sources.join('、') || '系统默认' }}）</span>
                </div>
                <div>
                  <b>公共请求头（{{ folderEffective.headers.length }}）：</b>
                  <span v-if="!folderEffective.headers.length" class="mute">无</span>
                  <span
                    v-for="h in folderEffective.headers"
                    :key="h.name"
                    class="effChip"
                    :title="`${h.name}: ${h.value}（${h.source}）`"
                  >
                    {{ h.name }}
                    <em>{{ h.source }}</em>
                  </span>
                </div>
                <div>
                  <b>公共 Query（{{ folderEffective.query.length }}）：</b>
                  <span v-if="!folderEffective.query.length" class="mute">无</span>
                  <span
                    v-for="q in folderEffective.query"
                    :key="q.name"
                    class="effChip"
                    :title="`${q.name}=${q.value}（${q.source}）`"
                  >
                    {{ q.name }}
                    <em>{{ q.source }}</em>
                  </span>
                </div>
                <div>
                  <b>变量（{{ folderEffective.variables.length }}）：</b>
                  <span v-if="!folderEffective.variables.length" class="mute">无</span>
                  <span
                    v-for="v in folderEffective.variables"
                    :key="v.source + ':' + v.key"
                    class="effChip"
                    :title="`${v.key}=${v.secret ? '••••••' : v.value}（${v.source}）`"
                  >
                    {{ v.key }}
                    <em>{{ v.source }}</em>
                  </span>
                </div>
                <div>
                  <b>前置操作：</b>{{ folderEffective.preActions.length }} 个 ·
                  <b>后置操作：</b>{{ folderEffective.postActions.length }} 个
                </div>
              </div>
            </div>
          </template>
          <div v-else class="emptyFolder">
            请选择一个目录查看 / 配置目录级公共请求头、Query、变量、认证、操作块与请求默认值。
          </div>
        </section>

        <!-- 高级 -->
        <section v-else-if="activeTab === 'advanced'" class="pane">
          <h3>高级配置</h3>
          <div class="defaultsGrid">
            <label class="stackLabel">
              导入匹配唯一标识
              <select
                class="field"
                :disabled="!designer"
                :value="c.matchKey ?? 'methodPath'"
                @change="
                  apis.updateCollection({
                    matchKey: ($event.target as HTMLSelectElement).value as MatchKey,
                  })
                "
              >
                <option v-for="m in matchKeyOptions" :key="m.value" :value="m.value">
                  {{ m.label }}
                </option>
              </select>
            </label>
            <label class="stackLabel">
              文档可见性
              <select
                class="field"
                :disabled="!designer"
                :value="c.visibility ?? 'shared'"
                @change="
                  apis.updateCollection({
                    visibility: ($event.target as HTMLSelectElement).value as DocVisibility,
                  })
                "
              >
                <option value="shared">共享</option>
                <option value="private">私有</option>
              </select>
            </label>
          </div>
          <p class="sub">
            导入接口文件（OpenAPI / Postman / cURL 等）时，按唯一标识匹配已有接口，避免重复创建；目录可单独覆盖。
            文档可见性用于文档发布 / 分享时的默认访问范围提示。
          </p>
        </section>
      </main>
    </div>
  </article>
</template>

<style scoped>
.collectionPage {
  width: min(1240px, 100%);
}
.settingsBody {
  display: grid;
  grid-template-columns: 208px minmax(0, 1fr);
  gap: 24px;
  align-items: start;
}
.settingsNav {
  position: sticky;
  top: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 12px 10px;
  border: 1px solid var(--line);
  border-radius: var(--r);
  background: var(--soft);
}
.navGroup {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.navGroupTitle {
  padding: 0 10px 4px;
  font-size: 11px;
  letter-spacing: 0.04em;
  color: var(--faint);
}
.navItem {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 10px;
  width: 100%;
  height: 34px;
  padding: 0 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}
.navIcon {
  flex: 0 0 16px;
}
.navLabel {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.navCount {
  flex: 0 0 auto;
  min-width: 20px;
  font-style: normal;
  font-size: 11px;
  line-height: 16px;
  text-align: right;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}
.navItem:hover {
  background: var(--hover);
}
.navItem.active {
  background: var(--light);
  color: var(--accent);
  font-weight: 600;
}
.navItem.active .navIcon,
.navItem.active .navCount {
  color: var(--accent);
}
.settingsMain {
  min-width: 0;
  padding: 18px 22px 22px;
  border: 1px solid var(--line);
  border-radius: var(--r);
  background: var(--bg);
}
@media (max-width: 860px) {
  .settingsBody {
    grid-template-columns: minmax(0, 1fr);
  }
  .settingsNav {
    position: static;
    flex-direction: row;
    flex-wrap: wrap;
    gap: 8px 14px;
  }
  .navGroup {
    flex: 1 1 auto;
  }
}
.pane {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pane h3 {
  margin: 0 0 4px;
  font-size: 15px;
}
.pane h4 {
  margin: 6px 0 4px;
  font-size: 13px;
  color: var(--text);
}
.pane .sub {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--muted);
  line-height: 1.7;
}
.stackLabel {
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 12px;
  color: var(--muted);
  margin-bottom: 10px;
}
.stackLabel .field {
  margin: 0;
  color: var(--text);
}
.defaultsGrid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 0 14px;
}
.cfgTable {
  table-layout: fixed;
  white-space: normal;
}
.cfgTable th,
.cfgTable td {
  height: 36px;
  padding: 3px 6px;
  vertical-align: middle;
}
.cfgTable th {
  height: 30px;
  font-size: 11.5px;
}
.cfgTable .field {
  margin: 0;
  padding: 4px 7px;
  height: 30px;
  font-size: 12.5px;
  min-width: 0;
}
.cfgTable .icon {
  opacity: 1;
  height: 26px;
}
.overviewHead {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: var(--r);
  background: var(--soft);
  margin-bottom: 12px;
}
.ovName {
  font-size: 17px;
  font-weight: 600;
  margin-bottom: 4px;
}
.statGrid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 860px) {
  .statGrid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
.statCard {
  border: 1px solid var(--line);
  border-radius: var(--r);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  background: var(--bg);
}
.statNum {
  font-size: 16px;
  font-weight: 600;
  color: var(--accent);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.issueBox {
  border: 1px solid color-mix(in srgb, var(--orange) 45%, var(--line));
  background: color-mix(in srgb, var(--orange) 9%, var(--bg));
  color: var(--text);
  border-radius: var(--r);
  padding: 9px 12px;
  font-size: 12px;
  line-height: 1.7;
  margin-bottom: 10px;
}
.authRow {
  display: flex;
  gap: 8px;
  margin-bottom: 10px;
}
.previewBox {
  margin-top: 14px;
  border: 1px solid var(--line);
  border-radius: var(--r);
  padding: 10px 12px;
  background: var(--soft);
  font-size: 12.5px;
  line-height: 1.7;
}
.folderHead {
  margin-bottom: 2px;
}
.folderSeg {
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.emptyFolder {
  padding: 30px 12px;
  text-align: center;
  color: var(--muted);
  border: 1px dashed var(--line);
  border-radius: var(--r);
}
.previewBox .effGrid {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
  font-size: 12.5px;
  line-height: 1.7;
}
.effChip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin: 2px 6px 2px 0;
  padding: 1px 6px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--bg);
  font-size: 11.5px;
}
.effChip em {
  font-style: normal;
  color: var(--faint);
  font-size: 10.5px;
}
</style>

<style scoped>
.sectionPicker { display:none; }
@media(max-width:760px) {
  .collectionPage .settingsNav { display:none; }
  .collectionPage h1 { display:flex; gap:10px; align-items:center; }
  .sectionPicker { display:inline-block; width:auto; max-width:55%; }
  .collectionPage .settingsBody { grid-template-columns:minmax(0,1fr); }
  .collectionPage .overviewHead { flex-wrap:wrap; gap:10px; overflow-wrap:anywhere; }
  .collectionPage .statGrid { grid-template-columns:repeat(2,minmax(0,1fr)); }
}
</style>
