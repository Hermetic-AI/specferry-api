<script setup lang="ts">
import { isDesktopRuntime } from '@/desktop'
import { usePlatform } from '@/stores/platform'
import { useWorkspace } from '@/stores/workspace'
import { useApis } from '@/stores/apis'
const platform = usePlatform()
const workspace = useWorkspace()
const apis = useApis()
</script>

<template>
  <p>{{ isDesktopRuntime() ? '桌面端' : '网页端' }} · {{ platform.isOnline ? '已登录团队服务' : '未登录团队服务' }}</p>
  <p>当前保存到{{ workspace.status === 'valid' ? '工作区文件夹 ' + workspace.root : '本地集合' }}。本机保存不会提交到协作线。</p>
  <p>{{ apis.execMode === 'sim' ? '模拟执行不会发送网络请求。' : '当前执行方式会向目标服务发送请求，请先核对环境和地址。' }}</p>
  <p v-if="platform.isOnline">提交契约、发布成员站和添加已有账号会修改团队数据。可用操作取决于当前项目权限。</p>
  <p v-else>标有演示的成员、发布与同步记录仅供本机体验。登录并选择项目后可使用团队功能。</p>
  <p>Git 同步需要桌面客户端、已授权的工作区和团队同步权限。详细说明见项目设置中的「能力边界」。</p>
</template>
