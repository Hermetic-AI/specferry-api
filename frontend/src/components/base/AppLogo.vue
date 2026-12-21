<script setup lang="ts">
import { brand } from '@/brand'
import { computed } from 'vue'

// lockup：优先用「标志 + 文字」组合标（登录页）；tone='dark'：底色恒为深色（活动栏），始终用浅色版本。
const props = withDefaults(defineProps<{ lockup?: boolean; tone?: 'auto' | 'dark' }>(), {
  lockup: false,
  tone: 'auto',
})
// 未提供浅色版本时只渲染一张；否则浅色 / 深色主题各一张，由样式切换显示
const sources = computed<string[]>(() => {
  const [onLight, onDark = onLight] = (props.lockup && brand.lockup
    ? [brand.lockup, brand.lockupLight]
    : [brand.logo, brand.logoLight]) as [string, string | undefined]
  if (!onLight) return []
  return props.tone === 'dark' || onLight === onDark ? [onDark] : [onLight, onDark]
})
</script>

<template>
  <img
    v-for="(src, i) in sources"
    :key="i"
    :src="src"
    alt=""
    class="customLogo"
    :class="[lockup && 'lockup', sources.length > 1 && (i ? 'darkOnly' : 'lightOnly')]"
  />
  <!-- 原型 logo 内联 SVG（39×39） -->
  <svg v-if="!sources.length" width="39" height="39" viewBox="0 0 40 40" aria-hidden="true">
    <path fill="var(--logo-sail, #91baff)" d="M21 2 4 26l17-5z" />
    <path fill="#4b75ff" d="M24 8v14l12 4z" />
    <path fill="var(--logo-hull, #ffffff)" d="m3 30 19-5 15 4-6 6H10z" />
    <path fill="#7392ff" d="m22 25 15 4-6 6h-9z" />
  </svg>
</template>

<style scoped>
.customLogo {
  width: 1.6em;
  height: 1.6em;
  flex-shrink: 0;
  object-fit: contain;
}
#rail .customLogo {
  width: 39px;
  height: 39px;
}
.customLogo.lockup {
  width: auto;
  height: 1.45em;
}
.darkOnly {
  display: none;
}
/* :global 须包住整个选择器，否则只会保留括号内的部分 */
:global(body.dark .customLogo.lightOnly) {
  display: none;
}
:global(body.dark .customLogo.darkOnly) {
  display: inline;
}
</style>
