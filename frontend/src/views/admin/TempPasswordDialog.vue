<script setup lang="ts">
/**
 * 临时密码「只显示一次」弹窗：新建账号与重置密码共用。
 * 关闭后无法再次查看；密码不落日志、不进本地存储。
 */
import { ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'

const props = defineProps<{
  password: string
  username?: string
  title?: string
}>()

const ui = useUi()
const project = useProject()
const copied = ref(false)

async function copy(): Promise<void> {
  const ok = await project.copyText(props.password)
  copied.value = ok
  ui.toast(ok ? '已复制到剪贴板' : '复制失败，请手动选择复制')
}

function done(): void {
  ui.closeModal()
}
</script>
<template>
  <div>
    <p v-if="username" class="sub">{{ username }} 的临时密码。</p>
    <div class="pwbox">
      <code data-testid="temp-password">{{ password }}</code>
      <button class="btn small" type="button" @click="copy">
        <AppIcon name="copy" :size="13" />{{ copied ? '已复制' : '复制' }}
      </button>
    </div>
    <div class="warnBox">
      <AppIcon name="alert" :size="15" />
      <span>关闭后无法再次查看。请通过安全渠道交给对方；该账号下次登录后必须先修改密码。</span>
    </div>
    <div class="actions">
      <button class="btn primary" type="button" @click="done">{{ title || '我已保存' }}</button>
    </div>
  </div>
</template>
<style scoped lang="less">
.pwbox {
  display: flex;
  align-items: center;
  gap: 10px;
  border: 1px dashed var(--line);
  border-radius: 9px;
  padding: 12px 14px;
  background: var(--soft, var(--hover));
  margin: 6px 0 12px;
}
.pwbox code {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 18px;
  color: var(--ink);
  letter-spacing: 0.6px;
  flex: 1;
  overflow-wrap: anywhere;
}
.warnBox {
  display: flex;
  gap: 9px;
  padding: 10px 12px;
  border-radius: 8px;
  background: #b26a0512;
  color: #7a4a04;
  font-size: 13px;
  line-height: 1.55;
}
.warnBox svg {
  color: #b66309;
  margin-top: 2px;
  flex: none;
}
.actions {
  display: flex;
  justify-content: flex-end;
}
</style>
