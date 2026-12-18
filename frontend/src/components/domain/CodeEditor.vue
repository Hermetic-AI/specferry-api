<script setup lang="ts">
/**
 * CodeMirror 6 代码编辑器（Bruno 风格）：支持 JSON / JavaScript / XML / HTML / Markdown / 纯文本。
 * v-model 绑定文本；只读态禁用编辑；随主题 CSS 变量自动适配深浅色。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { EditorState, Compartment, type Extension } from '@codemirror/state'
import {
  EditorView,
  keymap,
  lineNumbers,
  highlightActiveLine,
  highlightActiveLineGutter,
  drawSelection,
  dropCursor,
  rectangularSelection,
  crosshairCursor,
  placeholder as cmPlaceholder,
} from '@codemirror/view'
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands'
import {
  bracketMatching,
  indentOnInput,
  foldGutter,
  foldKeymap,
  syntaxHighlighting,
  defaultHighlightStyle,
  HighlightStyle,
} from '@codemirror/language'
import { tags } from '@lezer/highlight'
import { closeBrackets, closeBracketsKeymap, autocompletion, completionKeymap } from '@codemirror/autocomplete'
import { searchKeymap, highlightSelectionMatches } from '@codemirror/search'


export type EditorLang = 'json' | 'javascript' | 'xml' | 'html' | 'markdown' | 'text'

const props = withDefaults(
  defineProps<{
    modelValue: string
    language?: EditorLang
    readonly?: boolean
    placeholder?: string
    ariaLabel?: string
    minHeight?: number
  }>(),
  { language: 'text', readonly: false, placeholder: '', ariaLabel: '代码编辑器', minHeight: 120 },
)

const emit = defineEmits<{
  'update:modelValue': [value: string]
  blur: []
}>()

const host = ref<HTMLElement | null>(null)
let view: EditorView | null = null
const langComp = new Compartment()
const roComp = new Compartment()
const editComp = new Compartment()

/** F16：语言包按需加载（打开接口页 / 首次切换语言时仅加载当前语言 chunk） */
async function loadLangExt(lang: EditorLang): Promise<Extension> {
  switch (lang) {
    case 'json': {
      const { json } = await import('@codemirror/lang-json')
      return json()
    }
    case 'javascript': {
      const { javascript } = await import('@codemirror/lang-javascript')
      return javascript()
    }
    case 'xml': {
      const { xml } = await import('@codemirror/lang-xml')
      return xml()
    }
    case 'html': {
      const { html } = await import('@codemirror/lang-html')
      return html()
    }
    case 'markdown': {
      const { markdown } = await import('@codemirror/lang-markdown')
      return markdown()
    }
    default:
      return []
  }
}

let langToken = 0
async function applyLanguage(lang: EditorLang): Promise<void> {
  const token = ++langToken
  if (lang === 'text') {
    view?.dispatch({ effects: langComp.reconfigure([]) })
    return
  }
  let ext: Extension = []
  try {
    ext = await loadLangExt(lang)
  } catch {
    // 语言包加载失败（离线 / chunk 过期）时降级为纯文本，不阻塞编辑
    ext = []
  }
  if (token !== langToken || !view) return
  view.dispatch({ effects: langComp.reconfigure(ext) })
}

/** 高亮样式：使用全局主题变量，深浅色自动适配 */
const highlight = HighlightStyle.define([
  { tag: tags.keyword, color: 'var(--accent, #6366f1)' },
  { tag: [tags.string, tags.special(tags.string)], color: 'var(--green, #16a34a)' },
  { tag: [tags.number, tags.bool, tags.null], color: 'var(--orange, #d97706)' },
  { tag: [tags.propertyName, tags.attributeName], color: 'var(--blue, #2563eb)' },
  { tag: tags.comment, color: 'var(--mute, #94a3b8)', fontStyle: 'italic' },
  { tag: [tags.tagName, tags.typeName], color: 'var(--accent, #6366f1)' },
])

const theme = EditorView.theme({
  '&': {
    fontSize: '13px',
    backgroundColor: 'transparent',
    color: 'var(--text, inherit)',
  },
  '.cm-content': {
    fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
    caretColor: 'var(--accent, #6366f1)',
    padding: '8px 0',
  },
  '.cm-scroller': { overflow: 'auto', fontFamily: 'inherit' },
  '&.cm-focused': { outline: 'none' },
  '.cm-gutters': {
    backgroundColor: 'transparent',
    border: 'none',
    color: 'var(--mute, #94a3b8)',
    paddingRight: '4px',
  },
  '.cm-activeLine': { backgroundColor: 'var(--hover, rgba(127,127,127,0.08))' },
  '.cm-activeLineGutter': { backgroundColor: 'transparent' },
  '.cm-selectionBackground, &.cm-focused .cm-selectionBackground, ::selection': {
    backgroundColor: 'var(--sel, rgba(99,102,241,0.25))',
  },
  '.cm-placeholder': { color: 'var(--mute, #94a3b8)' },
})

function buildExt() {
  return [
    lineNumbers(),
    foldGutter(),
    highlightActiveLineGutter(),
    highlightActiveLine(),
    history(),
    drawSelection(),
    dropCursor(),
    EditorState.allowMultipleSelections.of(true),
    indentOnInput(),
    bracketMatching(),
    closeBrackets(),
    autocompletion(),
    rectangularSelection(),
    crosshairCursor(),
    highlightSelectionMatches(),
    syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
    syntaxHighlighting(highlight),
    keymap.of([
      ...closeBracketsKeymap,
      ...defaultKeymap,
      ...searchKeymap,
      ...historyKeymap,
      ...foldKeymap,
      ...completionKeymap,
      indentWithTab,
    ]),
    theme,
    langComp.of([]),
    roComp.of(EditorState.readOnly.of(props.readonly)),
    editComp.of(EditorView.editable.of(!props.readonly)),
    EditorView.updateListener.of((u) => {
      if (u.docChanged) emit('update:modelValue', u.state.doc.toString())
      if (u.focusChanged && !u.view.hasFocus) emit('blur')
    }),
    props.placeholder ? cmPlaceholder(props.placeholder) : [],
    EditorView.contentAttributes.of({ 'aria-label': props.ariaLabel, spellcheck: 'false' }),
  ]
}

onMounted(() => {
  if (!host.value) return
  view = new EditorView({
    parent: host.value,
    state: EditorState.create({ doc: props.modelValue, extensions: buildExt() }),
  })
  void applyLanguage(props.language)
})

watch(
  () => props.modelValue,
  (v) => {
    if (!view) return
    const cur = view.state.doc.toString()
    if (v !== cur) {
      view.dispatch({ changes: { from: 0, to: cur.length, insert: v ?? '' } })
    }
  },
)

watch(
  () => props.language,
  (lang) => {
    void applyLanguage(lang)
  },
)

watch(
  () => props.readonly,
  (ro) => {
    view?.dispatch({
      effects: [roComp.reconfigure(EditorState.readOnly.of(ro)), editComp.reconfigure(EditorView.editable.of(!ro))],
    })
  },
)

onBeforeUnmount(() => {
  view?.destroy()
  view = null
})
</script>

<template>
  <div
    ref="host"
    class="cmEditor"
    :style="{ minHeight: minHeight + 'px' }"
  ></div>
</template>

<style scoped>
.cmEditor {
  width: 100%;
  border: 1px solid var(--edge);
  border-radius: 8px;
  overflow: hidden;
  background: var(--bg);
}
.cmEditor :deep(.cm-editor) {
  min-height: inherit;
}
</style>
