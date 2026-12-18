<!--
  图标组件：引用 IconSprite.vue 中的 symbol（#i-xxx，lucide 风格线性图标）。
  尺寸经 CSS 变量 --sz 控制（见 base.less 的 .ic 规则，默认 16px）。
  用法：<AppIcon name="plus" :size="16" />，name 对应精灵 symbol id 去掉 i- 前缀。
-->
<template>
  <svg class="ic" :style="{ '--sz': size + 'px' }" aria-hidden="true">
    <use :href="'#i-' + name" />
  </svg>
</template>

<script setup lang="ts">
// 契约：name = 精灵 symbol id 去掉 i- 前缀（如 'i-chevron-down' -> 'chevron-down'）
withDefaults(defineProps<{ name: string; size?: number }>(), { size: 16 })
</script>
