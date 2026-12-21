<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { platformApi } from '@/api/platform'
import type { ExportPreview, ExportSelection } from '@/api/types'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import { usePlatform, type PlatformErrorInfo } from '@/stores/platform'
import OpenApiChoices from './OpenApiChoices.vue'

const platform = usePlatform()
const format = ref<'json' | 'yaml'>('json')
const busy = ref(false)
const preview = ref<ExportPreview>()
const selected = ref<Record<string, string>>({})
const error = ref<PlatformErrorInfo | null>(null)
const downloaded = ref('')
const canRead = computed(() => platform.isOnline && platform.can('contract.read'))
const reviewed = computed<ExportSelection | undefined>(() => {
  const plan = preview.value
  if (
    !plan ||
    plan.conflicts.length !== Object.keys(selected.value).length ||
    plan.losses.some((l) => l.severity === 'blocked')
  )
    return undefined
  return { expectedRev: plan.rev, keep: Object.values(selected.value) }
})

let epoch = 0
function clear() {
  epoch++
  busy.value = false
  preview.value = undefined
  selected.value = {}
  error.value = null
  downloaded.value = ''
}
watch(
  [() => platform.user?.userId, () => platform.projectId, () => platform.lineId, canRead],
  clear,
  {
    flush: 'sync',
  },
)
onBeforeUnmount(clear)

async function run(action: 'check' | 'select' | 'download') {
  const { projectId, lineId } = platform
  if (!canRead.value || !projectId || !lineId || busy.value) return
  if (action === 'check') clear()
  const current = ++epoch
  const release = platform.beginPending()
  busy.value = true
  downloaded.value = ''
  error.value = null
  try {
    if (action === 'download') {
      if (!reviewed.value) return
      const file = await platformApi.exportOpenApi(projectId, lineId, format.value, reviewed.value)
      if (current !== epoch) return
      const url = URL.createObjectURL(new Blob([file.body], { type: file.contentType }))
      const link = document.createElement('a')
      link.href = url
      link.download = file.filename
      document.body.appendChild(link)
      link.click()
      link.remove()
      setTimeout(() => URL.revokeObjectURL(url), 1000)
      downloaded.value = file.filename
    } else {
      const choice =
        action === 'select' && preview.value
          ? { expectedRev: preview.value.rev, keep: Object.values(selected.value) }
          : undefined
      const result = await platformApi.previewExport(projectId, lineId, choice)
      if (current === epoch) preview.value = result
    }
  } catch (err) {
    if (current !== epoch) return
    preview.value = undefined
    selected.value = {}
    error.value = platform.remindError(err)
  } finally {
    if (current === epoch) busy.value = false
    release()
  }
}

function choose(value: Record<string, string>) {
  selected.value = value
  if (Object.keys(value).length === preview.value?.conflicts.length) void run('select')
}
</script>

<template>
  <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: flex-end">
    <label style="margin: 0">
      导出格式
      <select v-model="format" class="field" :disabled="busy" @change="downloaded = ''">
        <option value="json">OpenAPI 3 · JSON</option>
        <option value="yaml">OpenAPI 3 · YAML</option>
      </select>
    </label>
    <button class="btn" :disabled="!canRead || busy || !platform.lineId" @click="run('check')">
      {{ preview ? '重新检查' : '检查冲突与损失' }}
    </button>
  </div>
  <p v-if="!canRead" class="notice">当前账号没有导出该项目文档的权限。</p>
  <p v-if="busy" role="status">正在核对版本与所选接口…</p>
  <PlatformErrorBox :info="error" />
  <p v-if="error?.code === 'EXPECTED_REV_MISMATCH'" class="sub">
    当前分支已有新版本，未下载旧文件。请重新检查冲突与损失。
  </p>
  <template v-if="preview">
    <p class="sub">
      {{ platform.currentProject?.displayName ?? platform.projectId }} /
      {{ platform.currentLine?.name ?? platform.lineId }} · 第 {{ preview.rev }} 版
    </p>
    <OpenApiChoices
      :model-value="selected"
      :conflicts="preview.conflicts"
      :disabled="busy"
      @update:model-value="choose"
    />
    <div v-if="preview.losses.length" class="notice" style="overflow-wrap: anywhere" role="status">
      <strong>损失清单 · {{ preview.losses.length }} 项</strong>
      <p v-for="(loss, i) in preview.losses" :key="i">
        {{ loss.severity === 'blocked' ? '待解决 · ' : '' }}{{ loss.fallback }}
        <code>{{ loss.objectId }} {{ loss.pointer }}</code>
      </p>
    </div>
    <p v-else class="sub">未发现冲突或转换损失。</p>
    <button class="btn primary" :disabled="busy || !reviewed" @click="run('download')">
      下载文档
    </button>
    <p v-if="downloaded" class="notice ok">已下载 {{ downloaded }} · 第 {{ preview.rev }} 版</p>
  </template>
</template>
