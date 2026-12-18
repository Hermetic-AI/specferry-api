<script setup lang="ts">
/**
 * 新建接口目录弹窗（Apifox「新建 → 接口目录」）：
 * 选择一级分组 + 输入目录路径（支持 a/b 多级），提交走 apis.addFolder。
 */
import { computed, ref } from 'vue'
import { useApis } from '@/stores/apis'
import { useUi } from '@/stores/ui'
import { groups } from '@/mocks/apis'

const apis = useApis()
const ui = useUi()

const props = defineProps<{onlineFolders?:string[];initialGroup?:number;initialName?:string;onSubmit?:(name:string,index:number)=>void}>()
const g = ref(props.initialGroup ?? 0)
const path = ref(props.initialName ?? '')

const canSubmit = computed(() => path.value.trim().length > 0)

function submit(): void {
  const name = path.value.trim()
  if (!name) return
  if (props.onSubmit) return props.onSubmit(name,g.value)
  apis.addFolder(g.value, name)
  ui.closeModal()
}
</script>

<template>
  <div class="col" style="gap: 12px">
    <label>
      上级目录
      <select v-model.number="g" :disabled="!!initialName" class="field">
        <option v-for="(name, i) in onlineFolders ?? groups" :key="name" :value="i">{{ name }}</option>
      </select>
    </label>
    <label>
      目录名称
      <input
        v-model="path"
        class="field"
        :placeholder="onlineFolders?'如：订单管理':'如：订单 / 查询接口'" 
        autofocus
        @keydown.enter.prevent="submit"
      />
    </label>
    <p v-if="!onlineFolders" class="sub">目录是集合内接口的组织结构，可通过拖拽把接口移入目录。</p>
    <div class="actions" style="justify-content: flex-end">
      <button type="button" class="btn" @click="ui.closeModal()">取消</button>
      <button type="button" class="btn primary" :disabled="!canSubmit" @click="submit">
        {{ initialName?'保存':'创建目录' }}
      </button>
    </div>
  </div>
</template>
