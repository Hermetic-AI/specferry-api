<script setup lang="ts">
/**
 * 方法徽标（原型 method(m)：DELETE 显示为 DEL，着色走全局 .method.{M} 类）
 */
import type { HttpMethod } from '@/mocks/apis'

defineProps<{ m: HttpMethod }>()
</script>

<template>
  <span class="method" :class="m">{{ m === 'DELETE' ? 'DEL' : m }}</span>
</template>
