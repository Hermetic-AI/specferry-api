<script setup lang="ts">
/**
 * 审计日志（平台层）：空间/操作人/类别/结论/时间筛选 + 表格 + 分页。
 * 数据走现有 /audits（平台管理员不传 workspaceId 即跨空间）；
 * 「类别」「结论」在已加载页上做前端过滤（接口没有对应参数）。
 * 动作显示中文名（auditActionLabel），结论显示「通过 / 拒绝」。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { auditActionLabel, teamApi, type AuditEventView } from '@/api/team'
import { management, type ManagedSpace } from '@/api/management'
import { platformErrorInfo, type PlatformErrorInfo } from '@/stores/platform'

const PAGE_SIZE = 50

const spaces = ref<ManagedSpace[]>([])
const spaceId = ref('')
const actorId = ref('')
const category = ref('')
const decision = ref<'ALLOW' | 'DENY' | ''>('')
const rangeDays = ref('30')

const items = ref<AuditEventView[]>([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const loaded = ref(false)
const error = ref<PlatformErrorInfo | null>(null)

const CATEGORIES = ['登录与密码', '账号管理', '平台角色', '空间角色', '项目角色', '项目与发布', '登录方式']

function auditCategory(action: string): string {
  if (action.startsWith('login_provider.')) return '登录方式'
  if (action.startsWith('auth.') || action === 'user.password_change' || action === 'user.password_reset')
    return '登录与密码'
  if (action.startsWith('user.') || action === 'setting.update') return '账号管理'
  if (action.startsWith('instance_admin.')) return '平台角色'
  if (action.startsWith('workspace.')) return '空间角色'
  if (action.startsWith('member.') || action.startsWith('project.role')) return '项目角色'
  return '项目与发布'
}

const filtered = computed(() =>
  items.value.filter(
    (e) =>
      (!category.value || auditCategory(e.action) === category.value) &&
      (!decision.value || e.decision === decision.value),
  ),
)

const pageCount = computed(() => Math.max(1, Math.ceil(total.value / PAGE_SIZE)))

function toIso(days: number): string {
  return new Date(Date.now() - days * 86400000).toISOString()
}

async function load(targetPage = 0): Promise<void> {
  loading.value = true
  error.value = null
  try {
    const res = await teamApi.listAudits({
      workspaceId: spaceId.value || undefined,
      actorId: actorId.value.trim() || undefined,
      from: rangeDays.value ? toIso(Number(rangeDays.value)) : undefined,
      page: targetPage,
      size: PAGE_SIZE,
    })
    items.value = Array.isArray(res.items) ? res.items : []
    total.value = typeof res.total === 'number' ? res.total : 0
    page.value = typeof res.page === 'number' ? res.page : targetPage
    loaded.value = true
  } catch (err) {
    items.value = []
    total.value = 0
    loaded.value = false
    error.value = platformErrorInfo(err)
  } finally {
    loading.value = false
  }
}

function reset(): void {
  spaceId.value = ''
  actorId.value = ''
  category.value = ''
  decision.value = ''
  rangeDays.value = '30'
  void load(0)
}

function spaceName(id: string): string {
  return spaces.value.find((s) => s.workspaceId === id)?.displayName ?? id
}

function fmtTime(iso: string): string {
  const d = new Date(iso)
  return Number.isFinite(d.getTime()) ? d.toLocaleString() : iso
}

function decisionText(d: string): string {
  return d === 'ALLOW' ? '通过' : '拒绝'
}

watch(rangeDays, () => void load(0))
watch(spaceId, () => void load(0))

onMounted(async () => {
  try {
    spaces.value = await management.list()
  } catch {
    spaces.value = []
  }
  void load(0)
})
</script>

<template>
  <div>
    <div class="filterBar">
      <label
        >空间
        <select v-model="spaceId" class="field" aria-label="审计空间筛选">
          <option value="">全部空间</option>
          <option v-for="s in spaces" :key="s.workspaceId" :value="s.workspaceId">
            {{ s.displayName === 'default' ? '默认空间' : s.displayName }}
          </option>
        </select>
      </label>
      <label
        >操作人
        <input v-model="actorId" class="field" placeholder="操作人 ID" aria-label="审计操作人筛选" @keydown.enter="load(0)" />
      </label>
      <label
        >类别
        <select v-model="category" class="field" aria-label="审计类别筛选">
          <option value="">全部</option>
          <option v-for="c in CATEGORIES" :key="c" :value="c">{{ c }}</option>
        </select>
      </label>
      <label
        >结论
        <select v-model="decision" class="field" aria-label="审计结论筛选">
          <option value="">全部</option>
          <option value="ALLOW">通过</option>
          <option value="DENY">拒绝</option>
        </select>
      </label>
      <label
        >时间
        <select v-model="rangeDays" class="field" aria-label="审计时间范围">
          <option value="1">最近 24 小时</option>
          <option value="7">最近 7 天</option>
          <option value="30">最近 30 天</option>
          <option value="90">最近 90 天</option>
        </select>
      </label>
      <button class="btn small" @click="load(0)"><AppIcon name="search" :size="13" />查询</button>
      <button class="btn small" @click="reset">重置筛选</button>
    </div>

    <div v-if="loading" class="sub" role="status">正在查询审计日志…</div>
    <div v-else-if="error" class="notice" role="alert">{{ error.message }}</div>
    <div v-else-if="loaded && !filtered.length" class="notice">没有符合条件的审计事件。放宽筛选条件后再试。</div>

    <div v-else-if="filtered.length" class="tblWrap">
      <table class="tbl">
        <thead>
          <tr>
            <th>时间</th>
            <th>操作人</th>
            <th>动作</th>
            <th>资源</th>
            <th>空间</th>
            <th>结论</th>
            <th>追踪号</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="e in filtered" :key="e.eventId">
            <td class="num">{{ fmtTime(e.createdAt) }}</td>
            <td class="cut mono small">{{ e.actorId }}</td>
            <td>{{ auditActionLabel(e.action) }}</td>
            <td class="sub">{{ e.resourceType || '—' }}</td>
            <td>{{ e.workspaceId ? spaceName(e.workspaceId) : '—' }}</td>
            <td>
              <span class="tag" :class="{ exp: e.decision !== 'ALLOW' }">{{ decisionText(e.decision) }}</span>
            </td>
            <td class="mono small cut">{{ e.traceId || '—' }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="tfoot">
      <span>共 {{ total }} 条 · 每页 {{ PAGE_SIZE }} 条 · 第 {{ page + 1 }} / {{ pageCount }} 页 · 类别与结论在本页结果中过滤</span>
      <div class="row">
        <button class="btn small" :disabled="page <= 0 || loading" @click="load(page - 1)">上一页</button>
        <button class="btn small" :disabled="page + 1 >= pageCount || loading" @click="load(page + 1)">下一页</button>
      </div>
    </div>
    <p v-if="items.length" class="sub" style="margin-top: 8px">
      提示：完整 traceId 可在「团队与权限 › 审计日志」里复制。
    </p>
  </div>
</template>

<script lang="ts">
export default { name: 'AuditPanel' }
</script>

<style scoped lang="less">
.filterBar {
  display: flex;
  align-items: flex-end;
  gap: 10px 14px;
  flex-wrap: wrap;
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--bg);
  margin-bottom: 14px;
}
.filterBar label {
  display: grid;
  gap: 5px;
  font-size: 12.5px;
  color: var(--muted);
}
.filterBar .field {
  height: 32px;
  min-width: 130px;
  padding: 4px 8px;
}
.tblWrap {
  border: 1px solid var(--line);
  border-radius: 10px;
  overflow: auto;
  background: var(--bg);
}
.tbl {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 13.5px;
  min-width: 760px;
}
.tbl th {
  text-align: left;
  font-size: 12px;
  color: var(--muted);
  font-weight: 600;
  padding: 8px 12px;
  border-bottom: 1px solid var(--line);
  background: var(--soft, var(--hover));
  white-space: nowrap;
  position: sticky;
  top: 0;
}
.tbl td {
  padding: 9px 12px;
  border-bottom: 1px solid var(--line);
  vertical-align: middle;
}
.tbl tr:last-child td {
  border-bottom: 0;
}
.num {
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  color: var(--muted);
}
.mono {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12px;
}
.small {
  font-size: 12px;
}
.cut {
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tag.exp {
  color: var(--danger, #ce4040);
  background: color-mix(in srgb, var(--danger, #ce4040) 9%, transparent);
}
.tfoot {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 2px;
  font-size: 12.5px;
  color: var(--muted);
  flex-wrap: wrap;
}
.tfoot .row {
  margin-left: auto;
  display: flex;
  gap: 8px;
}
</style>
