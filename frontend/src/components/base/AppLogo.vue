<script setup lang="ts">
import { brand } from '@/brand'
</script>

<template>
  <img v-if="brand.logo" :src="brand.logo" alt="" width="39" height="39" class="customLogo" />
  <!-- 原型 logo 内联 SVG（39×39） -->
  <svg v-else width="39" height="39" viewBox="0 0 40 40" aria-hidden="true">
    <path fill="var(--logo-sail, #91baff)" d="M21 2 4 26l17-5z" />
    <path fill="#4b75ff" d="M24 8v14l12 4z" />
    <path fill="var(--logo-hull, #ffffff)" d="m3 30 19-5 15 4-6 6H10z" />
    <path fill="#7392ff" d="m22 25 15 4-6 6h-9z" />
  </svg>
</template>

<style scoped>
#top .customLogo, .publicReader .customLogo {
  width: 1.6em;
  height: 1.6em;
  flex-shrink: 0;
}
</style>
