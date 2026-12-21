<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { platformApi } from '@/api/platform'
import type { DocRelease, DocSite } from '@/api/types'
import { usePlatform } from '@/stores/platform'
import { usePlatformDocs, type SiteContextSnapshot } from '@/stores/platformDocs'
import { useUi } from '@/stores/ui'
import { useRouter } from 'vue-router'
import { useDataSource } from '@/stores/dataSource'
import { useSession } from '@/stores/session'
import { openProjectRequest } from '@/composables/openProjectRequest'
import MemberSection from './MemberSection.vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import type { PlatformErrorInfo } from '@/stores/platform'

/**
 * 成员站发布面板（D4–D5 / W04 / W09）：
 * - 站点列表只读 listSites 摘要；选中站点后按需懒加载详情与发布历史（按 releaseId 去重、分页稳定、按站隔离错误）。
 * - 发布/回滚弹窗打开时捕获不可变上下文（siteId/currentReleaseId/lockVersion/projectId/lineId/targetRev），
 *   提交前重新读取站点详情；上下文变化时展示新旧差异并要求再次确认，取消不发写请求；
 *   读取失败中止并保留原选择。
 * - 成功状态区分已排队 / 正在构建 / 已构建就绪（是否正在提供服务），不把已排队说成已上线。
 */
interface DocSectionView {
  body: string
  objectId: string
  kind: string
  title: string
  parentId: string | null
}

interface PublishNotice {
  kind: 'info' | 'ok' | 'danger'
  text: string
}

interface ContextDiff {
  previous: SiteContextSnapshot
  current: SiteContextSnapshot
}

import { releaseChanges } from '@/utils/releaseChanges'
const platform = usePlatform()
const docs = usePlatformDocs()
const ui = useUi()
const router = useRouter()
const ds = useDataSource()
const session = useSession()
const chosen = ref('')

const slug = ref('')
const canRead = computed(() => platform.isOnline && platform.can('contract.read'))
const canPublish = computed(() => platform.isOnline && platform.can('docs.publish'))
const line = computed(() => platform.currentLine)
const projectLabel = computed(
  () =>
    platform.currentProject?.displayName ??
    platform.currentProject?.slug ??
    (platform.projectId || '未选择项目'),
)
const site = computed<DocSite | null>(() => docs.selectedSite)
const indexUrl = computed(() => (site.value ? platformApi.siteIndexUrl(site.value.siteId) : ''))
const publishNotice = ref<PublishNotice | null>(null)

const currentContent = computed<unknown>(() => {
  const s = site.value
  return s && docs.servingRelease && !docs.error && canRead.value ? docs.contents[s.siteId] : undefined
})
const hasContent = computed(() => currentContent.value !== undefined && currentContent.value !== null)
const contentError = computed<PlatformErrorInfo | null>(() => {
  const s = site.value
  return s ? (docs.contentErrors[s.siteId] ?? null) : null
})
const contentRecord = computed<Record<string, unknown> | null>(() => {
  const c = currentContent.value
  return c && typeof c === 'object' && !Array.isArray(c) ? (c as Record<string, unknown>) : null
})
const docViewTitle = computed(() => {
  const v = contentRecord.value?.['title']
  return typeof v === 'string' ? v : '—'
})
const docViewRev = computed(() => {
  const v = contentRecord.value?.['sourceRev']
  return typeof v === 'string' || typeof v === 'number' ? String(v) : '—'
})
const docViewGeneratedAt = computed(() => {
  const v = contentRecord.value?.['generatedAtUtc']
  return typeof v === 'string' ? v : ''
})
const docSections = computed<DocSectionView[]>(() => {
  const raw = contentRecord.value?.['sections']
  if (!Array.isArray(raw)) return []
  return raw.flatMap((item): DocSectionView[] => {
    if (!item || typeof item !== 'object' || Array.isArray(item)) return []
    const o = item as Record<string, unknown>
    if (typeof o['title'] !== 'string' || typeof o['kind'] !== 'string' || typeof o['objectId'] !== 'string') {
      return []
    }
    return [
      {
        body: typeof o['bodyHtml'] === 'string' ? o['bodyHtml'] : '',
        title: o['title'],
        kind: o['kind'],
        objectId: o['objectId'],
        parentId: typeof o['parentId'] === 'string' ? o['parentId'] : null,
      },
    ]
  })
})

const currentSection = computed(() => docSections.value.find(s => s.objectId === chosen.value) ??
  docSections.value.find(s => s.kind === 'operation') ?? docSections.value[0])
const canDebug = computed(() => {
  const rel = docs.servingRelease
  return session.can('run') && rel && rel.lineId === platform.lineId && rel.rev === ds.onlineSnapshot.value?.rev &&
    currentSection.value?.kind === 'operation' && ds.findOnlineById(currentSection.value.objectId)?.kind === 'operation'
})

function shortId(id: string): string {
  return id.length > 8 ? id.slice(0, 8) + '…' : id
}

function releaseStateLabel(r: DocRelease, currentReleaseId: string | null): string {
  if (r.state === 'READY') {
    return currentReleaseId === r.releaseId
      ? '已构建就绪 · 正在提供服务'
      : '已构建就绪（非当前版本）'
  }
  if (r.state === 'QUEUED') return '已排队（等待构建）'
  if (r.state === 'BUILDING') return '正在构建'
  if (r.state === 'FAILED') return '构建失败'
  return `状态 ${r.state}`
}

function onPickSite(e: Event): void {
  publishNotice.value = null
  docs.selectSite((e.target as HTMLSelectElement).value)
}

function onRefresh(): void {
  if (docs.loading) return
  publishNotice.value = null
  void docs.loadSites()
}

function onRetryDetail(): void {
  const s = site.value
  if (s) void docs.loadSiteDetail(s.siteId)
}

async function onCreateSite(): Promise<void> {
  if (docs.creatingSite) return
  const created = await docs.createSite(slug.value)
  if (created) slug.value = ''
}

function onLoadContent(): void {
  const s = site.value
  if (!s) return
  void docs.loadContent(s.siteId)
}

function onClearPreview(): void {
  const s = site.value
  if (s) docs.clearContent(s.siteId)
}

function buildPublishContext(s: DocSite, lineId: string, targetRev: number): SiteContextSnapshot {
  return {
    siteId: s.siteId,
    projectId: platform.projectId,
    lineId,
    targetRev,
    currentReleaseId: s.currentReleaseId,
    lockVersion: s.lockVersion,
    capturedAt: new Date().toISOString(),
  }
}

function buildRollbackContext(s: DocSite, r: DocRelease): SiteContextSnapshot {
  return {
    siteId: s.siteId,
    projectId: platform.projectId || s.projectId,
    lineId: r.lineId,
    targetRev: r.rev,
    currentReleaseId: s.currentReleaseId,
    lockVersion: s.lockVersion,
    capturedAt: new Date().toISOString(),
  }
}

async function openPublishConfirm(ctx: SiteContextSnapshot, lineName: string, diff?: ContextDiff): Promise<void> {
  const current = docs.servingRelease
  let comparison = '尚未核对在用版本，无法列出变更'
  if (!ctx.currentReleaseId || current?.releaseId === ctx.currentReleaseId) {
    try {
      const [before, after] = await Promise.all([
        current && ctx.currentReleaseId ? platformApi.snapshot(ctx.projectId,current.lineId,current.rev) : null,
        platformApi.snapshot(ctx.projectId,ctx.lineId,ctx.targetRev),
      ])
      if (after.rev!==ctx.targetRev || after.lineId!==ctx.lineId || after.projectId!==ctx.projectId ||
        (before && (before.rev!==current?.rev || before.lineId!==current.lineId || before.projectId!==ctx.projectId))) throw Error()
      const changes = releaseChanges(before,after)
      comparison = (before ? '与在用 r'+before.rev+' 相比' : '首次发布')+'，共 '+changes.length+' 项变更 '+
        changes.slice(0,8).join('、')+(changes.length>8?'…':'')
    } catch {
      comparison = '读取版本快照失败，变更尚未核对'
    }
  }
  if (platform.projectId !== ctx.projectId || platform.lineId !== ctx.lineId ||
      site.value?.siteId !== ctx.siteId || !canPublish.value) return
  const s = site.value
  const details = [
    comparison,
    `站点：${s?.slug ?? ctx.siteId}（siteId ${ctx.siteId}）`,
    `捕获时上下文：当前发布 ${ctx.currentReleaseId ?? '无'} · lockVersion ${ctx.lockVersion}`,
    `发布目标：协作线 ${lineName || ctx.lineId} · 固定 rev r${ctx.targetRev}`,
    '提交前会重新读取站点详情并与上述上下文比对；若变化将展示差异并要求再次确认（取消不发写请求）；读取失败则中止本次发布。',
    '发布只读取该固定 rev 的不可变数据，不修改协作线对象。',
  ]
  if (diff) {
    details.unshift(
      `原确认状态：当前发布 ${diff.previous.currentReleaseId ?? '无'} · lockVersion ${diff.previous.lockVersion}`,
      `最新站点状态：当前发布 ${diff.current.currentReleaseId ?? '无'} · lockVersion ${diff.current.lockVersion}`,
    )
  }
  ui.openModal({
    title: diff ? '站点已变化，请再次确认发布' : '发布成员站版本',
    component: ConfirmDialog,
    props: {
      message: diff
        ? '站点在确认期间已发生变化，请核对新旧版本后再次确认是否仍要发布。'
        : `将使用协作线「${lineName || ctx.lineId}」已确认的服务端版本 r${ctx.targetRev} 创建成员站发布。`,
      details,
      confirmText: diff ? '按最新版本再次确认发布' : '确认发布',
      danger: !!diff,
      onConfirm: () => {
        void submitPublish(ctx, lineName)
      },
    },
  })
}

async function onPublishRelease(): Promise<void> {
  const s = site.value
  if (!s || !canPublish.value || docs.releasing) return
  publishNotice.value = null
  // 必须确认协作线水位刷新成功，禁止在失败时读取缓存 currentLine 声称已确认
  const refreshed = await platform.refreshLines()
  if (!refreshed.ok) {
    const info = refreshed.error
    const text = `无法确认协作线最新版本：${info?.message ?? '刷新失败'}；未提交发布`
    publishNotice.value = { kind: 'danger', text }
    ui.toast(text)
    return
  }
  const target = refreshed.lines.find((l) => l.lineId === platform.lineId) ?? null
  if (!target) {
    const text = '刷新结果未包含当前协作线，无法确认发布 rev；未提交发布'
    publishNotice.value = { kind: 'danger', text }
    ui.toast(text)
    return
  }
  // 重新读取当前显示的站点摘要（若详情已加载则已是最新）；弹窗打开即捕获不可变上下文
  const latestSite = site.value
  if (!latestSite || latestSite.siteId !== s.siteId) {
    ui.toast('站点上下文已切换，未提交发布')
    return
  }
  const ctx = buildPublishContext(latestSite, target.lineId, target.rev)
  openPublishConfirm(ctx, target.name)
}

async function submitPublish(ctx: SiteContextSnapshot, lineName: string): Promise<void> {
  const res = await docs.createRelease(ctx.siteId, ctx.lineId, ctx.targetRev, ctx)
  if (res.ok) {
    const releaseId = res.release?.releaseId ?? ''
    const outcomeText = res.outcome?.label ?? '状态待确认'
    const text = res.recovered
      ? `结果待确认已核对：站点已存在对应发布 r${ctx.targetRev}（${releaseId}），${outcomeText}（未重复提交）`
      : `发布 r${ctx.targetRev}（${releaseId}）：${outcomeText}`
    publishNotice.value = { kind: res.outcome?.serving ? 'ok' : 'info', text }
    ui.toast(text)
    return
  }
  if (res.reason === 'context-changed') {
    publishNotice.value = { kind: 'danger', text: res.message }
    ui.toast('站点版本已变化，需再次确认；未发送写请求')
    openPublishConfirm(res.current, lineName, { previous: res.previous, current: res.current })
    return
  }
  if (res.reason === 'cancelled') {
    const text = res.message || '已取消本次发布（未发送写请求）'
    publishNotice.value = { kind: 'info', text }
    ui.toast(text)
    return
  }
  if (res.reason === 'read-failed') {
    const text = res.message || '读取站点最新状态失败，已中止本次发布（未发送写请求），请稍后重试'
    publishNotice.value = { kind: 'danger', text }
    ui.toast('读取站点最新状态失败，未提交发布')
    return
  }
  if (res.reason === 'no-change' || res.reason === 'not-ready') {
    const text = res.message || res.error?.message || '当前状态不可发布'
    publishNotice.value = { kind: 'danger', text }
    return
  }
  const text = res.message || res.error?.message || '发布失败'
  publishNotice.value = { kind: 'danger', text }
}

function openRollbackConfirm(
  ctx: SiteContextSnapshot,
  releaseId: string,
  diff?: ContextDiff,
): void {
  const s = site.value
  const details = [
    `站点：${s?.slug ?? ctx.siteId}（siteId ${ctx.siteId}）`,
    `捕获时上下文：当前发布 ${ctx.currentReleaseId ?? '无'} · lockVersion ${ctx.lockVersion}`,
    `目标历史版本：${releaseId}（r${ctx.targetRev}）`,
    '提交前会重新读取站点详情并与上述上下文比对；若变化将展示差异并要求再次确认（取消不发写请求）；读取失败则中止本次回滚。',
    '回滚只切换站点内容，不修改协作线对象与版本记录；回滚后旧成员页面内容将立即替换为该 READY 版本的产物。',
  ]
  if (diff) {
    details.unshift(
      `原确认状态：当前发布 ${diff.previous.currentReleaseId ?? '无'} · lockVersion ${diff.previous.lockVersion}`,
      `最新站点状态：当前发布 ${diff.current.currentReleaseId ?? '无'} · lockVersion ${diff.current.lockVersion}`,
    )
  }
  ui.openModal({
    title: diff ? '站点已变化，请再次确认回滚' : '回滚成员站版本',
    component: ConfirmDialog,
    props: {
      message: diff
        ? '站点在确认期间已发生变化，请核对新旧版本后再次确认是否仍要回滚。'
        : `将把成员站「${s?.slug ?? ctx.siteId}」的当前发布切换为历史版本 ${releaseId}（r${ctx.targetRev}）。`,
      details,
      confirmText: diff ? '按最新版本再次确认回滚' : '确认回滚',
      danger: true,
      onConfirm: () => {
        void submitRollback(ctx, releaseId)
      },
    },
  })
}

function onRollback(r: DocRelease): void {
  const s = site.value
  if (!s || !canPublish.value || docs.rollingBack) return
  publishNotice.value = null
  const ctx = buildRollbackContext(s, r)
  openRollbackConfirm(ctx, r.releaseId)
}

async function submitRollback(ctx: SiteContextSnapshot, releaseId: string): Promise<void> {
  const res = await docs.rollback(ctx.siteId, releaseId, ctx)
  if (res.ok) {
    const text = `已回滚站点当前版本到 ${releaseId}（r${ctx.targetRev}）：正在提供服务`
    publishNotice.value = { kind: 'ok', text }
    ui.toast(text)
    return
  }
  if (res.reason === 'context-changed') {
    publishNotice.value = { kind: 'danger', text: res.message }
    ui.toast('站点版本已变化，需再次确认；未发送写请求')
    openRollbackConfirm(res.current, releaseId, { previous: res.previous, current: res.current })
    return
  }
  if (res.reason === 'cancelled') {
    const text = res.message || '已取消本次回滚（未发送写请求）'
    publishNotice.value = { kind: 'info', text }
    ui.toast(text)
    return
  }
  if (res.reason === 'read-failed') {
    const text = res.message || '读取站点最新状态失败，已中止本次回滚（未发送写请求），请稍后重试'
    publishNotice.value = { kind: 'danger', text }
    ui.toast('读取站点最新状态失败，未提交回滚')
    return
  }
  if (res.reason === 'no-change' || res.reason === 'not-ready') {
    const text = res.message || res.error?.message || '当前版本不可回滚'
    publishNotice.value = { kind: 'danger', text }
    return
  }
  publishNotice.value = { kind: 'danger', text: res.message || res.error?.message || '回滚失败' }
}

onMounted(() => {
  if (platform.isOnline && platform.projectId) void docs.loadSites()
})

watch(
  () => [platform.isOnline, platform.projectId] as const,
  ([online, pid]) => {
    if (online && pid) void docs.loadSites()
    else if (!online) docs.resetDocs()
  },
)

onBeforeUnmount(() => {
  // 离开页面/关闭弹窗即停止构建轮询
  docs.stopPolling()
})
</script>

<template>
  <div class="platform-docs">
    <div class="spread" style="flex-wrap: wrap; gap: 10px">
      <div>
        <strong>成员站发布</strong>
        <p class="sub" style="margin: 4px 0 0">
          项目：{{ projectLabel }} · 目标协作线：
          <template v-if="line">{{ line.name }} · r{{ line.rev }}</template>
          <template v-else>未选择协作线</template>
        </p>
      </div>
      <div class="row">
        <button class="btn small" :disabled="docs.loading || !canRead" @click="onRefresh">
          <AppIcon name="refresh-cw" :size="14" />{{ docs.loading ? '加载中…' : '刷新站点' }}
        </button>
      </div>
    </div>

    <PlatformErrorBox :info="docs.error" />

    <p v-if="!canRead" class="notice">当前账号缺少 contract.read 权限，不能查看成员站与发布记录。</p>

    <template v-else>
      <div v-if="canPublish" class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 12px; align-items: flex-end">
        <label class="grow" style="min-width: 180px">
          新建成员站 slug
          <input
            v-model="slug"
            class="field"
            placeholder="如 docs / order-docs"
            :disabled="docs.creatingSite"
            @keyup.enter="onCreateSite"
          />
        </label>
        <button
          class="btn"
          :disabled="docs.creatingSite || !slug.trim()"
          @click="onCreateSite"
        >
          <AppIcon name="plus" :size="15" />{{ docs.creatingSite ? '创建中…' : '创建成员站' }}
        </button>
      </div>
      <p v-else class="sub" style="margin-top: 10px">
        当前账号无 docs.publish 权限：可查看站点、发布记录与当前 DocView，不能创建站点、发布或回滚。
      </p>

      <div v-if="docs.sites.length" class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 12px">
        <label class="grow" style="min-width: 200px">
          站点（列表为摘要，选中后读取详情与发布历史）
          <select class="field" :value="docs.selectedSiteId" @change="onPickSite">
            <option v-for="s in docs.sites" :key="s.siteId" :value="s.siteId">
              {{ s.slug }} · {{ s.audience }} · lockVersion {{ s.lockVersion }} · 当前 {{ s.currentReleaseId ? shortId(s.currentReleaseId) : '无' }}
            </option>
          </select>
        </label>
      </div>
      <p v-else-if="!docs.loading" class="notice">
        项目下还没有成员站。{{
          canPublish ? '输入 slug 创建后即可发布当前协作线版本。' : '请联系有 docs.publish 权限的成员创建。'
        }}
      </p>

      <template v-if="site">
        <div class="panel" style="margin-top: 12px">
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <div>
              <strong>{{ site.slug }}</strong>
              <span class="tag" style="margin-left: 6px">{{ site.audience }}</span>
              <p class="sub" style="margin: 4px 0 0">
                siteId <code>{{ site.siteId }}</code> · lockVersion {{ site.lockVersion }} · 当前发布
                <code>{{ site.currentReleaseId ?? '无' }}</code>
              </p>
            </div>
            <div class="row" style="flex-wrap: wrap; gap: 8px">
              <button
                class="btn small"
                :disabled="docs.contentLoadingSiteId === site.siteId"
                @click="onLoadContent"
              >
                <AppIcon name="search" :size="14" />{{
                  docs.contentLoadingSiteId === site.siteId ? '读取中…' : '读取当前 DocView'
                }}
              </button>
              <a
                v-if="site.currentReleaseId"
                class="btn small"
                :href="indexUrl"
                target="_blank"
                rel="noopener"
              >
                <AppIcon name="arrow-up-right" :size="14" />打开成员页面
              </a>
            </div>
          </div>

          <p v-if="docs.selectedDetailLoading" class="sub" style="margin-top: 8px">
            正在读取站点详情与发布历史…
          </p>
          <div v-if="docs.selectedDetailError" style="margin-top: 8px">
            <PlatformErrorBox :info="docs.selectedDetailError" />
            <button class="link" style="margin-top: 6px" @click="onRetryDetail">重试读取站点详情</button>
          </div>

          <div
            v-if="publishNotice"
            class="notice"
            :class="{ ok: publishNotice.kind === 'ok' }"
            role="status"
          >
            {{ publishNotice.text }}
          </div>

          <div v-if="canPublish" class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 12px">
            <button
              class="btn primary"
              :disabled="docs.releasing || docs.selectedDetailLoading || !line"
              @click="onPublishRelease"
            >
              <AppIcon name="send" :size="15" />{{
                docs.releasing ? '提交发布中…' : `发布当前协作线 r${line?.rev ?? 0}`
              }}
            </button>
            <span class="sub" style="align-self: center">
              弹窗打开时捕获 lockVersion/当前发布/目标 rev；提交前重新读取站点详情并比对，变化需再次确认。
            </span>
          </div>
          <p v-if="!line" class="sub">请先在「项目设置」选择协作线后再发布。</p>

          <div
            v-if="docs.activePolling && docs.activePolling.siteId === site.siteId"
            class="notice"
          >
            正在跟踪发布 <code>{{ docs.activePolling.releaseId }}</code> 的构建状态（每 2 秒刷新，
            最多 60 秒）…
          </div>
          <div
            v-if="docs.activeNotice"
            class="notice"
            :class="{ ok: docs.activeNotice.kind === 'done' || docs.activeNotice.kind === 'info' }"
          >
            {{ docs.activeNotice.text }}
          </div>
        </div>

        <div v-if="hasContent || contentError" class="panel" style="margin-top: 12px">
          <div class="spread">
            <strong>当前发布内容（DocView）</strong>
            <button class="link" @click="onClearPreview">关闭预览</button>
          </div>
          <PlatformErrorBox :info="contentError" />
          <template v-if="hasContent">
            <p class="sub" style="margin: 8px 0 4px">
              标题：<b>{{ docViewTitle }}</b> · sourceRev <b>{{ docViewRev }}</b>
              <template v-if="docViewGeneratedAt"> · 生成于 {{ docViewGeneratedAt }}</template>
              · 章节 {{ docSections.length }}
            </p>
            <template v-if="currentSection">
              <label>已发布章节
                <select class="field" :value="currentSection.objectId"
                  @change="chosen = ($event.target as HTMLSelectElement).value">
                  <option v-for="sec in docSections" :key="sec.objectId" :value="sec.objectId">
                    {{ sec.title }} · {{ sec.kind }} · {{ sec.objectId }}
                  </option>
                </select>
              </label>
              <button v-if="canDebug" class="link" @click="openProjectRequest(router, currentSection.objectId)">去调试</button>
              <small v-else-if="currentSection.kind === 'operation'">仅当前协作线同版本且可运行的接口可直接调试</small>
              <MemberSection v-if="currentSection.body" :body="currentSection.body" />
            </template>
            <p v-else class="sub">DocView 暂无章节。</p>
          </template>
        </div>

        <h2 style="margin-top: 16px">发布记录</h2>
        <STable v-if="docs.pagedReleases.length" :heads="['版本', 'rev', '状态', '创建人', '操作']">
          <tr v-for="r in docs.pagedReleases" :key="r.releaseId">
            <td class="mono">{{ r.releaseId }}</td>
            <td>{{ platform.lines.find(l => l.lineId === r.lineId)?.name || r.lineId }} · r{{ r.rev }}</td>
            <td>
              <span class="badge">{{ releaseStateLabel(r, site.currentReleaseId) }}</span>
              <span v-if="r.releaseId === site.currentReleaseId" class="tag" style="margin-left: 4px">
                当前
              </span>
              <div v-if="r.error" class="mute" style="white-space: normal; max-width: 220px">
                {{ r.error }}
              </div>
            </td>
            <td class="mono">{{ shortId(r.creator) }}</td>
            <td>
              <button
                v-if="canPublish && r.state === 'READY' && r.releaseId !== site.currentReleaseId"
                class="link"
                :disabled="docs.rollingBack"
                @click="onRollback(r)"
              >
                回滚到此版本
              </button>
              <span v-else class="mute">—</span>
            </td>
          </tr>
        </STable>
        <div v-if="docs.releasePageCount > 1" class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 8px">
          <button class="btn small" :disabled="docs.safeReleasePage <= 1" @click="docs.prevReleasePage()">
            上一页
          </button>
          <span class="sub" style="align-self: center">
            第 {{ docs.safeReleasePage }} / {{ docs.releasePageCount }} 页 · 共 {{ docs.releaseTotal }} 条
          </span>
          <button
            class="btn small"
            :disabled="docs.safeReleasePage >= docs.releasePageCount"
            @click="docs.nextReleasePage()"
          >
            下一页
          </button>
        </div>
        <p v-if="!docs.pagedReleases.length" class="sub">
          <template v-if="docs.selectedDetailLoading">正在读取发布记录…</template>
          <template v-else-if="docs.selectedDetailError">
            站点详情读取失败，未能确认发布记录（不显示为“无发布”）。
          </template>
          <template v-else>
            暂无发布记录；{{ canPublish ? '点击上方发布按钮创建首次发布。' : '有发布后这里会显示版本状态。' }}
          </template>
        </p>
      </template>
    </template>
  </div>
</template>
