<script setup lang="ts">
/**
 * 协议中心（原型 catalog() + inventory()，L1981-2014）
 * 筛选栏按集合实际协议动态生成（P1·07：出现 gRPC 等新种类自动可筛，各类计数合计恒等于总数）
 * + 搜索 + 服务清单（按协议顺序排序）。打开条目走 store.openItem，并由壳层切换路由。
 * 新建协议（P1·07）：创建成功后经既有 open 上报直达该对象调试/详情页（AppShell A05），不再停留在协议中心。
 */
import { useRouter } from 'vue-router'
import { projectRequests } from '@/composables/useOnlineWorkbench'
import { openProjectRequest } from '@/composables/openProjectRequest'
import { usePlatform } from '@/stores/platform'
import { useSession } from '@/stores/session'
import { availableExecModes, EXEC_MODE_LABEL } from '@/exec'
import type { ExecKind } from '@/exec/types'
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import ApiCreateDialog from '@/components/domain/ApiCreateDialog.vue'
import { useApis, useOnlineApis, type CreatePayload } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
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

const ui = useUi()
const router = useRouter()
const platform = usePlatform()
const session = useSession()
const dataSource = useDataSource()
const onlineMode = computed(() => dataSource.mode.value === 'online')
const workspaceMode = computed(() => dataSource.mode.value === 'workspace')
const apis = onlineMode.value ? useOnlineApis() : useApis()
const items = computed(() =>
  onlineMode.value ? projectRequests(dataSource.onlineObjects.value).items : apis.items,
)
const onlineLoading = dataSource.onlineLoading
const onlineError = dataSource.onlineError
const groupNames = computed(() => (onlineMode.value ? apis.searchGroups : groups))

const emit = defineEmits<{
  open: [i: number]
}>()

type Kind = ProtoKind | 'all'

/** 筛选项由集合实际协议生成（不再写死五类），顺序沿用 protoOrder；激活中的筛选暂无匹配也保留（计数 0） */
const kinds = computed<Kind[]>(() => {
  const present = new Set(items.value.map((x) => protoOf(x.m)))
  if (apis.filterBy !== 'all') present.add(apis.filterBy)
  return ['all', ...protoOrder.filter((k) => present.has(k))]
})

/** 协议计数（原型 catalogBar 的 small）；「全部」= 总数，与各类合计恒一致 */
const countFor = (k: Kind): number =>
  items.value.filter((x) => k === 'all' || protoOf(x.m) === k).length

/** 清单行：按 MCP→A2A→…→HTTP 排序后过滤（原型 inventory()） */
const rows = computed(() =>
  items.value
    .map((x, i) => ({ x, i }))
    .sort((a, b) => apis.sortForCatalog(a.x, b.x))
    .filter((r) => apis.availableInCatalog(r.x)),
)

function capTagFor(x: ApiItem): string {
  if (x.config?.transport === 'stdio') return '仅可预览'
  const modes = availableExecModes(protoOf(x.m).toLowerCase() as ExecKind)
  if (modes.some((m) => m !== 'sim')) return modes.map((m) => EXEC_MODE_LABEL[m]).join(' / ')
  return modes.includes('sim') ? '仅模拟' : '需桌面端'
}

function onOpen(i: number): void {
  if (onlineMode.value) {
    const id = items.value[i]?.id
    if (!id || !openProjectRequest(router, id)) ui.toast('接口不可用，请刷新当前分支')
    return
  }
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
          {{ platform.currentProject?.displayName }} / {{ platform.currentLine?.name }} ·
          {{ items.length }} 个接口与服务
        </p>
        <p v-else-if="workspaceMode" class="sub">
          桌面工作区 · {{ dataSource.workspaceName.value || dataSource.workspaceRoot.value }} ·
          {{ items.length }} 个接口与服务
          <span v-if="dataSource.workspaceDirty.value" class="tag">待写回</span>
        </p>
        <p v-else class="sub">订单中心 · {{ items.length }} 个接口与服务</p>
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

    <div v-if="onlineMode && onlineError" class="notice">{{ onlineError }}</div>
    <div v-else-if="onlineMode && onlineLoading && !items.length" class="notice">
      正在读取在线快照…
    </div>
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
          :key="r.x.id || r.i"
          :title="onlineMode ? r.x.id : undefined"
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
                onlineMode
                  ? protocolName(protoOf(r.x.m))
                  : r.x.draft || r.x.scratch
                    ? '草稿'
                    : dataSource.workspaceRoot.value
                      ? '工作区'
                      : '本地'
              }}</span>
            </div>
            <div class="cut mono">
              {{
                r.x.config?.transport === 'stdio'
                  ? r.x.config.command
                  : (r.x.docEndpoint?.path ?? r.x.url)
              }}
            </div>
          </div>
          <span class="mute desk">{{ r.x.config?.transport || groupNames[r.x.g] }}</span>
          <span class="tag">{{ capTagFor(r.x) }}</span>
          <span class="link">{{ session.can('run') ? '打开调试' : '查看文档' }}</span>
        </button>
        <div v-if="!rows.length" class="empty">
          没有匹配结果　<button type="button" class="link" @click="apis.resetFilters()">
            清除筛选
          </button>
        </div>
      </div>
      <details v-if="onlineMode && dataSource.onlineSnapshot.value" class="sub">
        <summary>版本信息</summary>
        r{{ dataSource.onlineRev.value }} ·
        <code style="overflow-wrap: anywhere">{{ dataSource.onlineRootHash.value }}</code>
      </details>
    </template>
  </section>
</template>
