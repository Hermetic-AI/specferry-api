<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { SnapshotObject, SnapshotResponse } from '@/api/types'
import { platformErrorInfo, usePlatform, type PlatformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'

/**
 * 协作线快照只读展示（D6–D7）：
 * 从服务端读取指定 rev（留空为最新）的扁平 IR 对象与摘要，用于核对在线数据。
 * 只读，不写入本地集合，也不开启在线编辑；切换项目/协作线/登出立即清空并丢弃迟到响应。
 */
interface SnapshotRow {
  key: string
  id: string
  kind: string
  title: string
  hint: string
  digest: string
  pretty: string
}

const platform = usePlatform()
const ui = useUi()

const canRead = computed(() => platform.isOnline && platform.can('contract.read'))
const line = computed(() => platform.currentLine)
const projectLabel = computed(
  () =>
    platform.currentProject?.displayName ??
    platform.currentProject?.slug ??
    platform.projectId ??
    '未选择项目',
)

const revInput = ref<string | number>('')
const loading = ref(false)
const snapshot = ref<SnapshotResponse | null>(null)
const error = ref<PlatformErrorInfo | null>(null)
const selectedKey = ref('')

let token = 0
let controller: AbortController | null = null

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

function shortHash(v: string): string {
  return v.length > 12 ? v.slice(0, 12) + '…' : v
}

function objectKind(item: SnapshotObject): string {
  return str(asRecord(item.object)?.['kind']) || 'unknown'
}

function buildRows(objects: SnapshotObject[]): SnapshotRow[] {
  return objects.map((item, index) => {
    const obj = asRecord(item.object) ?? {}
    const kind = objectKind(item)
    const id = str(obj['id'])
    const manual = asRecord(obj['manual'])
    const contract = asRecord(obj['contract'])
    const name = str(obj['name'])
    const method = str(contract?.['method'])
    const path = str(contract?.['path'])
    let title = ''
    let hint = ''
    if (kind === 'operation') {
      title = str(manual?.['summary']) || [method, path].filter(Boolean).join(' ') || id
      hint = [method, path].filter(Boolean).join(' ')
    } else if (kind === 'folder' || kind === 'schema') {
      title = name || id
      const schema = asRecord(obj['schema'])
      hint = kind === 'schema' ? str(schema?.['type']) || 'schema' : '目录'
    } else if (kind === 'settings') {
      title = str(obj['title']) || '文档设置'
      const version = str(obj['version'])
      const openapi = str(obj['openapiVersion'])
      hint = [version && `v${version}`, openapi && `OpenAPI ${openapi}`].filter(Boolean).join(' · ')
    } else {
      title = str(manual?.['summary']) || name || str(obj['title']) || id
    }
    let pretty = ''
    try {
      pretty = JSON.stringify(item.object, null, 2)
    } catch {
      pretty = '(无法序列化对象)'
    }
    return {
      key: id || `#${index}`,
      id: id || '—',
      kind,
      title: title || id || '—',
      hint,
      digest: str(item.digest),
      pretty,
    }
  })
}

const rows = computed<SnapshotRow[]>(() =>
  snapshot.value ? buildRows(snapshot.value.objects) : [],
)

const kindSummary = computed(() => {
  const counts = new Map<string, number>()
  for (const r of rows.value) counts.set(r.kind, (counts.get(r.kind) ?? 0) + 1)
  return [...counts.entries()].map(([k, n]) => `${k} × ${n}`).join(' · ')
})

const selectedRow = computed<SnapshotRow | null>(
  () => rows.value.find((r) => r.key === selectedKey.value) ?? null,
)

function resetView(): void {
  token++
  controller?.abort()
  controller = null
  loading.value = false
  snapshot.value = null
  error.value = null
  selectedKey.value = ''
}

function invalidRev(message: string): PlatformErrorInfo {
  return {
    code: 'INVALID_REV',
    message,
    traceId: '',
    status: 0,
    at: new Date().toISOString(),
    detail: message,
    timeout: false,
    network: false,
    aborted: false,
  }
}

async function loadSnapshot(): Promise<void> {
  if (!canRead.value) return
  const pid = platform.projectId
  const lid = platform.lineId
  if (!pid || !lid) {
    error.value = invalidRev('请先在「平台连接」选择项目与协作线')
    return
  }
  const raw = String(revInput.value ?? '').trim()
  let rev: number | undefined
  if (raw !== '') {
    const n = Number(raw)
    if (!Number.isInteger(n) || n < 0) {
      snapshot.value = null
      selectedKey.value = ''
      error.value = invalidRev('rev 必须是非负整数；留空表示读取最新版本')
      return
    }
    rev = n
  }
  const my = ++token
  controller?.abort()
  const ctrl = new AbortController()
  controller = ctrl
  loading.value = true
  error.value = null
  snapshot.value = null
  selectedKey.value = ''
  try {
    const res = await platformApi.snapshot(pid, lid, rev, ctrl.signal)
    if (my !== token || ctrl.signal.aborted) return
    // 丢弃上下文已切换的迟到结果，避免项目/协作线串数据
    if (platform.projectId !== pid || platform.lineId !== lid) return
    if (res.projectId !== pid || res.lineId !== lid) {
      error.value = invalidRev('服务端返回的快照上下文与当前项目/协作线不一致，已忽略')
      return
    }
    snapshot.value = res
  } catch (err) {
    if (my !== token || (isApiError(err) && err.aborted)) return
    snapshot.value = null
    error.value = platformErrorInfo(err)
  } finally {
    if (my === token) loading.value = false
  }
}

function toggleRow(key: string): void {
  selectedKey.value = selectedKey.value === key ? '' : key
}

function copySelected(): void {
  const r = selectedRow.value
  if (!r) return
  void navigator.clipboard
    .writeText(r.pretty)
    .then(() => ui.toast('已复制对象 JSON：' + r.id))
    .catch(() => ui.toast('复制失败，请手动选择文本'))
}

watch(
  () => [platform.isOnline, platform.projectId, platform.lineId] as const,
  ([online, pid, lid]) => {
    revInput.value = ''
    resetView()
    if (online && pid && lid && platform.can('contract.read')) void loadSnapshot()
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
      <h3>协作线快照（只读）</h3>
      <span class="tag">只读 · 不修改在线数据</span>
    </div>
    <p class="sub" style="margin-top: 6px">
      从服务端读取指定版本（留空为最新）的扁平 IR 对象与摘要，仅用于核对在线数据；不会写入本地集合，也不开启在线编辑。
    </p>

    <p v-if="!canRead" class="notice">
      当前账号缺少 contract.read 权限，不能读取协作线快照。
    </p>

    <template v-else>
      <div class="row" style="flex-wrap: wrap; gap: 10px; align-items: flex-end; margin-top: 10px">
        <label style="min-width: 180px">
          版本 rev（留空 = 最新）
          <input
            v-model="revInput"
            class="field"
            type="number"
            min="0"
            step="1"
            :placeholder="`最新（r${line?.rev ?? 0}）`"
            :disabled="loading"
            @keyup.enter="loadSnapshot"
          />
        </label>
        <button
          class="btn primary small"
          :disabled="loading || !platform.projectId || !platform.lineId"
          @click="loadSnapshot"
        >
          <AppIcon name="refresh-cw" :size="14" />{{ loading ? '读取中…' : '读取快照' }}
        </button>
        <span class="sub" style="align-self: center">
          当前上下文：{{ projectLabel }} / {{ line ? `${line.name} · r${line.rev}` : '未选择协作线' }}
        </span>
      </div>

      <PlatformErrorBox :info="error" />

      <template v-if="snapshot">
        <p class="sub" style="margin: 10px 0 4px">
          快照 rev <b>{{ snapshot.rev }}</b> · 对象 <b>{{ snapshot.objects.length }}</b> 个
          <template v-if="kindSummary"> · {{ kindSummary }}</template>
          <br />
          rootHash <code>{{ snapshot.rootHash }}</code>
        </p>

        <STable v-if="rows.length" :heads="['类型', '名称 / 摘要', '对象 ID', '摘要 digest', '操作']">
          <tr v-for="r in rows" :key="r.key">
            <td><span class="tag">{{ r.kind }}</span></td>
            <td>
              <div>{{ r.title }}</div>
              <div v-if="r.hint" class="mute">{{ r.hint }}</div>
            </td>
            <td class="mono">{{ r.id }}</td>
            <td class="mono" :title="r.digest">{{ shortHash(r.digest) }}</td>
            <td>
              <button class="link" @click="toggleRow(r.key)">
                {{ selectedKey === r.key ? '收起 JSON' : '查看 JSON' }}
              </button>
            </td>
          </tr>
        </STable>
        <p v-else class="notice">该版本快照为空（尚无对象）。</p>

        <div v-if="selectedRow" class="snapDetail">
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <strong>对象 JSON · {{ selectedRow.kind }} · <code>{{ selectedRow.id }}</code></strong>
            <button class="btn small" @click="copySelected">
              <AppIcon name="copy" :size="14" />复制 JSON
            </button>
          </div>
          <pre class="snapJson mono">{{ selectedRow.pretty }}</pre>
        </div>
      </template>

      <p v-else-if="!loading && !error" class="sub" style="margin-top: 10px">尚未读取快照。</p>
    </template>
  </div>
</template>

<style scoped>
.snapDetail {
  margin-top: 12px;
  padding: 10px;
  border: 1px solid var(--line, #e5e7eb);
  border-radius: 8px;
}
.snapJson {
  margin: 8px 0 0;
  padding: 10px;
  max-height: 320px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 12px;
  line-height: 1.5;
  background: var(--bg-soft, rgba(127, 127, 127, 0.08));
  border-radius: 6px;
}
</style>
