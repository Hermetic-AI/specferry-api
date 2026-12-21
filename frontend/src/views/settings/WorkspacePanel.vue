<script setup lang="ts">
/**
 * 桌面端本地工作区面板（由 SettingsView 挂载；不修改 SettingsView）：
 * - 展示工作区状态 / 错误 / 空目录初始化确认 / 只读预览与另存副本
 * - 集合列表（切换 / 新建 / 重命名 / 导入导出 / 删除）与跨集合引用检查
 * - 环境文件信息与「复用切换前环境」显式选项
 * - 冲突处理入口、同步失败 / 备份信息
 * - SecretRef / 系统安全密钥存储 / PFX 密码状态与旧明文迁移
 */
import { computed, onMounted, ref } from 'vue'
import { useWorkspace } from '@/stores/workspace'
import { useProject, type LegacySecretsMigrationReport } from '@/stores/project'
import { useUi } from '@/stores/ui'
import { isDesktopRuntime } from '@/desktop'
import { pfxSecretState } from '@/desktop/settings'
import { secretsAvailable } from '@/secrets'

const workspace = useWorkspace()
const project = useProject()
const ui = useUi()
const desktop = isDesktopRuntime()

const secretOk = ref<boolean | null>(null)
const newCollectionName = ref('')
const renamingId = ref('')
const renameValue = ref('')
const importInput = ref<HTMLInputElement | null>(null)
const refWarnings = ref<string[]>([])
const checkingRefs = ref(false)
const migrating = ref(false)
const migrationReport = ref<LegacySecretsMigrationReport | null>(null)
const busy = ref(false)

const statusLabel = computed(() => {
  const map: Record<string, string> = {
    valid: '已连接',
    empty: '空目录（待初始化）',
    corrupt: '文件损坏',
    unsupported: '版本不受支持',
    'too-large': '文件超限',
    unreadable: '不可读',
    '': '未打开',
  }
  return map[workspace.status] || workspace.status
})

const secretAvailableLabel = computed(() => {
  const v = secretOk.value ?? pfxSecretState.available
  if (v === null || v === undefined) return '检测中…'
  return v ? '可用（桌面安全密钥存储）' : '不可用（不会明文落盘，仅本次会话使用）'
})

const totalMissingRefs = computed(() => {
  const set = new Set<string>([
    ...project.missingSecretRefs,
    ...workspace.collectionMissingRefs,
  ])
  return [...set]
})

onMounted(() => {
  if (!desktop) return
  void secretsAvailable()
    .then((v) => {
      secretOk.value = v
    })
    .catch(() => {
      secretOk.value = false
    })
})

async function onOpen(): Promise<void> {
  busy.value = true
  try {
    await workspace.open()
  } finally {
    busy.value = false
  }
}

async function onClose(): Promise<void> {
  await workspace.close()
}

async function onSyncNow(): Promise<void> {
  await workspace.syncNow(true)
}

async function onInitialize(mode: 'empty' | 'copy'): Promise<void> {
  await workspace.initializeEmpty(mode)
}

async function onCreateCollection(): Promise<void> {
  const name = newCollectionName.value.trim()
  if (!name) return
  const id = await workspace.createCollection(name)
  if (id) newCollectionName.value = ''
}

function startRename(id: string, current: string): void {
  renamingId.value = id
  renameValue.value = current
}

async function confirmRename(): Promise<void> {
  if (!renamingId.value) return
  const ok = await workspace.renameCollection(renamingId.value, renameValue.value)
  if (ok) {
    renamingId.value = ''
    renameValue.value = ''
  }
}

async function onExportCollection(id: string): Promise<void> {
  const content = await workspace.exportCollectionJson(id)
  if (!content) return
  const name = (workspace.collections.find((c) => c.id === id)?.name || id) + '.specferry-collection.json'
  try {
    const a = document.createElement('a')
    a.href = URL.createObjectURL(new Blob([content], { type: 'application/json;charset=utf-8' }))
    a.download = name
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1200)
  } catch {
    project.downloadFile(name, content)
  }
}

function triggerImport(): void {
  importInput.value?.click()
}

async function onImportFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  try {
    const text = await file.text()
    await workspace.importCollectionJson(text)
  } catch (err) {
    ui.toast('读取集合文件失败：' + (err instanceof Error ? err.message : '未知错误'))
  }
}

async function onCheckRefs(): Promise<void> {
  checkingRefs.value = true
  try {
    refWarnings.value = await workspace.checkCrossCollectionRefs()
    if (!refWarnings.value.length) ui.toast('跨集合引用检查通过')
  } finally {
    checkingRefs.value = false
  }
}

async function onReuseEnv(): Promise<void> {
  await workspace.reusePreviousEnv()
}

async function onMigrateSecrets(): Promise<void> {
  if (migrating.value) return
  migrating.value = true
  try {
    const report = await project.migrateLegacySecrets()
    migrationReport.value = report
    if (report.migrated) ui.toast(`已迁移 ${report.migrated} 项明文密钥到系统安全密钥存储`)
    else if (report.skipped) ui.toast('未迁移（' + (report.notes[0] || '无需迁移') + '）')
    else ui.toast('未发现需要迁移的明文密钥')
  } finally {
    migrating.value = false
  }
}
</script>

<template>
  <div v-if="desktop" class="panel" style="margin-top: 12px">
    <div class="spread">
      <h3>桌面端 · 工作区</h3>
      <span class="tag">状态：{{ statusLabel }}</span>
    </div>
    <p class="sub">
      文件夹工作区（类似 Bruno）：集合 / 环境 / 全局变量写入本地目录，修改自动保存；支持多集合与工作区级状态隔离。
    </p>

    <div class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 8px">
      <button class="btn primary" :disabled="busy" @click="onOpen">打开工作区目录</button>
      <template v-if="workspace.ready">
        <button class="btn" :disabled="workspace.syncing" @click="onSyncNow">立即保存</button>
        <button class="btn" @click="workspace.reveal()">在文件夹中显示</button>
        <button class="btn" @click="onClose">关闭工作区</button>
      </template>
    </div>

    <p v-if="workspace.ready" class="sub" style="margin-top: 8px">
      当前工作区：<code>{{ workspace.root }}</code>
      <span v-if="workspace.workspaceId"> · ID <code>{{ workspace.workspaceId }}</code></span>
      <span v-if="workspace.dirty"> · 有未写入改动</span>
      <span v-if="workspace.syncing"> · 正在写入…</span>
      <span v-else-if="workspace.lastSyncAt"> · 已保存 {{ workspace.lastSyncAt }}</span>
    </p>

    <p v-if="workspace.lastSyncError" class="notice">
      {{ workspace.lastSyncError }}
      <template v-if="workspace.lastBackup">（已保留备份：<code>{{ workspace.lastBackup }}</code>）</template>
    </p>
    <ul v-if="workspace.errors.length" class="notice" style="margin: 6px 0 0 18px; padding: 0">
      <li v-for="(err, i) in workspace.errors" :key="i">{{ err }}</li>
    </ul>

    <!-- 异常目录预览（D01：保留原连接，不写盘） -->
    <div v-if="workspace.readOnlyPreview && workspace.previewTarget" class="notice" style="margin-top: 8px">
      <p style="margin: 0 0 6px">
        目标目录异常（{{ workspace.previewTarget.status }}）：
        <code>{{ workspace.previewTarget.root }}</code>
        。当前内存内容未受影响，未向该目录写入任何文件。
      </p>
      <div class="row" style="flex-wrap: wrap; gap: 8px">
        <button class="btn small" :disabled="workspace.readOnlyPreview && !workspace.ready" @click="workspace.saveCopy()">
          另存当前集合恢复副本（可能含凭据，仅限本机）
        </button>
        <button class="btn small" @click="workspace.clearPreviewError()">忽略错误</button>
      </div>
    </div>

    <!-- 空目录初始化确认（D01：只有确认空目录后才允许新建，且写盘成功后才提示） -->
    <div v-if="workspace.status === 'empty' && workspace.needsInit" class="notice" style="margin-top: 8px">
      <p style="margin: 0 0 6px">
        目录 <code>{{ workspace.root }}</code> 为空或尚无工作区清单。请显式选择初始化方式（不会自动写盘）：
      </p>
      <div class="row" style="flex-wrap: wrap; gap: 8px">
        <button class="btn primary small" :disabled="workspace.initializing" @click="onInitialize('empty')">
          新建空集合
        </button>
        <button class="btn small" :disabled="workspace.initializing" @click="onInitialize('copy')">
          复制当前集合到这里
        </button>
      </div>
    </div>

    <!-- 环境文件信息与显式复用 -->
    <div v-if="workspace.status === 'valid'" class="sub" style="margin-top: 4px">
      环境文件：
      <code>{{ workspace.envFile || '（无环境文件，使用空白配置）' }}</code>
      <span v-if="workspace.envInfo.corrupt"> · 损坏</span>
      <span v-else-if="workspace.envInfo.exists">
        · {{ workspace.envInfo.envCount }} 个环境 / {{ workspace.envInfo.varCount }} 个变量
      </span>
      <span v-if="workspace.hasPreviousEnv">
        ·
        <button class="link" @click="onReuseEnv">复用切换前的环境配置</button>
      </span>
    </div>

    <!-- 冲突入口 -->
    <div v-if="workspace.conflict" class="notice" style="margin-top: 8px">
      检测到外部文件变更与本地未保存修改冲突：
      <button class="link" @click="workspace.showConflictDialog()">处理冲突</button>
      <span class="mute">（自动保存已暂停）</span>
    </div>

    <!-- 多集合 -->
    <template v-if="workspace.status === 'valid'">
      <h4 style="margin: 12px 0 6px">集合</h4>
      <div class="tablebox">
        <table>
          <thead>
            <tr>
              <th>集合</th>
              <th>ID</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="c in workspace.collections" :key="c.id">
              <td>
                <template v-if="renamingId === c.id">
                  <input
                    v-model="renameValue"
                    class="field"
                    style="min-width: 140px"
                    @keyup.enter="confirmRename"
                  />
                </template>
                <template v-else>
                  {{ c.name }}
                  <span v-if="c.id === workspace.activeCollectionId" class="tag">当前</span>
                </template>
              </td>
              <td><code>{{ c.id }}</code></td>
              <td>
                <span class="row" style="flex-wrap: wrap; gap: 6px">
                  <template v-if="renamingId === c.id">
                    <button class="link" @click="confirmRename">保存</button>
                    <button class="link" @click="renamingId = ''">取消</button>
                  </template>
                  <template v-else>
                    <button
                      v-if="c.id !== workspace.activeCollectionId"
                      class="link"
                      @click="workspace.switchCollection(c.id)"
                    >
                      切换
                    </button>
                    <button class="link" @click="startRename(c.id, c.name)">重命名</button>
                    <button class="link" @click="onExportCollection(c.id)">导出脱敏副本</button>
                    <button
                      v-if="workspace.collections.length > 1 && !workspace.conflict"
                      class="link danger"
                      @click="workspace.deleteCollection(c.id)"
                    >
                      删除
                    </button>
                  </template>
                </span>
              </td>
            </tr>
            <tr v-if="!workspace.collections.length">
              <td colspan="3" class="mute">暂无集合</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 8px">
        <input v-model="newCollectionName" class="field" placeholder="新集合名称" style="max-width: 200px" />
        <button class="btn small" :disabled="!newCollectionName.trim()" @click="onCreateCollection">
          新建集合
        </button>
        <button class="btn small" @click="triggerImport">导入集合 JSON</button>
        <button class="btn small" :disabled="checkingRefs" @click="onCheckRefs">
          {{ checkingRefs ? '检查中…' : '检查跨集合引用' }}
        </button>
        <input ref="importInput" type="file" accept="application/json,.json" hidden @change="onImportFile" />
      </div>
      <ul v-if="refWarnings.length" class="notice" style="margin: 8px 0 0 18px; padding: 0">
        <li v-for="(w, i) in refWarnings" :key="i">{{ w }}</li>
      </ul>
    </template>

    <!-- 密钥与 SecretRef 状态 -->
    <div class="sub" style="margin-top: 12px; padding-top: 8px; border-top: 1px solid var(--border, #e5e7eb)">
      <p style="margin: 0 0 4px">
        系统安全密钥存储（safeStorage）：{{ secretAvailableLabel }}
        <span v-if="pfxSecretState.persisted"> · PFX 密码已安全保存</span>
        <span v-else-if="pfxSecretState.sessionOnly"> · PFX 密码仅本次会话有效</span>
      </p>
      <p v-if="project.hasPlaintextSecrets" class="notice" style="margin: 4px 0">
        当前存在以明文保存的 secret 变量（Web 端或系统安全密钥存储不可用）。桌面端启用 safeStorage 后可迁入安全存储。
      </p>
      <p v-if="totalMissingRefs.length" class="notice" style="margin: 4px 0">
        缺失密钥引用（需补填，不会把占位符当真实值发送）：
        <code v-for="k in totalMissingRefs" :key="k" style="margin-right: 6px">{{ k }}</code>
      </p>
      <div class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 4px">
        <button class="btn small" :disabled="migrating" @click="onMigrateSecrets">
          {{ migrating ? '迁移中…' : '迁移旧明文密钥到系统安全密钥存储' }}
        </button>
      </div>
      <div v-if="migrationReport" style="margin-top: 6px">
        <p class="sub" style="margin: 0">
          迁移结果：已迁移 {{ migrationReport.migrated }} 项，跳过 {{ migrationReport.skipped }} 项，缺失
          {{ migrationReport.missing.length }} 项。
        </p>
        <ul v-if="migrationReport.notes.length" class="sub" style="margin: 4px 0 0 18px; padding: 0">
          <li v-for="(n, i) in migrationReport.notes" :key="i">{{ n }}</li>
        </ul>
      </div>
    </div>

    <!-- 最近工作区 -->
    <div v-if="workspace.recent.length" class="row" style="flex-wrap: wrap; gap: 6px; margin-top: 8px">
      <span class="mute">最近：</span>
      <button
        v-for="r in workspace.recent"
        :key="r"
        class="link"
        :title="r"
        @click="workspace.open(r)"
      >
        {{ r.split(/[\\/]/).filter(Boolean).pop() || r }}
      </button>
    </div>
  </div>
</template>
