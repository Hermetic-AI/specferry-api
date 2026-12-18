<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useSync } from '@/stores/sync'
import { useUi } from '@/stores/ui'
import {
  conflictReasonLabel,
  formatFlowValue,
  shortDigest,
  type MergeConflict,
} from '@/utils/merge3'

/**
 * 同步冲突解决弹窗（真实三方合并冲突）：
 * 逐项展示 BASE / 本地 / 远端 差异，支持逐项选择「保留本地 / 采用远端 / 手动编辑」与批量选择；
 * 手动编辑按 JSON 解析，保留未知字段由 merge3 的深度合并与对象级覆盖保证。
 * 确认前校验全部冲突已解决且手动值为合法 JSON，随后回写 sync store 并重算合并结果与待上传变更。
 */
const sync = useSync()
const ui = useUi()

const manualText = reactive<Record<string, string>>({})
const errors = ref<string[]>([])

function conflictTitle(objectId: string): string {
  const sources = [sync.merged, sync.ours, sync.base?.objects, sync.theirs]
  for (const map of sources) {
    const obj = map?.[objectId]
    if (!obj) continue
    const kind = typeof obj.kind === 'string' ? obj.kind : 'object'
    const contract = obj.contract
    const manual = obj.manual
    let detail = ''
    if (contract && typeof contract === 'object' && !Array.isArray(contract)) {
      const c = contract as Record<string, unknown>
      if (typeof c.method === 'string' && typeof c.path === 'string') detail = `${c.method} ${c.path}`
    }
    if (!detail && manual && typeof manual === 'object' && !Array.isArray(manual)) {
      const m = manual as Record<string, unknown>
      if (typeof m.summary === 'string') detail = m.summary
    }
    if (!detail && typeof obj.name === 'string') detail = obj.name
    return `${kind}${detail ? ' · ' + detail : ''}`
  }
  return objectId
}

function choiceOf(conflict: MergeConflict): '' | 'kept_local' | 'kept_remote' | 'manual' {
  return sync.resolutions[conflict.key]?.resolution ?? ''
}

function defaultManualValue(conflict: MergeConflict): unknown {
  if (conflict.localValue !== undefined) return conflict.localValue
  if (conflict.remoteValue !== undefined) return conflict.remoteValue
  if (conflict.baseValue !== undefined) return conflict.baseValue
  return null
}

function manualTextFor(conflict: MergeConflict): string {
  const existing = manualText[conflict.key]
  if (existing !== undefined) return existing
  const draft = sync.resolutions[conflict.key]
  const value =
    draft?.resolution === 'manual' && draft.manualValue !== undefined
      ? draft.manualValue
      : defaultManualValue(conflict)
  return JSON.stringify(value, null, 2)
}

function onManualInput(conflict: MergeConflict, event: Event): void {
  const target = event.target as HTMLTextAreaElement | null
  if (target) manualText[conflict.key] = target.value
  if (choiceOf(conflict) === 'manual') {
    setChoice(conflict, 'manual')
  }
}

function parseManual(conflict: MergeConflict): { ok: true; value: unknown } | { ok: false; error: string } {
  const text = manualTextFor(conflict).trim()
  if (!text) return { ok: false, error: '手动值不能为空（如需删除请选择保留本地/采用远端）' }
  try {
    return { ok: true, value: JSON.parse(text) as unknown }
  } catch (err) {
    return {
      ok: false,
      error: `JSON 解析失败：${err instanceof Error ? err.message : String(err)}`,
    }
  }
}

function setChoice(conflict: MergeConflict, choice: '' | 'kept_local' | 'kept_remote' | 'manual'): void {
  errors.value = []
  if (!choice) {
    sync.setConflictResolution(conflict.key, null)
    return
  }
  if (choice === 'manual') {
    const parsed = parseManual(conflict)
    sync.setConflictResolution(conflict.key, {
      resolution: 'manual',
      manualValue: parsed.ok ? parsed.value : undefined,
    })
    if (!parsed.ok) errors.value = [`${conflictTitle(conflict.objectId)}：${parsed.error}`]
    return
  }
  sync.setConflictResolution(conflict.key, { resolution: choice })
}

function setAll(choice: 'kept_local' | 'kept_remote'): void {
  errors.value = []
  sync.setAllConflictResolutions(choice)
}

function onConfirm(): void {
  const nextErrors: string[] = []
  for (const conflict of sync.conflicts) {
    const choice = choiceOf(conflict)
    if (!choice) {
      nextErrors.push(`未解决冲突：${conflictTitle(conflict.objectId)}${conflict.pointer ? ' @ ' + conflict.pointer : '（整个对象）'}`)
      continue
    }
    if (choice === 'manual') {
      const parsed = parseManual(conflict)
      if (!parsed.ok) {
        nextErrors.push(`${conflictTitle(conflict.objectId)}${conflict.pointer ? ' @ ' + conflict.pointer : ''}：${parsed.error}`)
        continue
      }
      sync.setConflictResolution(conflict.key, { resolution: 'manual', manualValue: parsed.value })
    }
  }
  if (nextErrors.length) {
    errors.value = nextErrors
    return
  }
  const result = sync.confirmConflictResolutions()
  if (!result.ok) {
    errors.value = result.errors
    return
  }
  errors.value = []
  ui.closeModal()
  ui.toast(`已解决 ${sync.conflicts.length} 项冲突，可点击「应用并完成同步」`)
}
</script>

<template>
  <div class="conflict-modal">
    <div class="spread">
      <div>
        <strong>同步冲突（{{ sync.conflicts.length }} 项）</strong>
        <div class="sub">
          已解决 {{ sync.resolvedConflictCount }} / {{ sync.conflicts.length }}
          <template v-if="sync.unresolvedCount > 0"> · 仍有 {{ sync.unresolvedCount }} 项待选择</template>
        </div>
      </div>
      <div class="row">
        <button class="btn" type="button" @click="setAll('kept_local')">全部保留本地</button>
        <button class="btn" type="button" @click="setAll('kept_remote')">全部采用远端</button>
      </div>
    </div>

    <div v-if="!sync.conflicts.length" class="notice">当前没有待解决的冲突。</div>

    <div v-if="errors.length" class="notice" role="alert">
      <div v-for="(e, i) in errors" :key="i">{{ e }}</div>
    </div>

    <div v-for="c in sync.conflicts" :key="c.key" class="panel conflict-card">
      <div class="spread">
        <div>
          <strong>{{ conflictTitle(c.objectId) }}</strong>
          <div class="sub mono">{{ c.objectId }}</div>
        </div>
        <div class="row">
          <span class="badge">{{ conflictReasonLabel(c.reason) }}</span>
          <code>{{ c.pointer || '（整个对象）' }}</code>
        </div>
      </div>

      <div class="conflict-grid">
        <div>
          <div class="sub">基线 BASE · {{ shortDigest(c.baseDigest) }}</div>
          <pre class="conflict-value">{{ formatFlowValue(c.baseValue) }}</pre>
        </div>
        <div>
          <div class="sub">本地 OURS · {{ shortDigest(c.localDigest) }}</div>
          <pre class="conflict-value">{{ formatFlowValue(c.localValue) }}</pre>
        </div>
        <div>
          <div class="sub">远端 THEIRS · {{ shortDigest(c.remoteDigest) }}</div>
          <pre class="conflict-value">{{ formatFlowValue(c.remoteValue) }}</pre>
        </div>
      </div>

      <div class="row conflict-choices" role="radiogroup" :aria-label="`冲突处置 ${c.objectId}`">
        <label>
          <input
            type="radio"
            :name="`conflict-${c.key}`"
            :checked="choiceOf(c) === 'kept_local'"
            @change="setChoice(c, 'kept_local')"
          />
          保留本地
        </label>
        <label>
          <input
            type="radio"
            :name="`conflict-${c.key}`"
            :checked="choiceOf(c) === 'kept_remote'"
            @change="setChoice(c, 'kept_remote')"
          />
          采用远端
        </label>
        <label>
          <input
            type="radio"
            :name="`conflict-${c.key}`"
            :checked="choiceOf(c) === 'manual'"
            @change="setChoice(c, 'manual')"
          />
          手动编辑（JSON）
        </label>
        <button
          v-if="choiceOf(c)"
          type="button"
          class="link"
          @click="setChoice(c, '')"
        >
          清除选择
        </button>
      </div>

      <div v-if="choiceOf(c) === 'manual'" class="manual-box">
        <div class="sub">
          编辑该{{ c.pointer ? '字段' : '整个对象' }}的 JSON 值（保留未知字段；对象级必须是 JSON 对象）
        </div>
        <textarea
          class="field mono"
          rows="6"
          :value="manualTextFor(c)"
          :aria-label="`手动编辑 ${c.objectId} ${c.pointer || ''}`"
          @input="onManualInput(c, $event)"
        ></textarea>
      </div>
    </div>

    <div class="actions">
      <button class="btn" type="button" @click="ui.closeModal()">取消（保留待解决状态）</button>
      <button class="btn primary" type="button" @click="onConfirm">
        确认冲突解决（{{ sync.unresolvedCount }} 项未解决）
      </button>
    </div>
  </div>
</template>

<style scoped>
.conflict-modal {
  display: flex;
  flex-direction: column;
  gap: 12px;
  max-height: 72vh;
  overflow: auto;
}
.conflict-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.conflict-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.conflict-value {
  margin: 4px 0 0;
  padding: 8px;
  max-height: 180px;
  overflow: auto;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--bg-subtle, rgba(127, 127, 127, 0.08));
  border-radius: 6px;
}
.conflict-choices {
  flex-wrap: wrap;
  gap: 12px;
}
.conflict-choices label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.manual-box {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.manual-box textarea {
  width: 100%;
  resize: vertical;
}
@media (max-width: 720px) {
  .conflict-grid {
    grid-template-columns: 1fr;
  }
}
</style>
