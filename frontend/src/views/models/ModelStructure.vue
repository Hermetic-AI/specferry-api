<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { onKeyStroke, useMediaQuery } from '@vueuse/core'
import AppIcon from '@/components/icons/AppIcon.vue'
import { highlightJson, previewTree, type PreviewField } from './modelPreview'
const props = defineProps<{ schema: unknown; library: Map<string, unknown>; schemaMode: boolean }>()
const preview = defineModel<boolean>('preview', { required: true })
const emit = defineEmits<{ copy: [text: string, kind: string] }>()
const narrow = useMediaQuery('(max-width:960px)')
const variant = ref(0),
  maximized = ref(false),
  hover = ref(''),
  marked = ref('')
const tree = computed(() => previewTree(props.schema, props.library, variant.value))
const fields = computed(() => tree.value.root.children)
function flatten(rows: PreviewField[], collapsed: string[] = []): PreviewField[] {
  return rows.flatMap((f) => [
    f,
    ...(collapsed.includes(f.uid) ? [] : flatten(f.children, collapsed)),
  ])
}
const expandable = computed(() => flatten(fields.value).filter((f) => f.children.length))
const closed = ref<string[]>([])
watch(
  () => props.schema,
  () => {
    closed.value = expandable.value
      .filter((f) => f.depth > 1 || f.type === 'array')
      .map((f) => f.uid)
    marked.value = ''
  },
  { immediate: true },
)
const fieldRows = computed(() => flatten(fields.value, closed.value))
const allClosed = computed(() => expandable.value.every((f) => closed.value.includes(f.uid)))
function collapseRows() {
  closed.value = allClosed.value ? [] : expandable.value.map((f) => f.uid)
}
function toggleField(field: PreviewField) {
  marked.value = marked.value === field.uid ? '' : field.uid
  if (!field.children.length) return
  const index = closed.value.indexOf(field.uid)
  if (index >= 0) closed.value.splice(index, 1)
  else closed.value.push(field.uid)
}
const codeText = computed(
  () => JSON.stringify(props.schemaMode ? props.schema : tree.value.root.value, null, 2) ?? 'null',
)
const lines = computed(() => highlightJson(codeText.value))
onKeyStroke('Escape', () => {
  if (maximized.value) maximized.value = false
  else if (narrow.value) preview.value = false
})
watch(
  () => props.schemaMode,
  () => (maximized.value = false),
)
</script>
<template>
  <div class="workarea" :class="{ solo: !preview || schemaMode }">
    <div class="fieldpane" v-if="!schemaMode">
      <p v-if="tree.truncated" class="muted">结构过大，完整内容请查看 JSON Schema。</p>
      <div class="wb-tablebox">
        <table>
          <thead>
            <tr>
              <th>
                <button @click="collapseRows()" :title="allClosed ? '全部展开' : '全部折叠'">
                  <AppIcon
                    :name="allClosed ? 'unfold-vertical' : 'fold-vertical'"
                    :size="15"
                  />字段名称
                </button>
              </th>
              <th>数据类型</th>
              <th>必填</th>
              <th>字段说明</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="f in fieldRows"
              tabindex="0"
              @keydown.enter.prevent="toggleField(f)"
              :key="f.uid"
              :class="{ marked: marked === f.uid }"
              @click="toggleField(f)"
              @mouseenter="hover = f.uid"
              @mouseleave="hover = ''"
            >
              <td>
                <div
                  class="fname"
                  :style="
                    f.depth > 2 ? { marginLeft: Math.min(3, f.depth - 2) * 10 + 'px' } : undefined
                  "
                  :class="{ child: f.depth > 1, last: f.last }"
                >
                  <AppIcon
                    v-if="f.children.length"
                    :name="closed.includes(f.uid) ? 'chevron-right' : 'chevron-down'"
                    :size="15"
                  /><i class="pad" v-else-if="f.depth === 1"></i> <span>{{ f.name }}</span>
                </div>
              </td>
              <td>
                <span class="wb-tag" :class="f.type">{{ f.type }}</span>
              </td>
              <td>
                <AppIcon v-if="f.req" class="yes" name="check" :size="17" /><span v-else class="no"
                  >—</span
                >
              </td>
              <td>{{ f.desc || '—' }}</td>
            </tr>
            <tr v-if="!fieldRows.length">
              <td colspan="4">暂无可展开字段，可在 JSON Schema 中查看完整定义。</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="infofoot spread">
        <span
          >{{ fields.length }} 个顶层字段<span class="noSmall">
            · {{ fields.filter((f) => f.req).length }} 个必填</span
          ></span
        ><button v-if="expandable.length" class="wb-ghost" @click="collapseRows">
          <AppIcon :name="allClosed ? 'unfold-vertical' : 'fold-vertical'" :size="14" />{{
            allClosed ? '展开全部' : '折叠全部'
          }}
        </button>
      </div>
    </div>
    <div
      class="wb-example"
      :class="{ max: maximized, schemaBox: schemaMode }"
      v-if="schemaMode || preview"
    >
      <div class="exampleTop spread">
        <div class="wb-row">
          <AppIcon :name="schemaMode ? 'code' : 'braces'" :size="17" class="blue" /><b>{{
            schemaMode ? 'JSON Schema' : '示例数据'
          }}</b>
        </div>
        <div class="wb-actions">
          <button
            class="wb-icon"
            title="切换示例"
            v-if="!schemaMode"
            @click="variant = variant ? 0 : 1"
          >
            <AppIcon name="refresh-cw" :size="15" /></button
          ><button class="wb-icon" title="复制" @click="emit('copy', codeText, 'JSON')">
            <AppIcon name="copy" :size="15" /></button
          ><button
            class="wb-icon"
            :title="maximized ? '退出全屏' : '放大'"
            @click="maximized = !maximized"
          >
            <AppIcon :name="maximized ? 'minimize-2' : 'maximize-2'" :size="15" /></button
          ><button
            class="wb-icon"
            title="关闭示例"
            v-if="narrow && !schemaMode"
            @click="() => { maximized = false; preview = false }"
          >
            <AppIcon name="x" />
          </button>
        </div>
      </div>
      <div class="lines">
        <div
          class="wb-line"
          v-for="(l, i) in lines"
          :key="i"
          :class="{ hilite: !schemaMode && l.uid && (hover || marked) === l.uid }"
        >
          <span class="idx">{{ i + 1 }}</span
          ><code
            ><span v-for="(part, j) in l.tokens" :key="j" :class="part.style">{{
              part.text
            }}</span></code
          >
        </div>
      </div>
    </div>
  </div>
</template>
