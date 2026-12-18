<script setup lang="ts">
// 通用表格：对应原型 table() 辅助（.tablebox > table 结构 1:1）。
// 单元格含徽标 / 标签 / 按钮等富内容，因此行内容走默认插槽由各页面自绘。
withDefaults(defineProps<{ heads: string[]; cls?: string }>(), { cls: '' })
</script>

<template>
  <div class="tablebox">
    <table :class="cls">
      <thead>
        <tr>
          <th v-for="h in heads" :key="h">{{ h }}</th>
        </tr>
      </thead>
      <tbody>
        <slot />
      </tbody>
    </table>
  </div>
</template>
