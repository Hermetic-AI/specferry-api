<script setup lang="ts">
/**
 * 通用二次确认弹窗（删除接口等危险操作）：展示影响范围，确认后关闭并执行回调。
 */
import { useUi } from '@/stores/ui'

const props = defineProps<{
  message: string
  details?: string[]
  confirmText?: string
  cancelText?: string
  danger?: boolean
  onConfirm: () => void
}>()

const ui = useUi()

function confirm(): void {
  ui.closeModal()
  props.onConfirm()
}
</script>

<template>
  <p class="sub">{{ message }}</p>
  <ul v-if="details && details.length" class="sub" style="margin: 0 0 8px 18px; padding: 0">
    <li v-for="(d, i) in details" :key="i">{{ d }}</li>
  </ul>
  <div class="actions" style="justify-content: flex-end">
    <button type="button" class="btn" @click="ui.closeModal()">{{ cancelText || '取消' }}</button>
    <button type="button" class="btn" :class="{ primary: !danger, danger: danger }" @click="confirm">
      {{ confirmText || '确认' }}
    </button>
  </div>
</template>
