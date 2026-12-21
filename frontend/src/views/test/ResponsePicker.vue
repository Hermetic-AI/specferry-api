<script setup lang="ts">
import { computed, ref } from 'vue'
import { parseJsonPath } from '@/vars/jsonpath'
import AppIcon from '@/components/icons/AppIcon.vue'
const props = defineProps<{ paths: string[]; selected: string }>()
const emit = defineEmits<{ choose: [path: string] }>()
const query = ref('')
const closed = ref(new Set<string>())
const entries = computed(() => {
  const out: { name: string; path: string; depth: number; folder: boolean }[] = []
  const seen = new Set<string>()
  for (const path of props.paths) {
    if (!path.toLowerCase().includes(query.value.trim().toLowerCase())) continue
    const parts = parseJsonPath(path)
    if (!parts?.length) continue
    for (const [i, part] of parts.entries()) {
      const folder = i < parts.length - 1
      const key = folder ? JSON.stringify(parts.slice(0, i + 1)) : path
      if (!seen.has(key)) {
        seen.add(key)
        out.push({
          name: typeof part === 'number' ? '[' + part + ']' : part,
          path: key,
          depth: i,
          folder,
        })
      }
      if (folder && closed.value.has(key) && !query.value) break
    }
  }
  return out
})
function toggle(key: string) {
  if (closed.value.has(key)) closed.value.delete(key)
  else closed.value.add(key)
}
</script>
<template>
  <details class="picker">
    <summary>选择响应字段 · {{ paths.length }}</summary>
    <input
      v-if="paths.length > 6"
      v-model="query"
      placeholder="搜索响应字段"
      aria-label="搜索响应字段"
    />
    <div class="paths">
      <button
        v-for="item in entries"
        :key="item.path"
        :class="{ chosen: item.path === selected }"
        :style="{ paddingLeft: 8 + item.depth * 13 + 'px' }"
        :title="item.folder ? item.name : item.path"
        :draggable="!item.folder"
        @dragstart="$event.dataTransfer?.setData('text/flow-path', item.path)"
        @click="item.folder ? toggle(item.path) : emit('choose', item.path)"
      >
        <AppIcon
          :name="
            item.folder
              ? closed.has(item.path) && !query
                ? 'chevron-right'
                : 'chevron-down'
              : 'grip'
          "
          :size="12"
        />
        <span class="trunc">{{ item.name }}</span>
      </button>
      <p v-if="!entries.length">没有匹配的字段</p>
    </div>
  </details>
</template>
<style scoped>
.picker {
  margin-top: 8px;
}
summary {
  font-size: 12px;
  color: var(--accent);
  cursor: pointer;
  padding: 4px 0;
}
.paths {
  max-height: 165px;
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--bg);
  margin-top: 5px;
  padding-block: 4px;
}
.paths button {
  display: flex;
  width: 100%;
  gap: 6px;
  justify-content: flex-start;
  padding: 4px;
  font: 12px/18px var(--mono);
  color: var(--text);
}
.paths button[draggable='true'] {
  cursor: grab;
}
.paths button:hover,
.paths button.chosen {
  background: var(--soft);
  color: var(--accent);
}
</style>
