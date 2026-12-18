<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { renderDescription } from '@/utils/docMarkdown'
import type { PublicDoc } from '@/utils/apiDocumentation'

const props = defineProps<{ doc: PublicDoc }>()
const collapsed = ref(new Set<string>())
watch(
  () => props.doc,
  () => collapsed.value.clear(),
)
function toggle(id: string) {
  if (!collapsed.value.delete(id)) collapsed.value.add(id)
}
const sections = computed(() =>
  props.doc.sections.map((section, index) => {
    let hiddenBelow = Infinity
    const rows = section.fields.flatMap((field, i) => {
      if (field.depth > hiddenBelow) return []
      const id = index + '-' + i
      const parent = (section.fields[i + 1]?.depth ?? 0) > field.depth
      const expanded = !collapsed.value.has(id)
      hiddenBelow = expanded ? Infinity : field.depth
      return [{ id, i, field, parent, expanded }]
    })
    return { ...section, rows }
  }),
)
</script>

<template>
  <article class="docReader">
    <slot name="heading">
      <h1>{{ doc.name }}</h1>
      <div class="endpoint">
        <span class="method" :class="doc.method">{{ doc.method }}</span>
        <code>{{ doc.path }}</code>
      </div>
    </slot>
    <slot name="description">
      <div v-if="doc.description" class="docProse" v-html="renderDescription(doc.description)" />
    </slot>
    <section v-for="(section, index) in sections" :key="index">
      <h2>
        {{ section.title }} <span v-if="section.fields.length">{{ section.fields.length }}</span>
      </h2>
      <p v-if="section.description" class="summary">{{ section.description }}</p>
      <div v-if="section.fields.length" class="fields">
        <table :aria-label="section.title">
          <thead>
            <tr>
              <th style="width: 28%">字段名</th>
              <th style="width: 16%">类型</th>
              <th style="width: 10%">必填</th>
              <th>说明</th>
              <th style="width: 17%">示例</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="{ id, i, field, parent, expanded } in section.rows" :key="id">
              <td>
                <div
                  class="key"
                  :style="{ paddingInlineStart: Math.min(field.depth, 6) * 14 + 'px' }"
                >
                  <button
                    v-if="parent"
                    type="button"
                    :aria-label="(expanded ? '收起' : '展开') + field.name"
                    :aria-expanded="expanded"
                    @click="toggle(id)"
                  >
                    <svg width="12" height="12" viewBox="0 0 12 12">
                      <path
                        d="M4 2.5 7.5 6 4 9.5"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.5"
                      />
                    </svg>
                  </button>
                  <span v-else-if="field.depth" class="branch" aria-hidden="true"></span>
                  <code>{{ field.name }}</code>
                </div>
              </td>
              <td>
                <code class="type">{{ field.type }}</code>
              </td>
              <td :class="field.required ? 'must' : 'optional'">
                {{ field.required ? '是' : '否' }}
              </td>
              <td>
                <slot name="field" :section-index="index" :field-index="i" :field="field">{{
                  field.description || '—'
                }}</slot>
              </td>
              <td>
                <code class="example">{{ field.example ?? '—' }}</code>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else-if="!section.description" class="summary">未定义字段</p>
    </section>
    <p v-if="!sections.length && !$slots.heading" class="summary">暂未定义请求参数或响应字段。</p>
  </article>
</template>

<style scoped>
.docReader {
  color: var(--text);
  font-size: 13px;
  line-height: 1.65;
  overflow-wrap: anywhere;
  min-width: 0;
}
h1 {
  font-size: 21px;
  letter-spacing: 0;
  margin: 0 0 12px;
}
.endpoint {
  display: flex;
  margin: 0;
  align-items: baseline;
  gap: 12px;
  background: var(--soft);
  border: 1px solid var(--line);
  padding: 8px 12px;
  border-radius: 7px;
}
.method {
  font-size: 12px;
  font-weight: 700;
}
code {
  font: 13px/1.5 var(--mono);
  color: var(--ink);
  white-space: pre-wrap;
}
.description,
.summary {
  white-space: pre-wrap;
}
.description {
  margin-top: 12px;
  font-size: 14px;
}
section {
  margin-top: 22px;
}
h2 {
  font-size: 15px;
  margin-bottom: 8px;
}
h2 span {
  font-size: 12px;
  font-weight: 500;
  color: var(--muted);
  margin-left: 5px;
}
.summary {
  color: var(--muted);
  margin: 6px 0 9px;
}
.fields {
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 7px;
}
table {
  table-layout: fixed;
  width: 100%;
  min-width: 545px;
  border-collapse: collapse;
  font-size: 13px;
}
th,
td {
  padding: 7px 12px;
  text-align: left;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.6;
  height: auto;
}
th {
  background: var(--soft);
  color: var(--muted);
  font-size: 12px;
  font-weight: 500;
}
td {
  border-top: 1px solid var(--line);
}
tbody tr:hover {
  background: var(--soft);
}
.key {
  display: flex;
  align-items: center;
  gap: 4px;
}
.key button {
  width: 17px;
  height: 21px;
  flex-shrink: 0;
  color: var(--muted);
}
.key button:hover {
  color: var(--accent);
}
.key button[aria-expanded='true'] svg {
  transform: rotate(90deg);
}
.branch {
  width: 10px;
  height: 10px;
  flex-shrink: 0;
  border: solid var(--edge);
  border-width: 0 0 1px 1px;
  margin: 0 3px 6px 4px;
}
.type {
  color: var(--string);
  font-size: 12px;
}
.must {
  color: var(--red);
}
.optional,
.example {
  color: var(--muted);
}
</style>

<style>
.docProse {line-height:1.75;overflow-wrap:anywhere;overflow:auto;margin:14px 0;color:var(--text)}
.docProse img {display:block;max-width:100%;max-height:560px;margin:10px 0;border-radius:6px}
.docProse :is(ul,ol) {padding-left:24px;list-style:revert}
.docProse :is(h1,h2,h3,p,pre) {margin:8px 0}
.docProse a {color:var(--accent);text-decoration:underline}
.docProse pre {padding:12px;background:var(--soft);overflow:auto}
</style>
