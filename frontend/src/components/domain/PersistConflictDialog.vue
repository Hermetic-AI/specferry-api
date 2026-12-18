<script setup lang="ts">
import { useApis } from '@/stores/apis'

defineProps<{
  conflicts: { id: string; name: string; local: string; remote: string }[]
  onChoose: (choice: 'local' | 'remote' | 'copy') => void
}>()
const apis = useApis()
</script>

<template>
  <p class="sub">以下 {{ conflicts.length }} 个接口有不同改动。其他接口的改动会自动合并。</p>
  <div class="differences">
    <section v-for="entry in conflicts" :key="entry.id">
      <strong>{{ entry.name }}</strong>
      <div>我的改动 · {{ entry.local }}</div>
      <div>已存版本的改动 · {{ entry.remote }}</div>
    </section>
  </div>
  <p v-if="apis.persistenceIssue === '写入失败'" role="alert" class="notice">
    保存失败，编辑内容仍在。请检查本机存储空间后重试。
  </p>
  <p class="sub">
    选择一方将用该版本覆盖冲突接口的全部字段，并保留该版本的删除操作。另存副本会保留已存版本，并复制我这边仍存在的接口。
  </p>
  <div class="actions">
    <button class="btn" @click="onChoose('local')">保留我的版本</button>
    <button class="btn" @click="onChoose('remote')">采用已存版本</button>
    <button class="btn primary" @click="onChoose('copy')">将我的改动另存副本</button>
  </div>
</template>

<style scoped>
.differences {
  overflow: auto;
  max-height: 36vh;
}
section {
  padding: 10px;
  background: var(--soft);
  line-height: 1.8;
  overflow-wrap: anywhere;
}
section + section {
  border-top: 1px solid var(--line);
}
.actions {
  justify-content: flex-end;
  flex-wrap: wrap;
}
.actions button {
  min-height: 40px;
}
</style>
