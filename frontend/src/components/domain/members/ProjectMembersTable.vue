<script setup lang="ts">
/**
 * 项目成员面板（成员、角色、有效权限与操作列）。
 * 「团队与权限」页 › 项目成员页签使用；数据由宿主通过 stores/team 加载，
 * 这里负责计数、搜索过滤、加载/异常/空态展示与行内操作回抛
 * （刷新 / 调整角色 / 移除），便于多入口复用同一份 UI。
 */
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import type { PlatformErrorInfo } from '@/stores/platform'
import type { ProjectMemberView } from '@/api/team'
import { memberName, memberRoleTags, permissionListText } from './memberView'

const props = withDefaults(
  defineProps<{
    members: ProjectMemberView[]
    loading?: boolean
    unsupported?: boolean
    error?: PlatformErrorInfo | null
    /** 宿主正在执行写操作时禁用行内按钮 */
    busy?: boolean
    /** 当前登录用户 ID：用于「本人」标注与移除按钮的禁用提示 */
    currentUserId?: string
    /** 角色编码 → 显示名（来自角色清单接口）；未命中回落到内置角色中文名。 */
    roleLabels?: Record<string, string>
  }>(),
  {
    loading: false,
    unsupported: false,
    error: null,
    busy: false,
    currentUserId: undefined,
    roleLabels: () => ({}),
  },
)

const emit = defineEmits<{
  refresh: []
  role: [member: ProjectMemberView]
  remove: [member: ProjectMemberView]
}>()

const query = defineModel<string>('query', { default: '' })

const isSelf = (userId: string): boolean => userId === props.currentUserId

const filteredMembers = computed(() =>
  props.members.filter((m) =>
    [memberName(m), m.username, ...memberRoleTags(m, props.roleLabels)]
      .join(' ')
      .toLowerCase()
      .includes(query.value.trim().toLowerCase()),
  ),
)

const tagsOf = (m: ProjectMemberView): string[] => memberRoleTags(m, props.roleLabels)
const permsOf = (m: ProjectMemberView): string => permissionListText(m.permissions)
</script>
<template>
  <div class="panel">
    <div class="spread">
      <div class="row">
        <AppIcon name="users" :size="18" /><strong>项目成员（{{ members.length }}）</strong>
      </div>
      <input
        v-model="query"
        type="search"
        class="field member-search"
        placeholder="搜索姓名、账号或角色"
        aria-label="搜索项目成员"
      />
      <button class="btn" type="button" :disabled="loading" @click="emit('refresh')">
        <AppIcon name="refresh-cw" :size="14" />刷新
      </button>
    </div>
    <div v-if="loading" class="sub" style="margin-top: 6px">正在读取成员列表…</div>
    <div v-else-if="unsupported" class="notice" style="margin-top: 6px">
      服务端尚未提供该接口（项目成员列表）。
      <div v-if="error" class="sub mono">
        {{ error.code }} · {{ error.message }}
      </div>
    </div>
    <PlatformErrorBox v-else-if="error" :info="error" />
    <div v-else-if="!members.length" class="notice" style="margin-top: 6px">
      当前项目暂无成员记录，或服务端返回空列表。
    </div>
    <p v-else-if="!filteredMembers.length" class="sub">没有匹配的成员，请修改搜索条件。</p>
    <STable v-else cls="members" :heads="['成员', '角色', '有效权限', '操作']">
      <tr v-for="m in filteredMembers" :key="m.userId">
        <td>
          <div class="row">
            <span class="avatar">{{ memberName(m).slice(0,1).toUpperCase() }}</span>
            <div>
              <strong>{{ memberName(m) }}</strong>
              <span v-if="isSelf(m.userId)" class="self">本人</span>
              <div class="sub"><span v-if="memberName(m) !== m.username">@{{ m.username }} · </span>
                <span :class="{ activeMember: m.state === 'ACTIVE' }">{{ m.state === 'ACTIVE' ? '正常' : m.state === 'DISABLED' ? '已停用' : m.state }}</span>
              </div>
            </div>
          </div>
        </td>
        <td>
          <div class="row" style="flex-wrap: wrap">
            <span v-for="(r, i) in tagsOf(m)" :key="i" class="tag">{{ r }}</span>
          </div>
        </td>
        <td>
          <details v-if="m.permissions?.length">
            <summary>{{ m.permissions.length }} 项权限</summary>
            <div class="sub permission-list">{{ permsOf(m) }}</div>
          </details>
          <span v-else class="sub">暂无权限</span>
        </td>
        <td>
          <div class="row">
            <button
              class="btn"
              type="button"
              :disabled="busy"
              @click="emit('role', m)"
            >
              调整角色
            </button>
            <button
              class="btn"
              type="button"
              :disabled="busy || isSelf(m.userId)"
              :title="isSelf(m.userId) ? '不能在当前会话移除自己' : '移除项目角色绑定'"
              @click="emit('remove', m)"
            >
              移除
            </button>
          </div>
        </td>
      </tr>
    </STable>
  </div>
</template>
<style scoped lang="less">
.member-search { width: min(240px, 45%); margin-left: auto; }
.spread:has(.member-search) { gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.avatar { display: grid; place-items: center; width: 36px; height: 36px; border-radius: 50%; background: #e8eeff; color: #3455c9; font-weight: 700; }
.self { font-size: 12px; margin-left: 8px; color: #395dda; }
.activeMember { color: #09805e; }
.activeMember::before { content: '● '; font-size: 10px; }
:deep(.members) { min-width: 670px; }
:deep(.members td) { padding: 16px 14px; }
:deep(.members th) { padding: 10px 14px; }
summary { cursor: pointer; color: #395dda; }
.permission-list { max-width: 240px; overflow-wrap: anywhere; margin-top: 8px; }
</style>
