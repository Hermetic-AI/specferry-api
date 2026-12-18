<script setup lang="ts">
import { useUi } from '@/stores/ui'

// #toast 语义：元素常驻，2400ms 后由 ui store 清空（同原型 toast()）
const ui = useUi()
</script>

<template>
  <div role="status" id="toast">{{ ui.message }}</div>
</template>
