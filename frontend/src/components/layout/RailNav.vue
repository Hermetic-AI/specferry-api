<script setup lang="ts">
import { brand } from '@/brand'
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import AppLogo from '@/components/base/AppLogo.vue'
import { useSession, topSections } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { useActions } from '@/composables/useActions'

const route = useRoute()
const session = useSession()
const ui = useUi()
const { run } = useActions()

// 画布并入测试页（P1·13）：/test?edit=canvas 时画布导航项保持高亮
const page = computed(() => {
  if (route.name === 'test' && route.query.edit === 'canvas') return 'canvas'
  return String(route.name ?? '')
})

const nav = computed(() => session.pagesForRole().filter((d) => topSections.includes(d.key)))
</script>

<template>
  <!-- 桌面端左侧导航；网页端该元素为空（同原型 shell()） -->
  <nav class="col" id="rail" aria-label="主导航">
    <template v-if="session.device === 'desk'">
      <button
        class="brand"
        :title="brand.name + ' 工作台'"
        :aria-label="brand.name + ' 工作台'"
        @click="run('go:api')"
      >
        <AppLogo tone="dark" />
      </button>
      <button
        v-for="n in nav"
        :key="n.key"
        class="railbtn"
        :class="{ active: page === n.key }"
        :title="n.key === 'api' ? '接口调试' : n.name"
        :aria-label="n.key === 'api' ? '接口调试' : n.name"
        @click="run('go:' + n.key)"
      >
        <AppIcon :name="n.icon" :size="21" />{{
          n.key === 'api' ? '接口' : n.key === 'catalog' ? '协议' : n.key === 'canvas' ? '画布' : '模型'
        }}
      </button>
      <span class="grow"></span>
      <button class="icon" title="切换主题" aria-label="切换主题" @click="run('theme')">
        <AppIcon :name="ui.theme === 'dark' ? 'sun' : 'moon'" :size="19" />
      </button>
    </template>
  </nav>
</template>
