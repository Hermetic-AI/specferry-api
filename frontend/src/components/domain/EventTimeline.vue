<script setup lang="ts">
/**
 * 流式事件时间线（原型 response() 的 .timeline 分支，L589-596）
 * 行结构：<code>到达时间</code><span class="badge">帧号</span><strong>事件</strong><span class="mono mute mid">orderId</span>
 */
defineProps<{
  /** 已到达的事件文本（按帧数切片后） */
  events: string[]
  /** 当前环境的示例订单号 */
  orderId: string
  /** 真实流的到达时间（HH:MM:SS.mmm）；演示路径缺省用固定假时刻 */
  times?: string[]
}>()
</script>

<template>
  <div class="timeline">
    <div v-for="(ev, i) in events" :key="i" class="event">
      <code>{{ times?.[i] ?? `14:26:0${i}.1${i}2` }}</code>
      <span class="badge">{{ `#00${i + 1}` }}</span>
      <strong>{{ ev }}</strong>
      <span class="mono mute mid">{{ orderId }}</span>
    </div>
  </div>
</template>
