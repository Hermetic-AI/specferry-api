<script setup lang="ts">
import AppIcon from '@/components/icons/AppIcon.vue'
import { useSession } from '@/stores/session'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'

const session = useSession()
const project = useProject()
const ui = useUi()

// 原型 rolePicker：图标与描述按角色下标配对
const glyphs = ['settings', 'braces', 'flask-conical', 'pencil', 'book-open']
const descriptions = [
  '管理成员、项目设置与所有协作功能',
  '编辑接口、调试、测试与 Git 同步',
  '运行调试和测试，查看请求历史',
  '编辑说明并发布成员文档',
  '阅读文档，浏览协议与数据模型',
]

function pick(i: number) {
  session.setPreview(i)
  // 无 run 权限的角色不能选环境，环境回到第一个（原型 setPreview 的 env = 0）
  if (!session.can('run')) project.setEnvIndex(0)
  // 原型选择后弹窗保留，这里按常规交互选择即关闭
  ui.closeModal()
}
</script>

<template>
  <p class="sub">预览同一项目在不同角色下的菜单与操作。不会更改成员的实际授权。</p>
  <div class="roleList">
    <button
      v-for="(r, i) in session.roles"
      :key="r"
      class="roleOption"
      :class="{ chosen: r === session.actingRole }"
      @click="pick(i)"
    >
      <span class="roleGlyph"><AppIcon :name="glyphs[i] ?? 'settings'" :size="17" /></span>
      <span class="grow">
        <strong>{{ r }}</strong>
        <small>{{ descriptions[i] ?? '' }}</small>
      </span>
      <AppIcon v-if="r === session.actingRole" name="circle-check" :size="19" />
    </button>
  </div>
</template>
