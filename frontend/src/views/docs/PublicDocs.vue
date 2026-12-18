<script setup lang="ts">
import { brand } from '@/brand'
import AppLogo from '@/components/base/AppLogo.vue'
import { computed, ref, onMounted, onBeforeUnmount } from 'vue'
import type { PublicDoc } from '@/utils/apiDocumentation'
import { apiUrl } from '@/api/http'
import DocReader from '@/components/domain/DocReader.vue'
const documents = ref<PublicDoc[]>([])
const title = ref('')
const error = ref('')
const term = ref('')
const selected = ref(0)
const reader = ref<HTMLElement>()
const results = computed(() =>
  documents.value
    .map((doc, i) => ({ doc, i }))
    .filter(({ doc }) =>
      [doc.name, doc.path, doc.method]
        .join(' ')
        .toLowerCase()
        .includes(term.value.trim().toLowerCase()),
    ),
)
let pending: AbortController | undefined
async function load() {
  pending?.abort()
  const ctrl = new AbortController()
  pending = ctrl
  documents.value = []
  error.value = ''
  title.value = ''
  term.value = ''
  selected.value = 0
  const token = location.hash.slice(1)
  if (!/^[\w-]{43}$/.test(token)) {
    error.value = '分享链接不完整，请向分享人索取完整链接。'
    return
  }
  try {
    const res = await fetch(apiUrl('/v1/public/doc-shares/' + token), {
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      signal: ctrl.signal,
    })
    if (!res.ok) {
      error.value = res.status === 404 ? '链接已失效或被撤销。' : '暂时无法加载文档，请稍后重试。'
      return
    }
    const data = await res.json()
    if (ctrl.signal.aborted) return
    if (!Array.isArray(data.documents) || !data.documents.length) throw Error()
    title.value = data.title
    document.title = title.value + ' · 只读接口文档'
    documents.value = data.documents
  } catch {
    if (!ctrl.signal.aborted) error.value = '暂时无法加载文档，请检查网络后重试。'
  }
}
onMounted(() => {
  window.addEventListener('hashchange', load)
  void load()
})
onBeforeUnmount(() => {
  pending?.abort()
  window.removeEventListener('hashchange', load)
})
</script>
<template>
  <div class="publicReader">
    <header>
      <AppLogo v-if="brand.logo" />
      <strong>{{ brand.name }}</strong><span class="cut">{{ title }}</span
      ><span class="tag">只读文档</span>
    </header>
    <div v-if="!documents.length" class="empty" role="status">{{ error || '正在打开文档…' }}</div>
    <div v-else class="layout">
      <aside>
        <input class="field" v-model="term" aria-label="搜索文档" placeholder="搜索接口或路径" />
        <p>接口目录 · {{ results.length }}</p>
        <button
          v-for="{ doc, i } in results"
          :key="i"
          :class="{ chosen: i === selected }"
          @click="
            () => {
              selected = i
              reader?.scrollTo(0, 0)
            }
          "
        >
          <b>{{ doc.method }}</b><span class="cut">{{ doc.name }}</span>
        </button>
      </aside>
      <main ref="reader"><DocReader :doc="documents[selected]!" /></main>
    </div>
  </div>
</template>
<style scoped>
.publicReader {
  height: 100dvh;
  display: flex;
  flex-direction: column;
  color: var(--text);
}
header {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 0 26px;
  height: 60px;
  flex-shrink: 0;
  border-bottom: 1px solid var(--line);
  font-weight: 600;
}
strong {
  color: var(--accent);
  font-size: 19px;
}
.tag {
  margin-left: auto;
  flex-shrink: 0;
}
.layout {
  display: grid;
  grid-template-columns: 285px minmax(0, 1fr);
  min-height: 0;
  flex: 1;
}
aside {
  padding: 22px 14px;
  overflow: auto;
  background: var(--soft);
  border-right: 1px solid var(--line);
}
p {
  margin: 20px 10px 10px;
  color: var(--muted);
  font-size: 12px;
}
button {
  display: flex;
  align-items: center;
  width: 100%;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 6px;
  text-align: left;
}
b {
  font-size: 11px;
  color: var(--accent);
  min-width: 40px;
}
.chosen,
button:hover {
  background: var(--light);
  color: var(--accent);
}
main {
  overflow: auto;
  padding: 30px clamp(18px, 4vw, 72px);
}
main article {
  max-width: 1180px;
  margin: auto;
}
@media (max-width: 740px) {
  .layout {
    grid-template-columns: 1fr;
    grid-template-rows: auto 1fr;
  }
  aside {
    max-height: 26vh;
    border-bottom: 1px solid var(--line);
    padding: 10px;
  }
  p {
    margin: 8px;
  }
  header {
    padding: 0 14px;
    gap: 12px;
  }
}
</style>
