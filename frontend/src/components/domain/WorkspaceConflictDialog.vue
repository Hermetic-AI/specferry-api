<script setup lang="ts">
/**
 * 工作区外部文件变更冲突弹窗（内置在 AppModal 中渲染）：
 * - 展示双侧变化文件与字段级差异摘要
 * - 提供 保留内存内容 / 采用磁盘版本 / 另存副本并采用磁盘 / 取消（保留冲突状态）
 */
import type { WorkspaceConflictState } from '@/stores/workspace'

const props = defineProps<{
  conflict: WorkspaceConflictState
}>()

const emit = defineEmits<{
  (e: 'keep-local'): void
  (e: 'adopt-disk'): void
  (e: 'save-copy'): void
  (e: 'cancel'): void
}>()
</script>

<template>
  <p class="sub">
    工作区文件在外部被修改，同时本地还有未保存的改动（{{ props.conflict.root }}）。
    自动保存已暂停，请选择处理方式，不会静默覆盖任一侧内容。
  </p>

  <div class="wsConflictGrid">
    <div>
      <h4>本地未写入文件</h4>
      <ul class="sub">
        <li v-for="f in props.conflict.localChangedFiles" :key="f"><code>{{ f }}</code></li>
        <li v-if="!props.conflict.localChangedFiles.length" class="mute">无</li>
      </ul>
    </div>
    <div>
      <h4>磁盘已变更文件</h4>
      <ul class="sub">
        <li v-for="f in props.conflict.diskChangedFiles" :key="f"><code>{{ f }}</code></li>
        <li v-if="!props.conflict.diskChangedFiles.length" class="mute">无</li>
      </ul>
    </div>
  </div>

  <div v-if="props.conflict.fileDiffs.length" class="tablebox" style="max-height: 180px; overflow: auto">
    <table>
      <thead>
        <tr>
          <th>文件</th>
          <th>差异字段（最多展示 30 条）</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="d in props.conflict.fileDiffs" :key="d.file">
          <td><code>{{ d.file }}</code></td>
          <td>{{ d.changed.length ? d.changed.join('、') : '内容不同' }}</td>
        </tr>
      </tbody>
    </table>
  </div>

  <div
    v-if="props.conflict.fieldDiffs.length"
    class="tablebox"
    style="max-height: 160px; overflow: auto; margin-top: 8px"
  >
    <table>
      <thead>
        <tr>
          <th>字段</th>
          <th>本地</th>
          <th>磁盘</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(d, i) in props.conflict.fieldDiffs" :key="i">
          <td><code>{{ d.file }} · {{ d.path }}</code></td>
          <td class="mono">{{ d.local }}</td>
          <td class="mono">{{ d.disk }}</td>
        </tr>
      </tbody>
    </table>
  </div>

  <div class="actions" style="justify-content: flex-end; flex-wrap: wrap; margin-top: 10px">
    <button type="button" class="btn" @click="emit('cancel')">稍后处理</button>
    <button type="button" class="btn" @click="emit('save-copy')">另存副本并采用磁盘</button>
    <button type="button" class="btn" @click="emit('adopt-disk')">采用磁盘版本</button>
    <button type="button" class="btn primary" @click="emit('keep-local')">保留内存并覆盖磁盘</button>
  </div>
</template>

<style scoped>
.wsConflictGrid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 10px;
  margin: 6px 0 10px;
}
.wsConflictGrid h4 {
  margin: 0 0 4px;
  font-size: 12px;
  color: var(--mute);
}
.wsConflictGrid ul {
  margin: 0;
  padding-left: 18px;
}
</style>
