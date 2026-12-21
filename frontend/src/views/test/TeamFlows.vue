<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { usePlatform } from '@/stores/platform'
import { useDataSource } from '@/stores/dataSource'
import { useActiveScenarios, normalizeScenario } from '@/stores/scenarios'
import { nextOrderKey, uuidV4 } from '@/utils/onlineEdit'
import { onlineActions, writing } from '@/composables/onlineActions'
import { issue, normalizeBindings } from '@/utils/flow'

const props = defineProps<{ invalid?: boolean }>()
const ds = useDataSource(),
  platform = usePlatform(),
  store = useActiveScenarios()
const shared = computed(() =>
  ds.onlineObjects.value.filter((o) => o.kind === 'scenario' && o.raw.flowVersion === 1),
)
const selected = ref(''),
  draft = computed(() => shared.value.find((o) => o.id === selected.value))
const problem = computed(() => props.invalid || issue(store.active?.steps ?? []))
function load() {
  const sc = normalizeScenario(draft.value?.raw)
  if (!sc || !sc.steps.length) return
  const local = store.addScenario(sc.name)
  store.updateScenario(local.id, {
    intervalMs: sc.intervalMs,
    stopOnError: sc.stopOnError,
    allowWrite: false,
    concurrency: 1,
  })
  local.direction = sc.direction
  local.steps = sc.steps
  store.pickScenario(local.id)
}
const editing = ref(false),
  shareName = ref('')
watch(
  () => store.active?.id,
  () => {
    editing.value = false
  },
)
function startSharing() {
  editing.value = true
  shareName.value = store.active?.name ?? ''
}
async function share() {
  const sc = store.active
  if (!sc || problem.value || !sc.steps.length) return
  const name = shareName.value.trim()
  if (!name) return
  const current = shared.value.find((o) => o.name === name)
  if (current && !window.confirm('团队已有同名场景，确认用本机步骤更新「' + name + '」？')) return
  const id = current?.id ?? uuidV4()
  const object = {
    ...(current?.raw ?? {
      id,
      irVersion: 1,
      kind: 'scenario',
      orderKey: nextOrderKey(),
      parentId: null,
    }),
    flowVersion: 1,
    name,
    intervalMs: sc.intervalMs,
    stopOnError: sc.stopOnError,
    direction: sc.direction,
    steps: sc.steps.map((s) => ({
      id: s.id,
      apiId: s.apiId,
      position: s.position,
      script: s.script,
      enabled: s.enabled !== false,
      bindings: normalizeBindings(s.bindings),
    })),
  }
  if (
    await onlineActions().submit(
      [{ op: 'upsert', object, ifDigest: current?.digest }],
      '团队场景已保存',
    )
  ) {
    selected.value = id
    editing.value = false
  }
}
</script>
<template>
  <div v-if="ds.mode.value === 'online'" class="row team">
    <select class="field" v-model="selected" aria-label="团队场景">
      <option value="">团队场景（{{ shared.length }}）</option>
      <option v-for="s in shared" :key="s.id" :value="s.id">{{ s.name }}</option>
    </select>
    <button class="btn" :disabled="!draft || writing" @click="load">导入为本机副本</button>
    <button
      v-if="platform.can('contract.write') && platform.can('test.write')"
      class="btn"
      :disabled="!!problem || !store.active?.steps.length || writing"
      @click="startSharing"
    >
      保存到团队
    </button>
    <form v-if="editing" @submit.prevent="share" class="row team">
      <input v-model="shareName" class="field" aria-label="团队场景名称" maxlength="100" />
      <button class="btn primary" :disabled="writing || !!problem || !shareName.trim()">
        确认共享
      </button>
      <button type="button" class="btn" @click="editing = false">取消</button>
      <small>共享步骤名称、布局、条件和映射。请勿在名称、条件值或模板中填写敏感信息。</small>
    </form>
  </div>
</template>
<style scoped>
.team {
  flex-wrap: wrap;
  margin: 12px 0;
}
.field {
  max-width: 210px;
}
</style>
