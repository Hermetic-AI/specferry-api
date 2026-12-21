<script setup lang="ts">
import type { OpenApiConflict } from '@/formats/openapiConflicts'

defineProps<{ conflicts: OpenApiConflict[]; disabled?: boolean }>()
const selected = defineModel<Record<string, string>>({ required: true })
</script>

<template>
  <section v-if="conflicts.length" class="conflicts" aria-label="OpenAPI 路径冲突">
    <strong>路径冲突 · {{ conflicts.length }} 组</strong>
    <p class="sub">同一方法和路径只能保留一个接口。未选中的接口不会写入文件，原定义不变。</p>
    <fieldset
      v-for="{ method, path, candidates } in conflicts"
      :key="method + ' ' + path"
      :disabled="disabled"
    >
      <legend>{{ method }} {{ path }} · 选择保留项</legend>
      <label v-for="candidate in candidates" :key="candidate.id">
        <input
          type="radio"
          :name="method + ' ' + path"
          :value="candidate.id"
          :checked="selected[method + ' ' + path] === candidate.id"
          @change="selected = { ...selected, [method + ' ' + path]: candidate.id }"
        />
        {{ candidate.name }}
        <code>{{ candidate.id }}</code>
      </label>
    </fieldset>
  </section>
</template>

<style scoped>
.conflicts {
  margin-block: 16px;
  overflow-wrap: anywhere;
}
fieldset {
  margin: 8px 0;
  border: 1px solid var(--line);
  border-radius: 8px;
  min-width: 0;
}
legend {
  padding-inline: 6px;
  font-weight: 600;
}
label {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px;
  flex-wrap: wrap;
  cursor: pointer;
}
label:has(:checked) {
  color: var(--accent);
  background: var(--light);
}
code {
  color: var(--muted);
  white-space: normal;
  font-size: 12px;
}
</style>
