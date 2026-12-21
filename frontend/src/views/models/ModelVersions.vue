<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { platformApi } from '@/api/platform'
import type { SnapshotObject } from '@/api/types'
import { usePlatform } from '@/stores/platform'
import type { OnlineObjectVM } from '@/stores/dataSource'
import AppIcon from '@/components/icons/AppIcon.vue'
const props = defineProps<{ model: OnlineObjectVM }>()
defineEmits<{ details: [] }>()
const platform = usePlatform()
const revision = ref(Math.max(0, props.model.rev - 1))
const result = shallowRef<{ rev: number; entry?: SnapshotObject }>()
const busy = ref(false)
const error = ref('')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

// 后端按协作线版本返回快照。按需读取指定版本，始终按稳定 ID 追踪改名后的模型。
async function lookup() {
  const rev = revision.value
  if (busy.value || !Number.isInteger(rev) || rev < 0 || rev >= props.model.rev) return
  busy.value = true
  error.value = ''
  result.value = undefined
  try {
    const snap = await platformApi.snapshot(
      platform.projectId,
      platform.lineId,
      rev,
      controller.signal,
    )
    result.value = {
      rev,
      entry: snap.objects.find((o) => o.object.id === props.model.id && o.object.kind === 'schema'),
    }
  } catch {
    if (!controller.signal.aborted) error.value = '未能读取该版本，请检查协作线版本号或稍后重试。'
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <div class="related">
    <h3>版本记录</h3>
    <div class="logline">
      <div class="bigcube"><AppIcon name="history" /></div>
      <div class="grow">
        <b>当前协作线 · 版本 {{ model.rev }}</b>
        <p class="mono">{{ model.digest }}</p>
      </div>
      <button class="wb-btn" @click="$emit('details')">查看版本详情</button>
    </div>
    <form v-if="model.rev > 0" @submit.prevent="lookup" class="wb-row">
      <label for="historyRev">历史版本</label>
      <input
        type="number"
        id="historyRev"
        v-model.number="revision"
        required
        min="0"
        :max="model.rev - 1"
        :disabled="busy"
      />
      <button class="wb-btn" :disabled="busy">{{ busy ? '读取中…' : '查看模型' }}</button>
    </form>
    <p v-else class="muted">当前协作线暂无更早版本。</p>
    <p v-if="error" class="danger" role="alert">{{ error }}</p>
    <div v-if="result" class="revision">
      <h3>版本 {{ result.rev }} · {{ result.entry?.object.name || '此版本尚无该模型' }}</h3>
      <template v-if="result.entry">
        <p class="muted">
          {{ result.entry.digest === model.digest ? '与当前版本一致' : '与当前版本不同' }}
        </p>
        <pre>{{ JSON.stringify(result.entry.object.schema, null, 2) }}</pre>
      </template>
    </div>
  </div>
</template>
<style scoped>
.logline {
  flex-wrap: wrap;
}
.logline .grow {
  min-width: min(185px, 100%);
}
p,
.revision h3 {
  overflow-wrap: anywhere;
}
form {
  margin: 18px 0;
  flex-wrap: wrap;
}
form input {
  width: 110px;
}
.revision,
.related > p {
  padding: 16px 0;
}
.revision p {
  margin: 8px 0 16px;
}
pre {
  background: var(--soft);
  padding: 16px;
  border-radius: 10px;
  overflow: auto;
  font-size: 13px;
  line-height: 1.7;
}
</style>
