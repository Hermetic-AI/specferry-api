<script setup lang="ts">
/**
 * 协议中心（原型 catalog() + inventory()，L1981-2014）
 * 筛选栏按集合实际协议动态生成（P1·07：出现 gRPC 等新种类自动可筛，各类计数合计恒等于总数）
 * + 搜索 + 服务清单（按协议顺序排序）。打开条目走 store.openItem，并由壳层切换路由。
 * 新建协议（P1·07）：创建成功后经既有 open 上报直达该对象调试/详情页（AppShell A05），不再停留在协议中心。
 */
import { availableExecModes } from '@/exec'
import type { ExecKind } from '@/exec/types'
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import ApiCreateDialog from '@/components/domain/ApiCreateDialog.vue'
import { useApis, type CreatePayload } from '@/stores/apis'
import { useDataSource, type OnlineObjectVM } from '@/stores/dataSource'
import { useUi } from '@/stores/ui'
import {
  groups,
  protocols,
  protocolName,
  protoOf,
  protoOrder,
  type ApiItem,
  type ProtoKind,
} from '@/mocks/apis'

const apis = useApis()
const ui = useUi()
const dataSource = useDataSource()

/** F04：在线模式直接读取协作线快照映射的统一 ViewModel（只读，不展示/编辑本地集合） */
const dsMode = computed(() => dataSource.mode.value)
const onlineMode = computed(() => dsMode.value === 'online')
const onlineOps = computed<OnlineObjectVM[]>(() => {
  if (!onlineMode.value) return []
  const q = apis.centerQ.trim().toLowerCase()
  return dataSource.onlineObjects.value
    .filter((o) => o.kind === 'operation' || o.kind === 'folder')
    .filter((o) => {
      if (!q) return true
      return (
        o.name.toLowerCase().includes(q) ||
        o.path.toLowerCase().includes(q) ||
        o.method.toLowerCase().includes(q) ||
        o.id.toLowerCase().includes(q)
      )
    })
    .sort((a, b) => {
      if (a.kind !== b.kind) return a.kind === 'folder' ? -1 : 1
      return a.name.localeCompare(b.name)
    })
})
const onlineContext = computed(() => dataSource.contextLabel.value)
const onlineRev = computed(() => dataSource.onlineRev.value)
const onlineRootHash = computed(() => dataSource.onlineRootHash.value)
const onlineLoading = computed(() => dataSource.onlineLoading.value)
const onlineError = computed(() => dataSource.onlineError.value)
const workspaceMode = computed(() => dsMode.value === 'workspace')

function openOnlineObject(obj: OnlineObjectVM): void {
  try {
    dataSource.openOnlineDiff('', obj.id)
  } catch (err) {
    ui.toast(err instanceof Error ? err.message : String(err))
  }
}

const emit = defineEmits<{
  open: [i: number]
}>()

type Kind = ProtoKind | 'all'

/** 筛选项由集合实际协议生成（不再写死五类），顺序沿用 protoOrder；激活中的筛选暂无匹配也保留（计数 0） */
const kinds = computed<Kind[]>(() => {
  const present = new Set(apis.items.map((x) => protoOf(x.m)))
  if (apis.filterBy !== 'all') present.add(apis.filterBy)
  return ['all', ...protoOrder.filter((k) => present.has(k))]
})

/** 协议计数（原型 catalogBar 的 small）；「全部」= 总数，与各类合计恒一致 */
const countFor = (k: Kind): number =>
  apis.items.filter((x) => k === 'all' || protoOf(x.m) === k).length

/** 清单行：按 MCP→A2A→…→HTTP 排序后过滤（原型 inventory()） */
const rows = computed(() =>
  apis.items
    .map((x, i) => ({ x, i }))
    .sort((a, b) => apis.sortForCatalog(a.x, b.x))
    .filter((r) => apis.availableInCatalog(r.x)),
)

function capTagFor(x: ApiItem): string {
  if (x.config?.transport === 'stdio') return '仅可预览'
  const modes = availableExecModes(protoOf(x.m).toLowerCase() as ExecKind)
  if (modes.some((m) => m !== 'sim')) return '可直接调试'
  return modes.includes('sim') ? '仅模拟' : '需桌面端'
}

function onOpen(i: number): void {
  apis.openItem(i)
  emit('open', i)
}

/**
 * 新建协议：复用创建对话框（能力标注 / gRPC 分字段在对话框内）。
 * 提交后 commitCreate 已定位新条目，这里经既有 open 上报让壳层直达调试/详情页（A05）。
 */
function openCreate(kind?: ProtoKind): void {
  if (!apis.canAct('add')) return
  ui.openModal({
    title: kind ? '新建 ' + protocolName(kind) : '新建',
    component: ApiCreateDialog,
    props: {
      kind,
      onSubmit: (p: CreatePayload) => {
        apis.commitCreate(p)
        emit('open', apis.current)
        // gRPC 未带服务定义：直接落在「Proto 定义」页签，粘贴 .proto 后即可在桌面端调试
        if (p.kind === 'GRPC' && !p.config.proto?.trim()) apis.reqTab = 1
      },
    },
  })
}
</script>

<template>
  <section class="catalog">
    <div class="spread">
      <div>
        <h1>协议中心</h1>
        <p v-if="onlineMode" class="sub">
          在线项目 · {{ onlineContext }} · rev {{ onlineRev }} · {{ onlineOps.length }} 个对象
          <span v-if="onlineRootHash" class="mute mono" :title="onlineRootHash">
            · root {{ onlineRootHash.slice(0, 12) }}…
          </span>
        </p>
        <p v-else-if="workspaceMode" class="sub">
          桌面工作区 · {{ dataSource.workspaceName.value || dataSource.workspaceRoot.value }} ·
          {{ apis.items.length }} 个接口与服务
          <span v-if="dataSource.workspaceDirty.value" class="tag">待写回</span>
        </p>
        <p v-else class="sub">订单中心 · {{ apis.items.length }} 个接口与服务</p>
      </div>
      <button
        v-if="!onlineMode && apis.canAct('add')"
        type="button"
        class="btn primary"
        @click="openCreate()"
      >
        <AppIcon name="plus" :size="16" />新建协议
      </button>
      <button
        v-if="onlineMode"
        type="button"
        class="btn"
        :disabled="onlineLoading"
        @click="dataSource.refreshOnline()"
      >
        <AppIcon name="refresh-cw" :size="15" />{{ onlineLoading ? '加载中…' : '刷新在线快照' }}
      </button>
    </div>

    <!-- F04：在线模式：读取协作线快照的统一 ViewModel（只读，不展示本地集合） -->
    <template v-if="onlineMode">
      <div v-if="onlineError" class="notice">{{ onlineError }}</div>
      <div v-else-if="onlineLoading && !onlineOps.length" class="notice">正在读取在线快照…</div>
      <div id="inventory" class="onlineInventory">
        <button
          v-for="o in onlineOps"
          :key="o.id"
          type="button"
          class="inventoryRow"
          :title="`在线对象 ${o.id} · rev ${o.rev} · ${o.digest}`"
          @click="openOnlineObject(o)"
        >
          <span class="glyph" :style="{ '--tone': o.kind === 'folder' ? '#788bfc' : '#55b5f6' }">
            <AppIcon :name="o.kind === 'folder' ? 'folder' : 'globe'" :size="18" />
          </span>
          <div class="grow">
            <div class="row">
              <strong class="cut">{{ o.name }}</strong>
              <span v-if="o.method" class="method">{{ o.method }}</span>
              <span class="tag">{{ o.kind }}</span>
            </div>
            <div class="cut mono">{{ o.path || o.folder || o.id }}</div>
          </div>
          <span class="mute mono" :title="o.digest">已提交 r{{ o.rev }}</span>
          <AppIcon name="chevron-right" :size="16" />
        </button>
        <div v-if="!onlineOps.length && !onlineLoading" class="empty">
          {{ onlineError ? '无法读取在线快照' : '当前协作线快照没有可展示的接口或目录' }}
        </div>
      </div>
    </template>

    <template v-else>
      <div class="catalogBar">
        <button
          v-for="k in kinds"
          :key="k"
          type="button"
          :class="{ picked: apis.filterBy === k }"
          @click="apis.setScope(k)"
        >
          {{ k === 'all' ? '全部' : protocolName(k) }} <small>{{ countFor(k) }}</small>
        </button>
      </div>

      <label class="row search">
        <AppIcon name="search" :size="16" />
        <input
          id="centerQ"
          :value="apis.centerQ"
          autocomplete="off"
          placeholder="搜索服务名称、传输方式或地址"
          @input="apis.setCenterQ(($event.target as HTMLInputElement).value)"
        />
      </label>

      <div id="inventory">
        <button
          v-for="r in rows"
          :key="r.i"
          type="button"
          class="inventoryRow"
          @click="onOpen(r.i)"
        >
          <span class="glyph" :style="{ '--tone': protocols[protoOf(r.x.m)][3] }">
            <AppIcon :name="protocols[protoOf(r.x.m)][0]" :size="18" />
          </span>
          <div class="grow">
            <div class="row">
              <strong class="cut">{{ r.x.name }}</strong>
              <MethodBadge :m="r.x.m" /><span class="mute">{{
                r.x.draft || r.x.scratch
                  ? '草稿'
                  : dataSource.workspaceRoot.value
                    ? '工作区'
                    : '本地'
              }}</span>
            </div>
            <div class="cut mono">
              {{ r.x.config?.transport === 'stdio' ? r.x.config.command : r.x.url }}
            </div>
          </div>
          <span class="mute desk">{{ r.x.config?.transport || groups[r.x.g] }}</span>
          <span class="tag">{{ capTagFor(r.x) }}</span>
          <AppIcon name="chevron-right" :size="16" />
        </button>
        <div v-if="!rows.length" class="empty">
          没有匹配结果　<button type="button" class="link" @click="apis.resetFilters()">
            清除筛选
          </button>
        </div>
      </div>
    </template>
  </section>
</template>
