<script setup lang="ts">
/**
 * 请求耗时分段条（原型 chart()，L519-525）
 * 数据由 store 的 timingSegments 计算，这里只负责渲染与"收起"事件。
 */
import AppIcon from '@/components/icons/AppIcon.vue'

defineProps<{
  /** 总耗时 ms */
  elapsed: number
  /** 分段：{ 名称, 配色, ms }（store.timingSegments；null = 浏览器不可观测） */
  segments: { name: string; color: string; ms: number | null }[]
}>()

const emit = defineEmits<{ collapse: [] }>()
</script>

<template>
  <aside class="timing">
    <div class="spread">
      <h3 class="row"><AppIcon name="activity" :size="16" />请求耗时</h3>
      <button
        type="button"
        class="icon"
        title="收起耗时分析"
        aria-label="收起耗时分析"
        @click="emit('collapse')"
      >
        <AppIcon name="x" :size="14" />
      </button>
    </div>
    <div class="total">{{ elapsed }} <small>ms</small></div>
    <div class="timebar">
      <div
        v-for="s in segments"
        :key="s.name"
        :title="`${s.name} ${s.ms ?? '—'}`"
        :style="{ flex: s.ms || 0, background: s.color }"
      ></div>
    </div>
    <div v-for="s in segments" :key="s.name" class="spread timepart">
      <span class="row"> <i class="dot" :style="{ background: s.color }"></i>{{ s.name }} </span>
      <b>{{ s.ms === null ? '—' : s.ms + ' ms' }}</b>
    </div>
  </aside>
</template>
