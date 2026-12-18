<script setup lang="ts">
/**
 * 批量编辑 / 无损变更确认弹窗：展示修改前后文本与变更行，确认后才应用。
 * 通过 ui.openModal 挂载，onConfirm 由打开方注入。
 */
import { useUi } from '@/stores/ui'

const props = defineProps<{
  title?: string
  before: string
  after: string
  changes: { line: string; kind: 'add' | 'remove' | 'change' }[]
  onConfirm: () => void
}>()

const ui = useUi()

function confirm(): void {
  ui.closeModal()
  props.onConfirm()
}
</script>

<template>
  <p class="sub">{{ props.title || '确认以下变化？' }}</p>
  <div class="row" style="gap: 10px; align-items: stretch">
    <div style="flex: 1; min-width: 0">
      <div class="subLabel">修改前</div>
      <pre class="editor mono" style="margin: 0; max-height: 160px; overflow: auto">{{ before }}</pre>
    </div>
    <div style="flex: 1; min-width: 0">
      <div class="subLabel">修改后</div>
      <pre class="editor mono" style="margin: 0; max-height: 160px; overflow: auto">{{ after }}</pre>
    </div>
  </div>
  <div v-if="changes.length" class="tablebox" style="max-height: 150px; overflow: auto; margin-top: 8px">
    <table>
      <tbody>
        <tr v-for="(c, i) in changes" :key="i">
          <th style="width: 64px">{{ c.kind === 'add' ? '新增' : c.kind === 'remove' ? '移除' : '变更' }}</th>
          <td class="mono">{{ c.line }}</td>
        </tr>
      </tbody>
    </table>
  </div>
  <div class="actions" style="justify-content: flex-end">
    <button type="button" class="btn" @click="ui.closeModal()">取消</button>
    <button type="button" class="btn primary" @click="confirm">确认应用</button>
  </div>
</template>
