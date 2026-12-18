<script setup lang="ts">
/**
 * 迭代分支管理弹窗（Apifox「迭代分支管理」本地版）：
 * 保存当前集合+模型为命名分支 / 切换（覆盖前可选自动保存）/ 对比差异 / 删除。
 * 单模态实例：切换确认与对比都在本弹窗内联展开，不另开对话框。
 */
import { computed, ref } from 'vue'
import { useBranches, type BranchDiff } from '@/stores/branches'
import { useUi } from '@/stores/ui'

const branches = useBranches()
const ui = useUi()

const name = ref('')
const /** 待确认切换的分支 id（内联确认区） */ confirmId = ref<string | null>(null)
const /** 正在展开对比的分支 id */ diffId = ref<string | null>(null)
const diffResult = ref<BranchDiff | null>(null)

const sorted = computed(() =>
  [...branches.branches].sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1)),
)

function saveBranch(): void {
  const entry = branches.create(name.value)
  if (!entry) return
  name.value = ''
}

function askSwitch(id: string): void {
  confirmId.value = confirmId.value === id ? null : id
  diffId.value = null
}

/** 保存当前为「切换前快照」再切换（防丢工作） */
function checkoutWithSave(id: string): void {
  if (branches.checkout(id, `切换前快照 ${branches.branches.find((b) => b.id === id)?.createdAt ?? ''}`))
    confirmId.value = null
}

function checkoutPlain(id: string): void {
  if (branches.checkout(id, null)) confirmId.value = null
}

function toggleDiff(id: string): void {
  if (diffId.value === id) {
    diffId.value = null
    diffResult.value = null
    return
  }
  diffId.value = id
  confirmId.value = null
  diffResult.value = branches.diff(id)
}

function deleteBranch(id: string): void {
  const b = branches.branches.find((x) => x.id === id)
  if (!b) return
  if (!window.confirm(`删除分支「${b.name}」？仅删除快照，不影响当前集合。`)) return
  branches.remove(id)
  if (diffId.value === id) {
    diffId.value = null
    diffResult.value = null
  }
}

function close(): void {
  ui.closeModal()
}
</script>

<template>
  <div class="col" style="gap: 12px">
    <!-- 保存当前为分支 -->
    <div class="row" style="gap: 8px">
      <input
        v-model="name"
        class="field"
        style="flex: 1"
        placeholder="分支名称，如：迭代-12.18-订座重构"
        @keydown.enter="saveBranch"
      />
      <button type="button" class="btn primary" :disabled="!name.trim()" @click="saveBranch">
        保存当前为分支
      </button>
    </div>
    <p class="sub">
      当前所在：{{ branches.activeName ? `分支「${branches.activeName}」` : '主干（未命名状态）' }}。
      快照包含接口集合与数据模型；切换分支会整体替换这两类数据，切换前会询问是否自动保存当前状态。
    </p>

    <!-- 分支列表 -->
    <div v-if="!sorted.length" class="panel notice">
      还没有分支。上方输入名称即可把当前集合状态保存为第一个分支。
    </div>
    <div v-for="b in sorted" :key="b.id" class="branchRow">
      <div class="row" style="justify-content: space-between; gap: 8px">
        <div class="row" style="gap: 8px; flex-wrap: wrap">
          <b>{{ b.name }}</b>
          <span v-if="branches.active === b.id" class="badge">当前</span>
          <span class="mute">{{ b.createdAt }}</span>
          <span class="mute">{{ b.apis.items.length }} 接口 · {{ b.models.length }} 模型</span>
        </div>
        <div class="row" style="gap: 6px">
          <button type="button" class="btn" @click="askSwitch(b.id)">切换</button>
          <button type="button" class="btn" @click="toggleDiff(b.id)">
            {{ diffId === b.id ? '收起对比' : '对比' }}
          </button>
          <button type="button" class="btn" @click="deleteBranch(b.id)">删除</button>
        </div>
      </div>

      <!-- 内联切换确认 -->
      <div v-if="confirmId === b.id" class="panel notice" style="margin-top: 8px">
        <div>切换将用该分支覆盖当前接口集合与数据模型（共 {{ b.apis.items.length }} 接口）。</div>
        <div class="row" style="gap: 8px; margin-top: 8px">
          <button type="button" class="btn primary" @click="checkoutWithSave(b.id)">
            保存当前并切换
          </button>
          <button type="button" class="btn" @click="checkoutPlain(b.id)">直接切换（不保存）</button>
          <button type="button" class="btn" @click="confirmId = null">取消</button>
        </div>
      </div>

      <!-- 内联差异对比 -->
      <div v-if="diffId === b.id && diffResult" class="panel" style="margin-top: 8px">
        <div class="row" style="gap: 12px">
          <b>与当前集合的差异</b>
          <span class="mute">
            新增 {{ diffResult.added.length }} · 删除 {{ diffResult.removed.length }} · 修改
            {{ diffResult.changed.length }}
          </span>
        </div>
        <div v-if="diffResult.added.length" class="diffGroup">
          <b>当前多出（该分支没有）</b>
          <div v-for="x in diffResult.added" :key="x.id" class="mono diffAdd">
            + {{ x.m }} {{ x.url }} {{ x.name }}
          </div>
        </div>
        <div v-if="diffResult.removed.length" class="diffGroup">
          <b>该分支有、当前没有</b>
          <div v-for="x in diffResult.removed" :key="x.id" class="mono diffDel">
            - {{ x.m }} {{ x.url }} {{ x.name }}
          </div>
        </div>
        <div v-if="diffResult.changed.length" class="diffGroup">
          <b>两边都有但内容不同</b>
          <div v-for="c in diffResult.changed" :key="c.name + c.url" class="mono">
            ~ {{ c.method }} {{ c.url }} {{ c.name }}（{{ c.fields.join(' / ') }}）
          </div>
        </div>
        <div
          v-if="!diffResult.added.length && !diffResult.removed.length && !diffResult.changed.length"
          class="mute"
        >
          无差异：该分支与当前集合一致。
        </div>
      </div>
    </div>

    <div class="actions" style="justify-content: flex-end">
      <button type="button" class="btn" @click="close">关闭</button>
    </div>
  </div>
</template>

<style scoped>
.branchRow {
  border: 1px solid var(--line, #ddd);
  border-radius: 8px;
  padding: 10px 12px;
}
.badge {
  background: var(--accent-weak, #eef);
  border-radius: 999px;
  padding: 1px 8px;
  font-size: 12px;
}
.diffGroup {
  margin-top: 8px;
}
.diffAdd {
  color: var(--ok, #2a7);
}
.diffDel {
  color: var(--danger, #c44);
}
</style>
