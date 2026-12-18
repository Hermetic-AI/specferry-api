<script setup lang="ts">
import { ref, shallowRef } from 'vue'
import type CodeEditor from './CodeEditor.vue'

defineOptions({ inheritAttrs: false })
defineProps<{ modelValue: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: string]; blur: [] }>()
const editor = shallowRef<typeof CodeEditor>()
const failed = ref(false)

async function load() {
  failed.value = false
  try {
    editor.value = (await import('./CodeEditor.vue')).default
  } catch {
    failed.value = true
  }
}
void load()
</script>

<template>
  <component
    :is="editor"
    v-if="editor"
    v-bind="$attrs"
    :model-value="modelValue"
    @update:model-value="emit('update:modelValue', $event)"
    @blur="emit('blur')"
  />
  <div v-else class="notice" role="status" :aria-busy="!failed">
    <template v-if="failed">
      编辑器加载失败
      <button type="button" class="link" @click="load">重试加载</button>
    </template>
    <template v-else>正在加载编辑器…</template>
  </div>
</template>
