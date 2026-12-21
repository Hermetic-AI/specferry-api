<script setup lang="ts">
import { ref, watchEffect } from 'vue'

const props = defineProps<{ body: string }>()
const preview = ref<HTMLElement>()
// 在惰性 template 中解析发布产物。只重建文本和表格等静态标签，不复用属性、链接或脚本。
const allowed = new Set('p pre code table thead tbody tr th td ol ul li h1 h2 h3 h4 h5 h6 strong em br blockquote'.split(' '))
function appendNodes(parent: HTMLElement, input: Node) {
  for (const child of input.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) parent.append(child.textContent ?? '')
    if (child instanceof Element) {
      const tag = child.localName
      if (tag === 'a') parent.append(child.textContent ?? '')
      if (!allowed.has(tag)) continue
      const clean = document.createElement(tag)
      appendNodes(clean, child)
      parent.append(clean)
    }
  }
}
watchEffect(() => {
  if (!preview.value) return
  const template = document.createElement('template')
  template.innerHTML = props.body
  preview.value.replaceChildren()
  appendNodes(preview.value, template.content)
})
</script>

<template>
  <div ref="preview" class="memberBody" />
</template>

<style scoped>
.memberBody {
  padding: 12px;
  max-height: 50vh;
  overflow: auto;
  overflow-wrap: anywhere;
}
.memberBody :deep(table) {
  border-collapse: collapse;
  width: 100%;
}
.memberBody :deep(:is(td, th)) {
  border: 1px solid var(--line);
  padding: 6px 10px;
  text-align: left;
}
.memberBody :deep(pre) {
  white-space: pre-wrap;
}
</style>
