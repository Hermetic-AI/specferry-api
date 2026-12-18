<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { platformApi } from '@/api/platform'
import type { SnapshotObject } from '@/api/types'
import { useApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { usePlatformMapping, isUuidV4, type IdMapEntry } from '@/stores/platformMapping'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'

/**
 * 本地 ID ↔ 在线 UUID v4 映射面板（D6–D7 / W08）：
 * - 映射按「服务端 / 账号 / 本地集合 / 项目 / 协作线」独立保存，只绑定身份，不搬运本地集合内容。
 * - 旧映射（缺账号/集合字段）或备份恢复条目显示为待认领；必须与当前在线快照校验
 *   对象类型、ID、摘要一致后才生效；不一致/远端已删进入待处理列表，可手工重新选择。
 * - 变更映射前展示受影响的本地场景引用；「复制映射」不再凭空生成在线 UUID，避免制造空映射。
 */
const platform = usePlatform()
const apis = useApis()
const mapping = usePlatformMapping()
const ui = useUi()

const canRead = computed(() => platform.isOnline && platform.can('contract.read'))
const snapshotObjects = ref<SnapshotObject[]>([])
const loading = ref(false)
const loadError = ref('')
const localInput = ref('')
const localLabel = ref('')
const onlineInput = ref('')
const reselect = ref<Record<string, string>>({})

let token = 0
let controller: AbortController | null = null

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

function objectKind(item: SnapshotObject): string {
  return str(asRecord(item.object)?.['kind']) || 'unknown'
}

function objectTitle(item: SnapshotObject): string {
  const obj = asRecord(item.object) ?? {}
  const kind = str(obj['kind'])
  const manual = asRecord(obj['manual'])
  const contract = asRecord(obj['contract'])
  const name = str(obj['name'])
  const id = str(obj['id'])
  const method = str(contract?.['method'])
  const path = str(contract?.['path'])
  if (kind === 'operation') {
    return str(manual?.['summary']) || [method, path].filter(Boolean).join(' ') || id
  }
  if (kind === 'folder' || kind === 'schema') return name || id
  if (kind === 'settings') return str(obj['title']) || '文档设置'
  return str(manual?.['summary']) || name || str(obj['title']) || id
}

const onlineOptions = computed(() =>
  snapshotObjects.value
    .map((item) => {
      const obj = asRecord(item.object)
      return {
        onlineId: str(obj?.['id']).toLowerCase(),
        kind: objectKind(item),
        title: objectTitle(item),
        digest: str(item.digest),
      }
    })
    .filter((o) => isUuidV4(o.onlineId)),
)

const localOptions = computed(() =>
  apis.items
    .filter((item) => typeof item.id === 'string' && item.id)
    .map((item) => ({
      id: item.id as string,
      label: `${item.name} · ${item.m} · ${item.id}`,
    })),
)

const sortedEntries = computed<IdMapEntry[]>(() => [
  ...mapping.entries.filter((e) => e.status === 'active'),
  ...mapping.entries.filter((e) => e.status !== 'active'),
])

function shortHash(v: string): string {
  return v.length > 12 ? v.slice(0, 12) + '…' : v
}

function statusLabel(status: IdMapEntry['status']): string {
  switch (status) {
    case 'active':
      return '生效'
    case 'pending-claim':
      return '待认领'
    case 'invalid':
      return '失效（类型/摘要不一致）'
    default:
      return '远端已删除'
  }
}

function refsOf(e: Pick<IdMapEntry, 'localId' | 'onlineId'>): string {
  const refs = mapping.affectedScenarios(e.localId, e.onlineId)
  if (!refs.length) return '—'
  return refs.map((r) => `${r.scenarioName} ×${r.stepCount}`).join('；')
}

function resetSnapshot(): void {
  token++
  controller?.abort()
  controller = null
  loading.value = false
  loadError.value = ''
  snapshotObjects.value = []
  onlineInput.value = ''
  reselect.value = {}
}

async function loadSnapshot(): Promise<void> {
  if (!canRead.value) {
    resetSnapshot()
    return
  }
  const pid = platform.projectId
  const lid = platform.lineId
  if (!pid || !lid) {
    resetSnapshot()
    return
  }
  const my = ++token
  controller?.abort()
  const ctrl = new AbortController()
  controller = ctrl
  loading.value = true
  loadError.value = ''
  try {
    const res = await platformApi.snapshot(pid, lid, undefined, ctrl.signal)
    if (my !== token || ctrl.signal.aborted) return
    if (platform.projectId !== pid || platform.lineId !== lid) return
    if (res.projectId !== pid || res.lineId !== lid) {
      loadError.value = '服务端返回的快照上下文与当前项目/协作线不一致，已忽略'
      return
    }
    snapshotObjects.value = res.objects
    // 快照到达后自动与映射校验：类型/ID/摘要一致才激活，缺失/不一致进入待处理
    mapping.verifyAgainstSnapshot(res)
    const sum = mapping.verifySummary
    const pendingCount = sum.pending + sum.invalid + sum.missing
    if (pendingCount > 0) {
      ui.toast(`映射校验完成：生效 ${sum.active} 条，待处理 ${pendingCount} 条（请核对后认领或重新选择）`)
    }
  } catch (err) {
    if (my !== token) return
    loadError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (my === token) loading.value = false
  }
}

function onPickLocalItem(e: Event): void {
  const id = (e.target as HTMLSelectElement).value
  if (!id) return
  const item = apis.items.find((x) => x.id === id)
  localInput.value = id
  localLabel.value = item ? `${item.name} · ${item.m}` : ''
}

function doBind(localId: string, onlineId: string): boolean {
  const onlineObj = onlineOptions.value.find((o) => o.onlineId === onlineId.toLowerCase())
  if (!onlineObj) {
    ui.toast('请选择当前在线快照中的对象（先刷新在线对象）')
    return false
  }
  const entry = mapping.bind(localId, onlineObj.onlineId, {
    kind: onlineObj.kind,
    label: onlineObj.title,
  })
  if (!entry) {
    ui.toast('绑定失败：本地 ID 或在线 UUID 无效')
    return false
  }
  if (entry.status === 'active') {
    ui.toast(`已绑定并校验映射：${entry.localId} ↔ ${entry.onlineId}`)
  } else {
    ui.toast(`已保存映射，但状态为${statusLabel(entry.status)}：${entry.reason || '待校验'}`)
  }
  return true
}

/** 变更映射前展示受影响的本地场景引用；有引用时需确认后才执行。 */
function withScenarioConfirm(
  localId: string,
  onlineId: string,
  actionLabel: string,
  apply: () => void,
): void {
  const refs = mapping.affectedScenarios(localId, onlineId)
  if (!refs.length) {
    apply()
    return
  }
  const details = refs.map((r) => `场景「${r.scenarioName}」：${r.stepCount} 步引用此本地/在线 ID`)
  ui.openModal({
    title: `确认${actionLabel}`,
    component: ConfirmDialog,
    props: {
      message: `该映射被 ${refs.length} 个本地场景引用，${actionLabel}后这些场景将使用新的映射指向。`,
      details: [...details, '取消将不做任何更改。'],
      confirmText: `确认${actionLabel}`,
      danger: true,
      onConfirm: apply,
    },
  })
}

function onBind(): void {
  const localId = localInput.value.trim()
  const onlineId = onlineInput.value.trim().toLowerCase()
  if (!localId) {
    ui.toast('请先选择或填写本地 ID')
    return
  }
  if (!isUuidV4(onlineId)) {
    ui.toast('在线对象 ID 必须是规范形式的 UUID v4')
    return
  }
  withScenarioConfirm(localId, onlineId, '绑定映射', () => {
    if (!doBind(localId, onlineId)) return
    localInput.value = ''
    localLabel.value = ''
    onlineInput.value = ''
  })
}

function onRebind(entry: IdMapEntry): void {
  const picked = (reselect.value[entry.localId] ?? '').trim().toLowerCase()
  if (!isUuidV4(picked)) {
    ui.toast('请先在待处理行选择新的在线对象')
    return
  }
  withScenarioConfirm(entry.localId, picked, '重新绑定', () => {
    if (doBind(entry.localId, picked)) {
      const next = { ...reselect.value }
      delete next[entry.localId]
      reselect.value = next
    }
  })
}

function onClaim(entry: IdMapEntry): void {
  if (!mapping.snapshotInfo.loaded) {
    ui.toast('请先刷新在线对象快照后再校验认领')
    void loadSnapshot()
    return
  }
  const updated = mapping.claimMapping(entry.localId)
  if (!updated) {
    ui.toast('认领失败：未找到映射或当前快照不可用')
    return
  }
  if (updated.status === 'active') {
    ui.toast(`已认领并校验映射：${updated.localId} ↔ ${updated.onlineId}`)
  } else {
    ui.toast(`无法认领：${updated.reason || '在线对象不存在'}`)
  }
}

function onVerify(): void {
  if (!mapping.snapshotInfo.loaded) {
    void loadSnapshot()
    return
  }
  const sum = mapping.verifyAgainstSnapshot()
  const pending = sum.pending + sum.invalid + sum.missing
  ui.toast(`映射校验完成：生效 ${sum.active} 条，待处理 ${pending} 条`)
}

function onUnbind(entry: IdMapEntry): void {
  withScenarioConfirm(entry.localId, entry.onlineId, '解除映射', () => {
    mapping.unbindLocal(entry.localId)
    ui.toast(`已解除映射：${entry.localId} ↔ ${entry.onlineId}`)
  })
}

watch(
  () =>
    [
      platform.isOnline,
      platform.user?.userId,
      platform.projectId,
      platform.lineId,
      platform.capsProjectId,
    ] as const,
  () => {
    void loadSnapshot()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  token++
  controller?.abort()
  controller = null
})
</script>

<template>
  <div class="panel" style="margin-top: 12px">
    <div class="spread" style="flex-wrap: wrap; gap: 8px">
      <h3>对象 ID 映射（本地 ↔ 在线）</h3>
      <span class="tag">
        {{ mapping.activeTotal }} 条生效 · {{ mapping.pendingTotal }} 条待处理 · 独立保存
      </span>
    </div>
    <p class="sub" style="margin-top: 6px">
      本地集合保留 req 前缀 ID；映射按服务端 / 账号 / 本地集合 / 项目 / 协作线分别保存在本机，不写入本地集合。
      旧映射、恢复的旧备份或他人条目会标记为「待认领」，必须与当前在线快照校验对象类型、ID 与摘要一致后才生效；
      账号切换或切换协作线后不会自动绑定他人条目。
    </p>
    <p class="sub mono" style="word-break: break-all">
      范围：{{ mapping.scopeParts.server }} / 账号 {{ mapping.scopeParts.userId || '未登录' }} /
      集合 {{ mapping.scopeParts.collectionKey }} / 项目 {{ mapping.scopeParts.projectId || '未选择' }} /
      协作线 {{ mapping.scopeParts.lineId || '未选择' }}
    </p>
    <p v-if="mapping.snapshotInfo.loaded" class="sub" style="margin-top: 4px">
      在线快照：rev {{ mapping.snapshotInfo.rev }} · 对象 {{ mapping.snapshotInfo.objectCount }} · rootHash
      <code>{{ shortHash(mapping.snapshotInfo.rootHash) || '—' }}</code>
      <template v-if="mapping.verifiedAt"> · 上次校验 {{ mapping.verifiedAt }}</template>
    </p>

    <p v-if="!platform.projectId || !platform.lineId" class="notice">
      请先在「平台连接」选择项目与协作线，映射按上下文隔离保存。
    </p>

    <template v-else>
      <div class="row" style="flex-wrap: wrap; gap: 10px; align-items: flex-end; margin-top: 10px">
        <label style="min-width: 200px; flex: 1 1 220px">
          本地集合对象
          <select class="field" :value="''" @change="onPickLocalItem">
            <option value="">选择本地接口填充本地 ID</option>
            <option v-for="item in localOptions" :key="item.id" :value="item.id">
              {{ item.label }}
            </option>
          </select>
        </label>
        <label style="min-width: 170px; flex: 1 1 200px">
          本地 ID
          <input
            v-model="localInput"
            class="field mono"
            placeholder="req-..."
            @input="localLabel = ''"
          />
        </label>
        <label style="min-width: 220px; flex: 1 1 260px">
          在线对象（当前协作线最新快照）
          <select v-model="onlineInput" class="field" :disabled="loading || !onlineOptions.length">
            <option value="" disabled>
              {{ loading ? '读取快照中…' : onlineOptions.length ? '选择在线对象（含 ID/摘要）' : '暂无可选在线对象' }}
            </option>
            <option v-for="o in onlineOptions" :key="o.onlineId" :value="o.onlineId">
              {{ o.kind }} · {{ o.title }} · {{ o.onlineId }} · {{ shortHash(o.digest) }}
            </option>
          </select>
        </label>
        <button
          class="btn primary small"
          :disabled="!localInput.trim() || !isUuidV4(onlineInput)"
          @click="onBind"
        >
          <AppIcon name="plus" :size="14" />绑定映射
        </button>
        <button class="btn small" :disabled="loading" @click="loadSnapshot">
          <AppIcon name="refresh-cw" :size="14" />{{ loading ? '读取中…' : '刷新在线对象并校验' }}
        </button>
        <button
          class="btn small"
          :disabled="!mapping.snapshotInfo.loaded || loading"
          @click="onVerify"
        >
          重新校验映射
        </button>
      </div>
      <p v-if="localLabel" class="sub" style="margin-top: 4px">已选本地对象：{{ localLabel }}</p>
      <p v-if="loadError" class="notice">读取在线对象失败：{{ loadError }}</p>
      <p v-if="!canRead" class="notice">
        当前账号缺少 contract.read 权限，不能读取在线对象列表与校验映射；已有映射仍可查看、认领状态管理。
      </p>

      <STable
        v-if="sortedEntries.length"
        :heads="['本地 ID', '在线 UUID v4 / 摘要', '种类 / 标签', '状态', '受影响场景', '操作']"
      >
        <tr v-for="e in sortedEntries" :key="e.localId">
          <td class="mono">{{ e.localId }}</td>
          <td class="mono" style="word-break: break-all">
            {{ e.onlineId }}
            <div v-if="e.digest" class="mute">摘要 {{ shortHash(e.digest) }}</div>
          </td>
          <td>
            <span v-if="e.kind" class="tag">{{ e.kind }}</span>
            {{ e.label || '—' }}
          </td>
          <td>
            <span class="tag" :class="{ danger: e.status !== 'active' }">{{ statusLabel(e.status) }}</span>
            <div v-if="e.reason" class="mute" style="white-space: normal; max-width: 220px">
              {{ e.reason }}
            </div>
            <div v-if="e.verifiedAt" class="mute">校验于 {{ e.verifiedAt }}</div>
          </td>
          <td style="white-space: normal; max-width: 200px">{{ refsOf(e) }}</td>
          <td>
            <span class="row" style="gap: 8px; flex-wrap: wrap">
              <template v-if="e.status !== 'active'">
                <select
                  v-model="reselect[e.localId]"
                  class="field"
                  style="min-width: 180px; font-size: 12px"
                  :disabled="!onlineOptions.length"
                >
                  <option value="">{{ onlineOptions.length ? '选择新的在线对象' : '暂无在线对象' }}</option>
                  <option v-for="o in onlineOptions" :key="o.onlineId" :value="o.onlineId">
                    {{ o.kind }} · {{ o.title }} · {{ o.onlineId }}
                  </option>
                </select>
                <button
                  class="link"
                  :disabled="!isUuidV4(reselect[e.localId] ?? '')"
                  @click="onRebind(e)"
                >
                  重新绑定
                </button>
                <button
                  class="link"
                  :disabled="!mapping.snapshotInfo.loaded"
                  title="用当前快照重新校验对象类型/ID/摘要并认领"
                  @click="onClaim(e)"
                >
                  校验认领
                </button>
              </template>
              <button class="link" @click="onUnbind(e)">解除</button>
            </span>
          </td>
        </tr>
      </STable>
      <p v-else class="sub" style="margin-top: 8px">
        当前上下文尚无映射。选择本地对象与在线对象后点击「绑定映射」建立对应关系。
      </p>
      <p class="sub" style="margin-top: 8px">
        说明：不再提供“复制为新 ID 生成空映射”；如确需复制，请先在在线编辑中创建目标对象，再回来绑定新的本地 ID
        （绑定前会提示受影响的本地场景引用）。
      </p>
    </template>
  </div>
</template>

<style scoped>
.btn.small {
  padding: 3px 8px;
  font-size: 12px;
}
</style>
