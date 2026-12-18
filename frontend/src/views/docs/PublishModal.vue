<script setup lang="ts">
import { computed, ref } from 'vue'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import SitePublishPanel from './SitePublishPanel.vue'

/**
 * 发布文档弹窗：
 * - 在线模式：渲染真实成员站发布面板（站点/发布/轮询/预览/回滚）。
 * - 本地模式：保留原模拟发布（阅读权限 select → 模拟发布记录）。
 */
const project = useProject()
const session = useSession()
const platform = usePlatform()
const ui = useUi()

const online = computed(() => platform.isOnline)

// 本地模式：can('share') 时提供三种可见范围，否则仅项目成员
const scopes = session.can('share') ? ['项目成员', '团队成员', '分享链接 · 7 天'] : ['项目成员']
const scope = ref(scopes[0] ?? '项目成员')

const scopeText = computed(() => scope.value)

function onPublish(): void {
  // project.publish 内部经 guard('published') 校验；先预判以决定是否提示成功（失败时由 guard 自己 toast）
  const allowed = session.permitted('published')
  project.publish(scopeText.value)
  if (allowed) ui.toast('已在本地模拟发布 v1.4（仅本机可见，不会同步到任何成员站点）')
  ui.closeModal()
}
</script>

<template>
  <SitePublishPanel v-if="online" />
  <div v-else>
    <p class="notice" role="status">本地模式：本次发布为模拟演练，不会同步到任何成员站点</p>
    <label>
      阅读权限
      <select id="scope" v-model="scope" class="field">
        <option v-for="s in scopes" :key="s" :value="s">{{ s }}</option>
      </select>
    </label>
    <p class="sub">模拟发布，仅在此页面展示发布记录。</p>
    <div class="actions">
      <button class="btn" @click="ui.closeModal()">取消</button>
      <button class="btn primary" @click="onPublish">模拟发布</button>
    </div>
  </div>
</template>
