<script setup lang="ts">
/**
 * 数据模型侧栏：模型清单 + 行内新建（原 ModelsView 顶部页签收编，≤1020px 时
 * 侧栏隐藏、ModelsView 保留 onlySmall 页签兜底）。
 * 选中态即 ModelsView 的页签下标（project.view 复用），点击切换当前模型。
 */
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useModels } from '@/stores/models'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'

const models = useModels()
const project = useProject()
const session = useSession()

/** 当前模型下标（与 ModelsView 的 activeIndex 同源：project.view） */
const activeIndex = computed(() => Math.max(0, Math.min(project.view, models.models.length - 1)))
const editable = computed(() => session.can('design'))

/* —— 行内新建模型 —— */
const adding = ref(false)
const newName = ref('')

function pick(i: number): void {
  project.view = i
}

function onAdd(): void {
  const idx = models.addModel(newName.value)
  if (idx >= 0) {
    project.view = idx
    newName.value = ''
    adding.value = false
  }
}
</script>

<template>
  <div class="projectTitle">
    <span><AppIcon name="braces" :size="20" /></span>
    <div>
      <h2>数据模型</h2>
      <div class="sub">星河科技 · {{ models.models.length }} 个模型</div>
    </div>
  </div>
  <div class="projectList">
    <button
      v-for="(m, i) in models.models"
      :key="m.name + ':' + i"
      class="projectLinkBtn"
      :class="{ chosen: activeIndex === i }"
      :title="m.name"
      @click="pick(i)"
    >
      <AppIcon name="braces" :size="16" /><span class="cut">{{ m.name }}</span>
      <template v-if="activeIndex === i">
        <span class="grow"></span><AppIcon name="chevron-right" :size="14" />
      </template>
    </button>
  </div>
  <template v-if="editable">
    <button v-if="!adding" type="button" class="newEntry sideNew" @click="adding = true">
      <AppIcon name="plus" :size="15" />新建模型
    </button>
    <div v-else class="row sideAdd">
      <input
        v-model="newName"
        class="field compactField"
        placeholder="模型名称"
        aria-label="新模型名称"
        @keyup.enter="onAdd"
      />
      <button type="button" class="icon" title="确认新增" aria-label="确认新增" @click="onAdd">
        <AppIcon name="check" :size="15" />
      </button>
      <button
        type="button"
        class="icon"
        title="取消"
        aria-label="取消新增"
        @click="adding = false"
      >
        <AppIcon name="x" :size="15" />
      </button>
    </div>
  </template>
</template>

<style scoped>
.sideNew {
  flex-shrink: 0;
  justify-content: center;
  height: 34px;
  font-weight: 500;
}
.sideAdd {
  flex-shrink: 0;
  gap: 4px;
}
.sideAdd input {
  flex: 1;
}
</style>
