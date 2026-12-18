<script setup lang="ts">
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'

/**
 * 删除环境确认弹窗（ui.openModal 挂载，目标下标由打开方注入）：
 * 确认后 project.removeEnv 移除环境并随防抖落盘更新本机持久化数据。
 */
const props = defineProps<{ index: number }>()

const project = useProject()
const ui = useUi()

function confirmRemove(): void {
  project.removeEnv(props.index)
  ui.closeModal()
}
</script>

<template>
  <div>
    <p class="sub">
      确定删除环境「{{ project.envs[index]?.name ?? '' }}」？
      该环境会从本机持久化数据中一并移除，操作无法撤销。
    </p>
    <div class="actions">
      <button type="button" class="btn" @click="ui.closeModal()">取消</button>
      <button type="button" class="btn primary" @click="confirmRemove">删除</button>
    </div>
  </div>
</template>
