<script setup lang="ts">
/**
 * 请求体 / 脚本 / 断言 / 消息等编辑器字段（原型 editor(k, v) 的组件化）
 * 取值走 store.editorValue（缺省给模板初值），写入走 store.updateEditor（run/design 权限语义）。
 * k：body / pre / post / assert / message / args:<tab>_<tool>
 * 使用 CodeMirror 6 编辑器，按字段类型自动选择语法高亮。
 */
import { computed } from 'vue'
import type { EditorLang } from '@/components/domain/CodeEditor.vue'
import CodeEditor from '@/components/domain/LazyCodeEditor.vue'
import { useEditorApis } from '@/composables/useOnlineWorkbench'

const props = defineProps<{
  k: string
  label?: string
  disabled?: boolean
  language?: EditorLang
  minHeight?: number
  placeholder?: string
}>()

const apis = useEditorApis()

const value = computed(() => apis.editorValue(props.k))

const lang = computed<EditorLang>(() => {
  if (props.language) return props.language
  const k = props.k
  if (k === 'body') {
    const t = apis.item().bodyType ?? 'json'
    if (t === 'json' || t === 'graphql') return 'json'
    if (t === 'xml') return 'xml'
    if (t === 'text') return 'text'
    return 'text'
  }
  if (k === 'pre' || k === 'post' || k === 'assert') return 'javascript'
  if (k === 'message') return apis.item().m === 'WS' ? 'json' : 'text'
  if (k.startsWith('args:')) return 'json'
  if (k === 'graphqlQuery') return 'text'
  if (k === 'graphqlVars') return 'json'
  return 'text'
})

function onInput(v: string): void {
  if (props.disabled) return
  apis.updateEditor(props.k, v)
}
</script>

<template>
  <CodeEditor
    :model-value="value"
    :language="lang"
    :readonly="disabled"
    :aria-label="label ?? '编辑内容'"
    :min-height="minHeight ?? 180"
    :placeholder="placeholder"
    @update:model-value="onInput"
  />
</template>
