<script setup lang="ts">
import { computed } from 'vue'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import { pickExample } from '@/utils/examples'
import type { ResponseExample } from '@/mocks/apis'

/**
 * Markdown 导出弹窗（原型 action "md" 的弹窗化）：
 * 展示当前接口的 Markdown 源文件，支持复制与下载 api.md。
 */
const apis = useApis()
const project = useProject()
const ui = useUi()

const text = computed(() => project.markdown())

/** 示例元数据（另一智能体正在补充 source/statusCode/capturedAt/isDefault；缺失时回退现有字段） */
type DocExample = ResponseExample & {
  source?: 'real' | 'simulated'
  statusCode?: number
  capturedAt?: string
  isDefault?: boolean
}

/** 示例统一标签："示例名 · 状态码 · 来源"；与 DocsView 保持一致，元数据缺失时回退"示例 · 200"形态 */
function exampleLabel(ex: DocExample): string {
  const status = ex.statusCode ?? ex.status
  const parts = [ex.name || '示例', `${status}${ex.statusText ? ' ' + ex.statusText : ''}`]
  if (ex.source === 'simulated') parts.push('模拟生成')
  else if (ex.source === 'real') parts.push('真实捕获')
  return parts.join(' · ')
}

const defaultExampleLabel = computed(() => {
  const ex = pickExample(apis.item())
  return ex ? exampleLabel(ex) : ''
})

async function onCopy(): Promise<void> {
  const ok = await project.copyText(text.value)
  if (!ok) ui.toast('复制失败，请手动选择文本复制')
}

function onDownload(): void {
  project.downloadFile('api.md', text.value)
}
</script>

<template>
  <div>
    <p class="sub">当前接口的说明、参数与返回示例，可直接复制或下载为 Markdown 文件。</p>
    <p v-if="defaultExampleLabel" class="sub">默认返回示例：{{ defaultExampleLabel }}</p>
    <textarea class="editor" readonly rows="14" :value="text"></textarea>
    <div class="actions">
      <button class="btn" @click="onCopy"><AppIcon name="copy" :size="15" />复制</button>
      <button class="btn primary" @click="onDownload">
        <AppIcon name="download" :size="15" />下载 api.md
      </button>
    </div>
  </div>
</template>
