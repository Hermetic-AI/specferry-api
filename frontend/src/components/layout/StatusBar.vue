<script setup lang="ts">
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useSession } from '@/stores/session'
import { useProject } from '@/stores/project'
import { useApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { useActions } from '@/composables/useActions'

const session = useSession()
const project = useProject()
const apis = useApis()
const platform = usePlatform()
const { run } = useActions()

// 执行位置真源：apis.execMode（docs/02 §1）。标签如实反映当前执行端，不再固定写「模拟」（D02）
const execLabel = computed(
  () =>
    ({
      browser: '浏览器直连',
      proxy: '开发代理',
      sim: '模拟执行',
      agent: '本地 Agent',
    })[apis.execMode] ?? apis.execMode,
)

// 版本与同步（真源：project store；同步动作会清零 changes 并推进 revision，D08）
const changes = computed(() => project.changes)
const revision = computed(() => project.revision)
const syncLabel = computed(() =>
  changes.value ? `未同步变更 ${changes.value}` : `已同步 r${revision.value}`,
)

// 当前环境 URL（真源：project store 的环境变量任意键值）
const envUrl = computed(() => project.envVar('baseUrl'))
</script>

<template>
  <!-- 桌面端底部状态栏；在线模式显示服务端连接与项目/协作线，离线时如实提示，本地模式保留原状态 -->
  <footer class="row" id="status">
    <template v-if="platform.isOnline">
      <span
        class="row"
        aria-label="平台连接状态"
        :title="platform.serverError || platform.connectionLabel"
      >
        <AppIcon name="cloud" :size="14" />{{ platform.connectionLabel }}
      </span>
      <template v-if="platform.currentProject">
        <i class="line"></i>
        <span class="row"
          ><AppIcon name="boxes" :size="14" />{{ platform.currentProject.slug }}</span
        >
      </template>
      <template v-if="platform.currentLine">
        <i class="line"></i>
        <span class="row">
          <AppIcon name="git-branch" :size="14" />{{ platform.currentLine.name }} · r{{
            platform.currentLine.rev
          }}
        </span>
      </template>
      <span class="grow"></span>
      <span class="row">
        <AppIcon name="user" :size="14" />{{ platform.user?.displayName }}（{{
          platform.user?.username
        }}）
      </span>
    </template>
    <template v-else-if="platform.connection === 'offline'">
      <span class="row" :title="platform.serverError">
        <AppIcon name="unplug" :size="14" />本地模式 · 服务端不可达
      </span>
      <span class="grow"></span>
      <span class="row">本地集合不受影响</span>
    </template>
    <template v-else-if="!session.can('run')">
      <AppIcon name="book-open" :size="14" />只读浏览<span class="grow"></span>
      {{ session.actingRole }}
    </template>
    <template v-else-if="!session.can('sync')">
      <!-- 模拟执行模式才显示「模拟」入口；其他执行位置如实显示执行端（D02） -->
      <span v-if="apis.execMode === 'sim'" class="row">
        <AppIcon name="circle-play" :size="14" />
        <button aria-label="关于演示" @click="run('demo')">模拟执行 · 关于演示</button>
      </span>
      <span v-else class="row"><AppIcon name="zap" :size="14" />{{ execLabel }}</span>
    </template>
    <template v-else>
      <span class="row" aria-label="版本与同步">
        <AppIcon name="git-branch" :size="14" />main
        <span v-if="changes" class="count">{{ changes }}</span>
      </span>
      <i class="line"></i>
      <span class="row" aria-label="同步状态">
        <AppIcon name="refresh-cw" :size="13" />{{ syncLabel }}
      </span>
      <span class="grow"></span>
      <span v-if="apis.execMode === 'sim'" class="row">
        <AppIcon name="circle-play" :size="14" />
        <button aria-label="关于演示" @click="run('demo')">模拟执行 · 关于演示</button>
      </span>
      <span v-else class="row"><AppIcon name="zap" :size="14" />{{ execLabel }}</span>
      <i class="line"></i>
      <span class="row"> <AppIcon name="globe" :size="14" />{{ envUrl }} </span>
    </template>
  </footer>
</template>
