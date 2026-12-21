<script setup lang="ts">
import { useUi } from '@/stores/ui'
defineProps<{ count: number; action: string; scratch?: boolean }>()
const emit = defineEmits<{ choose: [choice: 'edit' | 'keep' | 'discard'] }>()
const ui = useUi()
</script>
<template>
  <p v-if="scratch">快捷请求还未写入集合。保留后标签会留在当前窗口，刷新或退出会丢失。</p>
  <p v-else>
    有 {{ count }} 份未保存的定义。保留后可在当前窗口回到原接口继续编辑，刷新或退出会丢失。
  </p>
  <div class="actions">
    <button class="btn" data-initial-focus @click="ui.closeModal()">取消</button>
    <button class="btn discard" @click="emit('choose', 'discard')">丢弃并{{ action }}</button>
    <button class="btn" @click="emit('choose', 'edit')">
      {{ scratch ? '返回保存请求' : '返回编辑并保存' }}
    </button>
    <button class="btn primary" @click="emit('choose', 'keep')">
      {{ scratch ? '保留标签并返回列表' : '保留草稿并' + action }}
    </button>
  </div>
</template>
<style scoped>
.actions {
  flex-wrap: wrap;
}
.discard {
  color: var(--red);
}
</style>
