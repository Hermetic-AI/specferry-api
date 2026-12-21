<script setup lang="ts">
import { computed, ref } from 'vue'
import { useUi } from '@/stores/ui'
import OpenApiChoices from '@/views/formats/OpenApiChoices.vue'
import { planDocumentSpec, type Entry } from '@/utils/docBundle'

const props = defineProps<{ entries: Entry[]; confirm: (chosen: Entry[]) => void }>()
const keep = ref<Record<string, string>>({})
const plan = computed(() => planDocumentSpec(props.entries, keep.value))
const ui = useUi()
function accept() {
  if (plan.value.blocked) return
  ui.closeModal()
  props.confirm(plan.value.selected)
}
</script>
<template>
  <OpenApiChoices v-model="keep" :conflicts="plan.conflicts" />
  <p>损失清单 · 按文档字段重建结构，不保留模型组件名与组合约束。</p>
  <p v-for="reason in plan.skipped" :key="reason" class="sub">不导出 · {{ reason }}</p>
  <p v-for="reason in plan.errors" :key="reason" class="dangerText">{{ reason }}</p>
  <div class="actions">
    <button class="btn" @click="ui.closeModal()">取消</button>
    <button class="btn primary" :disabled="plan.blocked" @click="accept">确认导出</button>
  </div>
</template>
