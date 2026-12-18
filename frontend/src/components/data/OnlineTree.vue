<script setup lang="ts">
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useDataSource } from '@/stores/dataSource'

const emit = defineEmits<{ 'toggle-side': [] }>()
const { onlineObjects, selectedModel, onlineLoading, refreshOnline } = useDataSource()
const search = ref('')
const models = computed(() => onlineObjects.value.filter((o) => o.kind === 'schema'))
const active = computed(
  () => models.value.find((o) => o.id === selectedModel.value) ?? models.value[0],
)
const visible = computed(() =>
  models.value.filter((o) => o.name.toLowerCase().includes(search.value.trim().toLowerCase())),
)
</script>

<template>
  <div class="spread sideHead">
    <h2>数据模型</h2>
    <div class="row">
      <button class="icon" aria-label="刷新模型" :disabled="onlineLoading" @click="refreshOnline()">
        <AppIcon name="refresh-cw" :size="15" />
      </button>
      <button class="icon onlySmall" aria-label="关闭目录" @click="emit('toggle-side')">
        <AppIcon name="x" />
      </button>
    </div>
  </div>
  <label class="row search">
    <AppIcon name="search" :size="15" />
    <input id="filter" v-model="search" placeholder="搜索数据模型" />
  </label>
  <div id="tree">
    <button
      v-for="model in visible"
      :key="model.id"
      class="node"
      :class="{ active: active === model }"
      @click="selectedModel = model.id"
    >
      <AppIcon name="database" /><span class="cut">{{ model.name }}</span>
    </button>
    <div v-if="!visible.length" class="empty">
      {{ onlineLoading ? '加载中…' : search ? '没有匹配的模型' : '暂无数据模型' }}
    </div>
  </div>
</template>
