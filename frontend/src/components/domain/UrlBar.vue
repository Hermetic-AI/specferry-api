<script setup lang="ts">
/**
 * 请求地址栏（原型 urlrow 的 .url 部分，L323）
 * 方法下拉 + {{var}} 高亮地址（contenteditable plaintext-only，聚焦期间不回写高亮以免光标跳动）+ 复制完整地址。
 * 特殊协议：点方法徽标转"编辑协议配置"（原型 case method）；stdio 传输地址只读并显示本机命令。
 */
import { computed, ref, watchEffect } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import DropdownMenu from '@/components/domain/DropdownMenu.vue'
import { useEditorApis } from '@/composables/useOnlineWorkbench'
import { useSession } from '@/stores/session'
import { specialTabs, type HttpMethod } from '@/mocks/apis'

const apis = useEditorApis()
const session = useSession()

const isSpecial = computed(() => !!specialTabs[apis.item().m])
const stdio = computed(() => apis.cfg().transport === 'stdio')
const readOnly = computed(() => !session.can('design') || stdio.value)

/** 地址显示文本：stdio 显示 `命令 参数`（原型 render() 的 stdio 分支） */
const displayText = computed(() =>
  stdio.value ? `${apis.cfg().command ?? ''} ${apis.cfg().args ?? ''}`.trim() : apis.item().url,
)

/** 高亮 HTML：仅在非聚焦状态同步，避免输入时光标跳动（对应原型 focusout 才重写 innerHTML） */
const focused = ref(false)
const html = ref('')
watchEffect(() => {
  if (!focused.value) html.value = apis.highlight(displayText.value)
})

function onInput(e: Event): void {
  apis.updateUrl((e.target as HTMLElement).innerText)
}
function onBlur(): void {
  focused.value = false
}

/** 方法菜单项：setmethod 按 design 权限过滤，追加"新建其他协议…"（原型 case method） */
const methodItems = computed<{ key: string; label: string; checked?: boolean }[]>(() => {
  const list: { key: string; label: string; checked?: boolean }[] = apis.methodOptions
    .filter((m) => session.permitted('setmethod:' + m))
    .map((m) => ({ key: m, label: m, checked: apis.item().m === m }))
  if (apis.$id === 'apis' && session.permitted('add')) list.push({ key: '__add', label: '新建其他协议…' })
  return list
})

function onMethod(k: string): void {
  if (k === '__add') return apis.addItem()
  apis.setMethod(k as HttpMethod)
}
</script>

<template>
  <div class="url">
    <DropdownMenu v-if="!isSpecial" :items="methodItems" @select="onMethod">
      <button type="button" class="method" :class="apis.item().m" title="请求方法">
        {{ apis.item().m }}<AppIcon name="chevron-down" :size="14" />
      </button>
    </DropdownMenu>
    <button
      v-else
      type="button"
      class="method"
      :class="apis.item().m"
      title="编辑协议配置"
      @click="apis.configure()"
    >
      {{ apis.item().m }}<AppIcon name="chevron-down" :size="14" />
    </button>
    <div
      class="address"
      role="textbox"
      aria-label="请求地址"
      spellcheck="false"
      :contenteditable="readOnly ? 'false' : 'plaintext-only'"
      v-html="html"
      @focus="focused = true"
      @input="onInput"
      @blur="onBlur"
    ></div>
    <button
      v-if="apis.canAct('copyurl')"
      type="button"
      class="icon desk"
      title="复制完整地址"
      aria-label="复制完整地址"
      @click="apis.copyUrl()"
    >
      <AppIcon name="copy" :size="15" />
    </button>
  </div>
</template>
