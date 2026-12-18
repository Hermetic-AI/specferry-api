<script setup lang="ts">
import { computed } from 'vue'
import { useSession } from '@/stores/session'

const session = useSession()

// 原型 keys 弹窗：按当前角色条件列出快捷键
const rows = computed<string[][]>(() => [
  ['快速跳转', 'Ctrl K'],
  ['搜索接口', '/'],
  ...(session.can('run') ? [['进入调试 / 发送', 'Ctrl Enter']] : []),
  ...(session.can('design') ? [['调试页保存草稿', 'Ctrl S']] : []),
  ...(session.can('export') ? [['阅读页下载 Markdown', 'Ctrl S']] : []),
  ['关闭窗口', 'Esc'],
])
</script>

<template>
  <div class="tablebox">
    <table>
      <thead>
        <tr>
          <th>操作</th>
          <th>按键</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="[op, key] in rows" :key="op">
          <td>{{ op }}</td>
          <td>{{ key }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
