<script setup lang="ts">
/**
 * 发送按钮组（原型 urlrow 的 .send 部分，L323）
 * 文案随协议变化：MCP=调用 / WS=连接 / SSE=订阅 / 其余=发送；运行中变"停止"。
 * 发送走真实执行引擎（@/exec，执行位置由 UrlBar 右侧选择器决定）。
 * 右侧箭头为发送选项菜单（发送 / 复制 cURL / 复制完整 URL）。
 */
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import DropdownMenu from '@/components/domain/DropdownMenu.vue'
import { useEditorApis } from '@/composables/useOnlineWorkbench'
import { useSession } from '@/stores/session'
import { execModeSupport } from '@/exec'

const apis = useEditorApis()
const session = useSession()

/**
 * 按钮三态（A10）：运行中=停止；当前 WS 接口已建连=断开；其余=发送 / 连接 / 订阅 / 调用。
 */
const isWsConnected = computed(() => apis.wsOpen && apis.proto === 'WS')
/** D03：当前「执行位置 × 协议」支持表；模拟执行不支持的协议禁用发送并说明原因 */
const modeSupport = computed(() => execModeSupport(apis.execKind, apis.execMode))
const blocked = computed(() => !modeSupport.value.supported && apis.execKind !== 'webhook')
const label = computed(() => {
  if (apis.loading) return '停止'
  if (isWsConnected.value) return '断开连接'
  if (apis.sendBlocked) return '运行中'
  if (apis.execMode === 'sim') return '模拟发送'
  return (
    ({ MCP: '调用', WS: '连接', SSE: '订阅' } as Record<string, string>)[apis.item().m] || '发送'
  )
})
const title = computed(() =>
  blocked.value && !apis.loading && !isWsConnected.value
    ? `当前执行位置不可用：${modeSupport.value.reason ?? '请切换执行位置'}`
    : label.value,
)

/** 菜单项按权限过滤（原型 pop() 约定；curl/copyurl 无门槛） */
const sendItems = computed(() =>
  [
    session.permitted('send') && !apis.sendBlocked
      ? {
          key: 'send',
          label: blocked.value
            ? `发送（不可用：${modeSupport.value.reason ?? '切换执行位置'}）`
            : label.value + ' · Ctrl Enter',
        }
      : undefined,
    isWsConnected.value ? { key: 'disconnect', label: '断开连接' } : undefined,
    { key: 'curl', label: '复制 cURL' },
    { key: 'copyurl', label: '复制完整 URL' },
  ].filter((x): x is { key: string; label: string } => !!x),
)

function onSendMenu(k: string): void {
  if (k === 'send') apis.send()
  else if (k === 'disconnect') apis.disconnectWs()
  else if (k === 'curl') apis.copyCurl()
  else if (k === 'copyurl') apis.copyUrl()
}
</script>

<template>
  <div class="send">
    <button
      v-if="apis.canAct('send')"
      type="button"
      :title="title"
      :aria-label="label"
      :disabled="(blocked || apis.sendBlocked) && !apis.loading && !isWsConnected"
      @click="isWsConnected ? apis.disconnectWs() : apis.send()"
    >
      <AppIcon :name="apis.loading ? 'square' : isWsConnected ? 'x' : 'send'" :size="16" />{{
        label
      }}
    </button>
    <DropdownMenu v-if="apis.canAct('sendmenu')" :items="sendItems" @select="onSendMenu">
      <button type="button" class="desk" title="发送选项" aria-label="发送选项">
        <AppIcon name="chevron-down" :size="15" />
      </button>
    </DropdownMenu>
  </div>
</template>
