<script setup lang="ts">
import { computed } from 'vue'
import type { AvatarStyle } from '@/api/types'

const props = defineProps<{ variant?: AvatarStyle; name?: string }>()
const initial = computed(() => Array.from(props.name?.trim() || '用')[0]?.toUpperCase())
</script>

<template>
  <!-- 原型 avatar 内联 SVG（.avatar 容器 + 40×40 人物） -->
  <span class="avatar" aria-hidden="true">
    <svg v-if="!variant || variant === 'portrait'" viewBox="0 0 40 40" width="100%">
      <rect width="40" height="40" fill="#f4c886" />
      <path fill="#243363" d="M2 43q2-12 12-13h12q10 1 12 13" />
      <path fill="#efa37c" d="M16 25v6q4 6 8 0v-6" />
      <path fill="#ffcc9f" d="M10 16q0-9 10-9t10 10v7q-10 16-20 0" />
      <path fill="#1c2544" d="M10 22Q2 9 13 7q6-7 14-1 9 0 3 15l-2-7q-7 3-15-2z" />
      <g stroke="#242f4a" stroke-width="1.5" fill="none">
        <circle cx="15" cy="20" r="3.4" />
        <circle cx="25" cy="20" r="3.4" />
        <path d="M18 20h4m-5 5q3 3 6 0" />
      </g>
    </svg>
    <svg v-else :data-avatar="variant" viewBox="0 0 40 40" width="100%">
      <text x="20" y="21" text-anchor="middle" dominant-baseline="central" fill="white"
        font-size="20" font-weight="600">{{ initial }}</text>
    </svg>
  </span>
</template>

<style scoped>
[data-avatar='blue'] { background: #365ed9; }
[data-avatar='teal'] { background: #087b72; }
[data-avatar='violet'] { background: #7352b8; }
[data-avatar='amber'] { background: #ad590e; }
[data-avatar='rose'] { background: #ba4066; }
</style>
