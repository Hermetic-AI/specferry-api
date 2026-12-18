<script setup lang="ts">
/**
 * 批量编辑弹层（原型 case batch/dobatch：每行一组，等号分隔名称与值）
 * 提交回调由 store.promptBatch 注入，解析逻辑在 store.batchApply。
 */
import { ref } from 'vue'
import { useUi } from '@/stores/ui'

const props = defineProps<{
  /** 当前批量编辑的行类型（仅作标题提示） */
  mode: 'params' | 'headers'
  initialText?: string
  onSubmit: (text: string) => void
}>()

const ui = useUi()
const text = ref(props.initialText ?? '')

function submit(): void {
  props.onSubmit(text.value)
}
</script>

<template>
  <p class="sub">每行一组，使用等号分隔名称和值。</p>
  <textarea v-model="text" class="editor" aria-label="批量编辑内容" spellcheck="false"></textarea>
  <div class="actions">
    <button type="button" class="btn" @click="ui.closeModal()">取消</button>
    <button type="button" class="btn primary" @click="submit()">应用</button>
  </div>
</template>
