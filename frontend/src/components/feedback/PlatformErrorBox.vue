<script setup lang="ts">
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { PlatformErrorInfo } from '@/stores/platform'

/**
 * 平台接口错误展示：保留 code / message / traceId，供复制排查；
 * 超时与断网明确提示“结果未知 / 未切换本地模拟”，不把失败标成成功。
 */
const props = defineProps<{ info: PlatformErrorInfo | null }>()

const project = useProject()
const ui = useUi()

async function onCopy(): Promise<void> {
  if (!props.info) return
  const lines = [
    props.info.code,
    props.info.message,
    ...(props.info.errors ?? []).map((e) => `${e.field}: ${e.message}${e.code ? ` (${e.code})` : ''}`),
    props.info.traceId ? `traceId=${props.info.traceId}` : '',
    props.info.at,
  ].filter(Boolean)
  const text = lines.join(' · ')
  const ok = await project.copyText(text)
  ui.toast(ok ? '已复制错误信息与追踪号' : '复制失败，请手动选择文本')
}
</script>

<template>
  <div v-if="info" class="notice" role="alert">
    <div class="spread" style="gap: 8px; flex-wrap: wrap">
      <b>
        {{ info.code }}
        <template v-if="info.traceId"> · traceId {{ info.traceId }}</template>
      </b>
      <button type="button" class="link" title="复制错误信息与追踪号" @click="onCopy">
        <AppIcon name="copy" :size="14" />复制追踪号
      </button>
    </div>
    <div class="mute" style="margin-top: 4px; white-space: normal">{{ info.message }}</div>
    <div
      v-for="(e, i) in info.errors ?? []"
      :key="i"
      class="mute"
      style="margin-top: 4px; white-space: normal"
    >
      字段 <code>{{ e.field }}</code>：{{ e.message }}<template v-if="e.code">（{{ e.code }}）</template>
    </div>
    <div v-if="info.code === 'SESSION_EXPIRED'" class="mute" style="margin-top: 4px">
      会话已过期：在线读写已暂停，本地集合与按账号隔离的草稿仍保留；请重新登录后再操作（不会自动重发结果未知的请求）。
    </div>
    <div v-else-if="info.status === 401" class="mute" style="margin-top: 4px">
      未登录或登录已失效：请重新登录后再操作；不会自动重发结果未知的请求。
    </div>
    <div v-else-if="info.status === 403" class="mute" style="margin-top: 4px">
      权限不足或已被撤销：仅当前项目权限失效并会重新拉取，会话并未过期。
    </div>
    <div v-if="info.timeout" class="mute" style="margin-top: 4px">
      请求超时，结果未知：请先核对服务端状态，再决定是否以相同参数重试。
    </div>
    <div v-else-if="info.network" class="mute" style="margin-top: 4px">
      无法连接服务端：未将失败标记为成功，也不会自动切换到本地模拟。
    </div>
  </div>
</template>
