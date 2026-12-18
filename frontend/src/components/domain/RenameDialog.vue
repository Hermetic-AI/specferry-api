<script setup lang="ts">
/**
 * 重命名弹层（原型 case rename 的 modal：field + primary 保存）
 * 通过 ui.openModal 挂载；提交回调由打开方（store.promptRename）注入。
 */
import { ref } from 'vue'
import { useUi } from '@/stores/ui'

const props = defineProps<{
  value?: string
  onSubmit: (v: string) => void
}>()

const ui = useUi()
const text = ref(props.value ?? '')

function submit(): void {
  props.onSubmit(text.value)
  ui.closeModal()
}
</script>

<template>
  <input
    v-model="text"
    class="field"
    aria-label="接口名称"
    placeholder="输入新的接口名称"
    @keydown.enter="submit"
  />
  <div class="actions">
    <button type="button" class="btn" @click="ui.closeModal()">取消</button>
    <button type="button" class="btn primary" @click="submit()">保存</button>
  </div>
</template>
