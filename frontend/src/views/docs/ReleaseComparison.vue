<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { platformApi } from '@/api/platform'
import { releaseChanges } from '@/utils/releaseChanges'
import { useSiteVersion } from '@/composables/useSiteVersion'
import { usePlatform } from '@/stores/platform'

const platform = usePlatform()
const { release } = useSiteVersion()
const line = computed(() => platform.currentLine)
const different = computed(
  () =>
    release.value &&
    line.value &&
    (release.value.lineId !== line.value.lineId || release.value.rev !== line.value.rev),
)
const rows = ref<string[]>()
const error = ref(false)
const loading = ref(false)
let controller: AbortController | undefined
watch(
  [release, line, () => line.value?.rev],
  (_, __, cleanup) => {
    controller?.abort()
    rows.value = undefined
    loading.value = error.value = false
    cleanup(() => controller?.abort())
  },
  { immediate: true },
)

async function compare() {
  const a = release.value
  const b = line.value
  if (!a || !b || loading.value) return
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  error.value = false
  try {
    const [published, current] = await Promise.all(
      [a, b].map((item) => platformApi.snapshot(a.projectId, item.lineId, item.rev, signal)),
    )
    if (signal.aborted) return
    if (
      !published ||
      !current ||
      published.rev !== a.rev ||
      current.rev !== b.rev ||
      published.lineId !== a.lineId ||
      current.lineId !== b.lineId ||
      published.projectId !== a.projectId ||
      current.projectId !== a.projectId
    )
      throw Error()
    rows.value = releaseChanges(published, current)
  } catch {
    if (!signal.aborted) error.value = true
  } finally {
    if (!signal.aborted) loading.value = false
  }
}
</script>

<template>
  <section v-if="different && release && line" class="notice">
    成员站 r{{ release.rev }} → 协作线「{{ line.name }}」r{{ line.rev }}
    <span v-if="release.lineId !== line.lineId">（来自不同协作线）</span>
    <button
      type="button"
      class="link"
      :disabled="loading"
      @click="rows ? (rows = undefined) : compare()"
    >
      {{ loading ? '正在读取…' : rows ? '收起对比' : '对比版本' }}
    </button>
    <p v-if="error" role="alert">未能读取两个版本，请检查访问权限后重试。</p>
    <p v-if="rows && !rows.length">两个版本的对象内容一致。</p>
    <ul v-if="rows?.length">
      <li v-for="row in rows" :key="row">{{ row }}</li>
    </ul>
  </section>
</template>

<style scoped>
section {
  display: block;
  overflow-wrap: anywhere;
}
ul {
  max-height: 30vh;
  overflow: auto;
}
button {
  min-height: 32px;
}
</style>
