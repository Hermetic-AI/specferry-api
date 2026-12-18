<script setup lang="ts">
import { computed, nextTick, ref, watch, type ComponentPublicInstance } from 'vue'
import { useRouter } from 'vue-router'
import { useProject } from '@/stores/project'
import type { EnvImportPlan, EnvImportRow, ParsedEnvFile } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import EnvRemoveModal from '@/views/envs/EnvRemoveModal.vue'
import VariableTable from './VariableTable.vue'
import BaseUrlField from './BaseUrlField.vue'
import { baseUrlRow } from '@/vars/baseUrl'
import type { EnvVar } from '@/mocks/project'

/**
 * 环境变量页（Bruno 式任意键值 + 多环境）：
 * - 多环境页签：新增 / 内联重命名 / 确认删除
 * - 当前环境变量表：启用开关、键、值（secret 掩码）、secret 标记、说明、删除、新增行
 * - 全局变量表（低于集合/环境/运行变量优先级）
 * - 导入 .env 文本（KEY=VALUE；已存在且值非空的不覆盖）
 * - 所有变更即时写入本机持久化（防抖落盘 localStorage）
 */
const router = useRouter()
const project = useProject()
const session = useSession()
const ui = useUi()

const canEdit = computed(() => session.permitted('saveEnv'))
const active = computed(() => project.envs[project.envIndex])
const envVars = computed<EnvVar[]>(() => active.value?.vars ?? [])
const globalVars = computed<EnvVar[]>(() => project.globalVars)

const examplePath = '{{baseUrl}}/path'
const baseRow = computed(() => baseUrlRow(envVars.value))
const baseUrl = computed({
  get: () => baseRow.value?.value ?? '',
  set: (url: string) => project.updateEnv(project.envIndex, { url }),
})

const name = ref(active.value?.name ?? '')
watch(active, (env) => {
  name.value = env?.name ?? ''
})

/** 切换环境页签（原型 action "setenv:i"）；提示只说明环境变更，不暗示执行方式（D02） */
function onSetEnv(i: number): void {
  if (i === project.envIndex) return
  if (envImpPlan.value || envText.value.trim() || envImpText.value.trim()) {
    if (
      !window.confirm(
        '切换会清除待导入内容，已编辑变量会保留。继续切换到' + project.envs[i]?.name + '？',
      )
    )
      return
    cancelEnvImport()
    envText.value = ''
    showImp.value = false
  }
  project.setEnvIndex(i)
  ui.toast('已切换环境 · ' + (project.envs[i]?.name ?? ''))
}

/* —— 页签管理：新增 / 重命名 / 删除 —— */
function onAdd(): void {
  project.addEnv()
}

const editing = ref<number | null>(null)
const renameDraft = ref('')
const renameInput = ref<HTMLInputElement | null>(null)

function setRenameEl(el: Element | ComponentPublicInstance | null): void {
  renameInput.value = el instanceof HTMLInputElement ? el : null
}

function startRename(i: number): void {
  if (!canEdit.value) return
  renameDraft.value = project.envs[i]?.name ?? ''
  editing.value = i
  void nextTick(() => renameInput.value?.focus())
}

function commitRename(i: number): void {
  if (editing.value !== i) return
  editing.value = null
  if (project.renameEnv(i, renameDraft.value) && i === project.envIndex) {
    name.value = project.envs[i]?.name ?? ''
  }
}

function cancelRename(): void {
  editing.value = null
}

function onRemove(i: number): void {
  ui.openModal({ title: '删除环境', component: EnvRemoveModal, props: { index: i } })
}

function commitName(): void {
  const e = active.value
  if (!e || name.value === e.name) return
  project.renameEnv(project.envIndex, name.value)
  name.value = e.name
}

/* —— 变量行操作（直接修改当前环境 vars，经 persistWatch 深度监听落盘） —— */
function addVar(): void {
  if (!canEdit.value || !active.value) return
  active.value.vars.push({ key: '', value: '', secret: false, enabled: true, note: '' })
}

function removeVar(i: number): void {
  if (!canEdit.value || !active.value) return
  active.value.vars.splice(i, 1)
}

function toggleSecret(v: EnvVar): void {
  if (!canEdit.value) return
  v.secret = !v.secret
}

/* —— 全局变量行操作 —— */
function addGlobal(): void {
  if (!canEdit.value) return
  project.globalVars.push({ key: '', value: '', secret: false, enabled: true, note: '' })
}

function removeGlobal(i: number): void {
  if (!canEdit.value) return
  project.globalVars.splice(i, 1)
}

/* —— 导入 .env —— */
const envText = ref('')
const showImp = ref(false)
function toggleImp(): void {
  envImpOpen.value = false
  showImp.value = !showImp.value
}
function doImport(): void {
  if (!canEdit.value) return
  if (!envText.value.trim()) {
    ui.toast('请粘贴 .env 内容（每行 KEY=VALUE）')
    return
  }
  const n = project.importDotEnv(envText.value)
  if (!n) {
    ui.toast('未解析到有效的 KEY=VALUE 行')
    return
  }
  envText.value = ''
  showImp.value = false
  ui.toast(`已导入 ${n} 个变量`)
}

/** 应用变量（原型 action "saveEnv"，随后跳转接口页） */
function onSave(): void {
  if (!canEdit.value) return
  ui.toast('变量已应用')
  router.push('/api')
}

/* —— 环境文件独立导入 / 导出（SpecFerry 环境 JSON / Postman 环境文件） —— */
const flow = ref<'import' | 'export' | null>(null)
function toggleFlow(kind: 'import' | 'export') {
  flow.value = flow.value === kind ? null : kind
  envExportIncludeSecrets.value = false
  showImp.value = false
  envImpOpen.value = false
}
const envExportIncludeSecrets = ref(false)

function doExportEnvText(includeSecrets: boolean): void {
  const text = project.exportEnvsJson(includeSecrets)
  const stamp = new Date().toISOString().slice(0, 10).replaceAll('-', '')
  project.downloadFile(`specferry-envs-${stamp}.json`, text)
  ui.toast(
    includeSecrets
      ? '已导出环境 JSON（包含明文密钥，请妥善保管）'
      : '已导出环境 JSON（secret 仅占位值）',
  )
}

function onExportEnv(): void {
  if (!canEdit.value) return
  if (envExportIncludeSecrets.value) {
    ui.openModal({
      title: '导出明文环境变量',
      component: ConfirmDialog,
      props: {
        message:
          '当前勾选了「包含明文密钥」，导出的环境 JSON 会包含 secret 原值。请仅在本地完整备份时使用，不要分享给他人。',
        details: ['默认导出仅含掩码占位值（********）', '导入占位值不会覆盖本地真值'],
        confirmText: '包含明文并导出',
        danger: true,
        onConfirm: () => doExportEnvText(true),
      },
    })
    return
  }
  doExportEnvText(false)
}

const envImpOpen = ref(false)
const envImpText = ref('')
const envImpParsed = ref<ParsedEnvFile | null>(null)
const envImpPlan = ref<EnvImportPlan | null>(null)
const ENV_STATUS_LABEL: Record<string, string> = {
  add: '新增',
  update: '更新',
  conflict: '冲突',
  skip: '跳过',
}

function clearEnvImport(): void {
  envImpParsed.value = null
  envImpPlan.value = null
}

function toggleEnvImport(): void {
  if (!canEdit.value) return
  showImp.value = false
  envImpOpen.value = !envImpOpen.value
  if (!envImpOpen.value) {
    envImpText.value = ''
    clearEnvImport()
  }
}

async function onEnvImpFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  try {
    if (file.size > 5_000_000) throw new Error('环境文件超过 5 MB')
    envImpText.value = await file.text()
    envImpOpen.value = true
    previewEnvImportText()
    ui.toast(`已读取 ${file.name}`)
  } catch (err) {
    ui.toast('读取失败：' + (err instanceof Error ? err.message : '未知错误'))
  } finally {
    input.value = ''
  }
}

function previewEnvImportText(): void {
  clearEnvImport()
  const text = envImpText.value.trim()
  if (!text) {
    ui.toast('请粘贴或选择环境 JSON 文件')
    return
  }
  const parsed = project.parseEnvFile(text)
  envImpParsed.value = parsed
  if (parsed.error) {
    envImpPlan.value = {
      format: parsed.format,
      envs: [],
      rows: [],
      counts: { add: 0, update: 0, conflict: 0, skip: 0, total: 0 },
      error: parsed.error,
    }
    ui.toast(parsed.error)
    return
  }
  const plan = project.previewEnvImport(parsed)
  envImpPlan.value = plan
  ui.toast(
    `解析出 ${plan.counts.total} 项变量：新增 ${plan.counts.add} · 更新 ${plan.counts.update} · 冲突 ${plan.counts.conflict} · 跳过 ${plan.counts.skip}`,
  )
}

function envChoiceOptions(row: EnvImportRow): { value: EnvImportRow['choice']; label: string }[] {
  if (row.status === 'skip') return []
  if (row.status === 'conflict')
    return [
      { value: 'keepLocal', label: '保留本地' },
      { value: 'apply', label: '覆盖为导入值' },
      { value: 'skip', label: '跳过' },
    ]
  return [
    { value: 'apply', label: '写入' },
    { value: 'skip', label: '跳过' },
  ]
}

function setEnvChoice(row: EnvImportRow, e: Event): void {
  row.choice = (e.target as HTMLSelectElement).value as EnvImportRow['choice']
}

function applyEnvPlan(): void {
  const plan = envImpPlan.value
  if (!plan || plan.error) return
  const res = project.applyEnvImport(plan)
  if (!res.added && !res.updated && !res.envsCreated) {
    ui.toast('没有写入任何变量')
    return
  }
  ui.toast(
    `环境导入完成：新增 ${res.added} · 更新 ${res.updated} · 跳过 ${res.skipped}${
      res.envsCreated ? ` · 新建环境 ${res.envsCreated}` : ''
    }`,
  )
  envImpText.value = ''
  envImpOpen.value = false
  clearEnvImport()
}

function cancelEnvImport(): void {
  envImpText.value = ''
  clearEnvImport()
  envImpOpen.value = false
}
</script>

<template>
  <article class="page envPage">
    <div class="spread envHead">
      <div>
        <h1>环境管理</h1>
        <p class="sub">编辑和切换环境对下一次请求立即生效。</p>
      </div>
      <div class="row envTools">
        <button class="btn" :aria-expanded="flow === 'import'" @click="toggleFlow('import')">
          导入
        </button>
        <button class="btn" :aria-expanded="flow === 'export'" @click="toggleFlow('export')">
          导出
        </button>
        <button v-if="canEdit" class="btn primary" title="应用变量" @click="onSave">
          <AppIcon name="save" :size="16" />应用变量
        </button>
      </div>
    </div>

    <p v-if="envImpPlan || envImpText.trim() || envText.trim()" class="sub">有待处理的导入内容。</p>
    <div v-if="flow === 'export'" class="row envTools panel">
      <label
        class="row"
        style="gap: 6px"
        title="勾选后导出的环境 JSON 包含明文密钥（导出前需确认）"
      >
        <input v-model="envExportIncludeSecrets" type="checkbox" />
        <span>导出含明文</span>
      </label>
      <button class="btn" title="导出环境 JSON（默认 secret 仅占位值）" @click="onExportEnv">
        <AppIcon name="download" :size="16" />导出环境 JSON
      </button>
    </div>
    <div v-if="flow === 'import'" class="row envTools panel">
      <button class="btn" title="导入环境 JSON / Postman 环境文件" @click="toggleEnvImport">
        <AppIcon name="upload" :size="16" />导入环境文件
      </button>
      <button class="btn" title="导入 .env" @click="toggleImp">
        <AppIcon name="upload" :size="16" />导入 .env
      </button>
    </div>
    <div v-if="envImpOpen" class="panel">
      <h3>导入环境文件</h3>
      <p class="sub">
        支持 SpecFerry 环境 JSON（format: specferry-env）、Postman 环境文件（values 数组）与简单键值
        JSON。 先预览新增 / 冲突 /
        跳过再确认写入；占位值（********）不会覆盖本地真值，禁用与密钥标志会保留。
      </p>
      <div class="row" style="flex-wrap: wrap; align-items: flex-start; gap: 12px">
        <label style="flex: 1 1 300px; min-width: 0">
          选择文件（.json）
          <input
            type="file"
            class="field"
            accept=".json,application/json"
            :disabled="!canEdit"
            @change="onEnvImpFile"
          />
        </label>
        <label style="flex: 1 1 340px; min-width: 0">
          或粘贴内容
          <textarea
            v-model="envImpText"
            class="field"
            rows="5"
            spellcheck="false"
            placeholder='{"format":"specferry-env","envs":[...]} 或 Postman 环境 JSON'
            @change="clearEnvImport"
          ></textarea>
        </label>
      </div>
      <div class="actions" style="justify-content: flex-start">
        <button class="btn" :disabled="!canEdit" @click="previewEnvImportText">解析预览</button>
        <button class="btn" @click="cancelEnvImport">关闭</button>
      </div>
      <template v-if="envImpPlan">
        <p v-if="envImpPlan.error" class="notice">{{ envImpPlan.error }}</p>
        <template v-else>
          <p class="sub" style="margin: 10px 0 6px">
            共 {{ envImpPlan.counts.total }} 项：新增 {{ envImpPlan.counts.add }} · 更新
            {{ envImpPlan.counts.update }} · 冲突 {{ envImpPlan.counts.conflict }} · 跳过
            {{ envImpPlan.counts.skip }}
          </p>
          <table class="varTable">
            <thead>
              <tr>
                <th>环境</th>
                <th>状态</th>
                <th>处理方式</th>
                <th>键</th>
                <th>值</th>
                <th>启用</th>
                <th>密钥</th>
                <th>说明</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in envImpPlan.rows" :key="row.id">
                <td>{{ row.envName }}</td>
                <td>
                  <span class="tag">{{ ENV_STATUS_LABEL[row.status] }}</span>
                </td>
                <td>
                  <select
                    v-if="envChoiceOptions(row).length"
                    class="field"
                    :value="row.choice"
                    @change="setEnvChoice(row, $event)"
                  >
                    <option v-for="o in envChoiceOptions(row)" :key="o.value" :value="o.value">
                      {{ o.label }}
                    </option>
                  </select>
                  <span v-else class="mute">—</span>
                </td>
                <td class="mono">{{ row.key }}</td>
                <td class="cut mono" style="max-width: 200px">
                  {{ row.secret ? (row.value ? '********' : '') : row.value }}
                </td>
                <td>{{ row.enabled ? '是' : '否' }}</td>
                <td>{{ row.secret ? '是' : '否' }}</td>
                <td class="sub" style="white-space: normal">{{ row.reason }}</td>
              </tr>
              <tr v-if="!envImpPlan.rows.length">
                <td colspan="8" class="mute">文件中没有可导入的变量</td>
              </tr>
            </tbody>
          </table>
          <div class="actions" style="justify-content: flex-start">
            <button class="btn primary" :disabled="!canEdit" @click="applyEnvPlan">确认导入</button>
            <button class="btn" @click="cancelEnvImport">取消（不修改）</button>
          </div>
        </template>
      </template>
    </div>

    <div v-if="showImp" class="panel">
      <h3>导入 .env</h3>
      <textarea
        v-model="envText"
        class="field"
        rows="5"
        placeholder="KEY=VALUE&#10;# 注释&#10;export BASE_URL=http://localhost:8080"
      ></textarea>
      <div class="actions" style="justify-content: flex-start">
        <button class="btn primary" @click="doImport">导入到当前环境</button>
        <button class="btn" @click="showImp = false">取消</button>
      </div>
    </div>

    <div class="envLayout">
      <div class="envTabs" role="group" aria-label="切换环境">
        <div
          v-for="(e, i) in project.envs"
          :key="e.id || i"
          class="envTab"
          :class="{ selected: project.envIndex === i }"
        >
          <input
            v-if="editing === i"
            :ref="setRenameEl"
            v-model="renameDraft"
            class="renameBox"
            :aria-label="'重命名环境 ' + e.name"
            @keydown.enter.prevent="commitRename(i)"
            @keydown.esc.prevent="cancelRename"
            @blur="commitRename(i)"
          />
          <template v-else>
            <button
              class="envLabel"
              :aria-pressed="project.envIndex === i"
              :title="e.name"
              @click="onSetEnv(i)"
              @dblclick="startRename(i)"
            >
              <span class="envInitial">{{ e.name.slice(0, 1) }}</span>
              <span class="cut">{{ e.name }}</span>
            </button>
            <template v-if="project.envIndex === i && canEdit">
              <button
                class="icon"
                title="重命名环境"
                aria-label="重命名环境"
                @click="startRename(i)"
              >
                <AppIcon name="pencil" :size="14" />
              </button>
              <button
                v-if="project.envs.length > 1"
                class="icon deleteEnv"
                title="删除环境"
                aria-label="删除环境"
                @click="onRemove(i)"
              >
                <AppIcon name="trash-2" :size="14" />
              </button>
            </template>
          </template>
        </div>
        <button v-if="canEdit" class="plain addEnv" @click="onAdd">
          <AppIcon name="plus" :size="15" />新增环境
        </button>
      </div>

      <div class="envDetail">
        <section v-if="active" class="baseSection">
          <h2><AppIcon name="layers" :size="17" />{{ active.name }}</h2>
          <BaseUrlField v-model="baseUrl" :row="baseRow" :disabled="!canEdit" />
          <p v-if="baseRow?.enabled === false" class="sub">
            baseUrl 已禁用，当前环境的前置 URL 不会生效。
            <button v-if="canEdit" class="link" @click="baseRow.enabled = true">启用</button>
          </p>
          <p v-else class="sub">
            在请求地址中使用 <code>{{ examplePath }}</code>，切换环境即可更换前置 URL。
          </p>
        </section>
        <VariableTable
          :rows="envVars"
          :can-edit="canEdit"
          @add="addVar"
          @remove="removeVar"
          @toggle-secret="toggleSecret"
        >
          <label class="envName">
            环境名称
            <input
              v-model="name"
              class="field"
              :disabled="!canEdit"
              @keydown.esc.prevent="name = active?.name ?? ''"
              @keydown.enter.prevent="($event.target as HTMLInputElement).blur()"
              @blur="commitName"
            />
          </label>
        </VariableTable>
        <VariableTable
          global
          :rows="globalVars"
          :can-edit="canEdit"
          @add="addGlobal"
          @remove="removeGlobal"
          @toggle-secret="toggleSecret"
        />
      </div>
    </div>
    <div class="notice">
      环境变量与全局变量保存在本机浏览器（localStorage），刷新不丢失、不上传服务器。
      标记为密钥（secret）的变量仅在界面显示掩码、导出与日志/报告脱敏；<b>本地仍为明文保存（非加密）</b>。
      导出默认只含占位值（********），导入占位值不会覆盖本地真值。
    </div>
  </article>
</template>

<style scoped>
.envHead,
.envTools {
  flex-wrap: wrap;
  gap: 10px;
}
.envHead {
  row-gap: 16px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--line);
}
.envHead code {
  color: var(--accent);
}
.envLayout {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 20px;
  margin-top: 20px;
}
.envDetail {
  min-width: 0;
}
.baseSection {
  margin-bottom: 24px;
}
.baseSection h2 {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 6px 0 18px;
  overflow-wrap: anywhere;
}
.baseSection .sub {
  margin-top: 7px;
  line-height: 1.6;
}
.baseSection code {
  color: var(--accent);
}
.baseSection :deep(.baseField input) {
  border-color: color-mix(in srgb, var(--accent) 36%, var(--line));
}
.baseSection :deep(.baseField input:focus) {
  border-color: var(--accent);
}
.envInitial {
  display: grid;
  place-items: center;
  flex: none;
  width: 21px;
  height: 21px;
  border-radius: 5px;
  color: var(--accent);
  background: var(--light);
  font-size: 12px;
}
.selected .envInitial {
  background: var(--bg);
}
@media (min-width: 1000px) {
  .envLayout {
    grid-template-columns: 192px minmax(0, 1fr);
    gap: 24px;
  }
  .envLayout .envTabs {
    flex-direction: column;
    flex-wrap: nowrap;
    align-items: stretch;
    border-right: 1px solid var(--line);
    padding-right: 14px;
  }
  .envLabel {
    flex: 1;
    justify-content: flex-start;
  }
  .envTabs .addEnv {
    justify-content: flex-start;
    padding-left: 14px;
    margin-top: 8px;
  }
}
.envTabs,
.envTab,
.envName {
  display: flex;
  align-items: center;
  min-width: 0;
}
.envTabs {
  flex-wrap: wrap;
  gap: 5px;
}
.envTab {
  border-radius: var(--r);
  color: var(--muted);
}
.envTab:hover {
  background: var(--hover);
}
.envTab.selected {
  color: var(--accent);
  background: var(--light);
  padding-right: 4px;
}
.envLabel {
  height: 36px;
  min-width: 0;
  max-width: 210px;
  padding: 0 12px;
  font-size: 13px;
  border-radius: inherit;
}
.selected .envLabel {
  font-weight: 600;
  padding-right: 6px;
}
.envTab .icon {
  width: 27px;
  height: 27px;
  color: var(--accent);
}
.envTab .icon:hover {
  background: var(--bg);
}
.envTab .deleteEnv:hover {
  color: var(--red);
}
.addEnv {
  color: var(--accent);
}
.renameBox {
  width: 150px;
  height: 32px;
  margin: 2px;
  padding: 2px 9px;
  font-size: 13px;
  border: 1px solid var(--edge);
  border-radius: 6px;
  background: var(--bg);
}
.envName {
  gap: 10px;
  white-space: nowrap;
  color: var(--muted);
}
.envName .field {
  margin: 0;
  width: 200px;
  padding-block: 5px;
}
.envPage .panel {
  overflow-x: auto;
}
.varTable {
  width: 100%;
  border-collapse: collapse;
  margin: 8px 0;
}
.varTable th {
  text-align: left;
  font-size: 12px;
  font-weight: 500;
  color: var(--muted);
  padding: 4px 6px;
}
.varTable td {
  padding: 3px 4px;
  vertical-align: middle;
}
.varTable .field {
  width: 100%;
  min-width: 0;
}
</style>
