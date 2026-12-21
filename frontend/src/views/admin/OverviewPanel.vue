<script setup lang="ts">
/**
 * 概览：四个计数、待办（开放注册一键关闭、待改密名单）、安全设置摘要与平台管理员名单。
 * 最近管理操作（审计摘录）暂时隐藏，待审计筛选就绪后接入。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { adminApi, type AdminUser } from '@/api/admin'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const emit = defineEmits<{ 'open-user': [userId: string] }>()

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const currentUserId = computed(() => platform.user?.userId ?? '')

/** 平台管理员名单（含状态），供「授予」与逐个查看 */
const admins = ref<AdminUser[]>([])
const adminsLoading = ref(false)

async function loadAdmins(): Promise<void> {
  adminsLoading.value = true
  try {
    const res = await adminApi.listUsers({ instanceAdmin: true, size: 100 })
    admins.value = res.users
  } catch {
    admins.value = []
  } finally {
    adminsLoading.value = false
  }
}

async function loadAll(): Promise<void> {
  void admin.loadOverview(true)
  void admin.loadSettings()
  await loadAdmins()
}

onMounted(loadAll)
watch(() => admin.mutationBusy, (busy, prev) => {
  if (!busy && prev) void loadAdmins()
})

const mustChangeNames = computed(() => {
  // 概览只给数量；名单里仅展示已加载到的用户（完整名单在「用户」页筛选「待改密」）
  return admin.users.filter((u) => u.mustChangePassword && u.state === 'ACTIVE')
})

async function closeRegister(): Promise<void> {
  try {
    await admin.saveSettings(false)
    ui.toast('已关闭开放注册：现在只有平台管理员能创建账号')
  } catch (err) {
    ui.toast(admin.errorInfo(err).message)
  }
}

async function toggleRegister(): Promise<void> {
  const next = !(admin.settings?.allowRegister ?? false)
  try {
    await admin.saveSettings(next)
    ui.toast(next ? '已开启开放注册' : '已关闭开放注册')
  } catch (err) {
    ui.toast(admin.errorInfo(err).message)
  }
}

const activeAdmins = computed(() => admins.value.filter((u) => u.state === 'ACTIVE'))
const lastAdminGuard = (u: AdminUser): boolean =>
  u.instanceAdmin && activeAdmins.value.length <= 1

function selfLabel(u: AdminUser): string {
  return u.userId === currentUserId.value ? '本人' : ''
}
</script>
<template>
  <div>
    <div class="cards">
      <div class="card">
        <div class="k">账号</div>
        <div class="v">{{ admin.overview?.users ?? '—' }}</div>
        <div class="d">启用 {{ admin.overview?.active ?? '—' }} · 停用 {{ admin.overview?.disabled ?? '—' }}</div>
      </div>
      <div class="card">
        <div class="k">平台管理员</div>
        <div class="v">{{ admin.overview?.instanceAdmins ?? '—' }}</div>
        <div class="d">可管理账号与空间</div>
      </div>
      <div class="card">
        <div class="k">空间</div>
        <div class="v">{{ admin.overview?.spaces ?? '—' }}</div>
        <div class="d">含登录时自动创建的个人空间</div>
      </div>
      <div class="card">
        <div class="k">待改密账号</div>
        <div class="v">{{ admin.overview?.mustChangePassword ?? '—' }}</div>
        <div class="d">仍在使用临时密码</div>
      </div>
    </div>

    <div class="panel">
      <h2>需要处理</h2>
      <div v-if="admin.overviewLoading" class="sub">正在读取概览…</div>
      <template v-else-if="admin.overview">
        <div v-if="admin.settings?.allowRegister" class="alert warn">
          <span class="ico"><AppIcon name="alert" :size="15" /></span>
          <span class="grow">开放注册已开启：任何人都能在登录页注册账号并登录。</span>
          <button class="btn small" @click="closeRegister">关闭注册</button>
        </div>
        <div v-if="admin.overview.mustChangePassword > 0" class="alert warn">
          <span class="ico"><AppIcon name="key" :size="15" /></span>
          <span class="grow">
            {{ admin.overview.mustChangePassword }} 个账号还在使用临时密码，尚未修改。
            <template v-if="mustChangeNames.length">（{{ mustChangeNames.map((u) => u.displayName).join('、') }}）</template>
          </span>
          <button class="btn small" @click="ui.toast('在「用户」页选择筛选「待改密」查看名单')">查看</button>
        </div>
        <div v-if="!admin.settings?.allowRegister && admin.overview.mustChangePassword === 0" class="alert ok">
          <span class="ico"><AppIcon name="circle-check" :size="15" /></span>
          <span class="grow">暂无待处理事项。</span>
        </div>
      </template>
      <div v-else-if="admin.overviewError" class="notice">{{ admin.overviewError.message }}</div>
    </div>

    <div class="two">
      <div class="panel">
        <div class="spread">
          <h2>安全设置</h2>
          <button class="btn small" @click="ui.toast('在「安全设置」页管理')">管理</button>
        </div>
        <p class="sub" style="margin-top: 2px">平台级的账号策略。</p>
        <div class="setting">
          <div class="grow">
            <b>开放注册</b>
            <div class="sub">关闭后只有平台管理员能创建账号。</div>
          </div>
          <button
            class="sw"
            :class="{ on: admin.settings?.allowRegister }"
            role="switch"
            :aria-checked="admin.settings?.allowRegister"
            aria-label="开放注册"
            :disabled="admin.mutationBusy"
            @click="toggleRegister"
          ></button>
        </div>
        <div class="setting">
          <div class="grow">
            <b>密码最短长度</b>
            <div class="sub">由服务端配置决定，暂不支持在这里修改。</div>
          </div>
          <span class="tag">配置项</span>
        </div>
        <div class="setting">
          <div class="grow">
            <b>会话超时</b>
            <div class="sub">空闲 30 分钟或登录满 8 小时后需重新登录。</div>
          </div>
          <span class="tag">配置项</span>
        </div>
        <div class="setting">
          <div class="grow">
            <b>第三方登录</b>
            <div class="sub">接入已有的账号系统，第三方账号首次登录时自动创建普通账号。</div>
          </div>
          <button class="btn small" @click="ui.toast('在「安全设置」页管理登录方式')">管理</button>
        </div>
      </div>

      <div class="panel">
        <div class="spread">
          <div class="row">
            <h2>平台管理员</h2>
            <span class="lv">平台</span>
          </div>
        </div>
        <p class="sub measured" style="margin: 4px 0 10px">
          可以管理全部账号、空间与角色，查看全部审计日志。不会因此自动获得项目内容的读取权限。
        </p>
        <div v-if="adminsLoading" class="sub">正在读取管理员名单…</div>
        <template v-else>
          <div v-for="u in admins" :key="u.userId" class="accRow">
            <span class="av">{{ u.displayName.slice(0, 1).toUpperCase() }}</span>
            <div class="grow">
              <b>{{ u.displayName }}</b>
              <div class="sub">{{ u.username }}<template v-if="u.state !== 'ACTIVE'"> · 已停用</template></div>
            </div>
            <span v-if="selfLabel(u)" class="tag">{{ selfLabel(u) }}</span>
            <span v-else-if="lastAdminGuard(u)" class="tag exp">最后一个</span>
            <button class="link" @click="emit('open-user', u.userId)">查看</button>
          </div>
          <div v-if="!admins.length" class="sub">暂无平台管理员记录。</div>
        </template>
      </div>
    </div>
  </div>
</template>
<script lang="ts">
export default { name: 'OverviewPanel' }
</script>
<style scoped lang="less">
.cards {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
.card {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 13px 16px 12px;
  background: var(--bg);
}
.card .k {
  font-size: 12.5px;
  color: var(--muted);
}
.card .v {
  font-size: 26px;
  font-weight: 630;
  color: var(--ink);
  margin-top: 2px;
}
.card .d {
  font-size: 12.5px;
  color: var(--muted);
  margin-top: 1px;
}
.panel,
.two {
  margin-top: 14px;
}
.two {
  display: grid;
  grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
  gap: 14px;
}
.panel {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px 16px;
  background: var(--bg);
}
.panel h2 {
  font-size: 15px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.spread {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.grow {
  flex: 1;
  min-width: 0;
}
.alert {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 10px 0;
  border-bottom: 1px solid var(--line);
  font-size: 13.5px;
}
.alert:last-child {
  border-bottom: 0;
}
.alert .ico {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  flex: none;
}
.alert.warn .ico {
  color: #b66309;
  background: #b26a0516;
}
.alert.ok .ico {
  color: #0f8a63;
  background: #0f8a6316;
}
.setting {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 11px 0;
  border-bottom: 1px solid var(--line);
}
.setting:last-child {
  border-bottom: 0;
}
.setting b {
  font-size: 13.5px;
}
.sw {
  width: 36px;
  height: 21px;
  border-radius: 11px;
  background: var(--line, #d7ddea);
  position: relative;
  flex: none;
  transition: background 0.15s;
}
.sw::after {
  content: '';
  position: absolute;
  top: 2.5px;
  left: 2.5px;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #fff;
  box-shadow: 0 1px 3px #17265340;
  transition: transform 0.15s;
}
.sw.on {
  background: #0f8a63;
}
.sw.on::after {
  transform: translateX(15px);
}
.accRow {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
}
.av {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  color: #fff;
  font-weight: 600;
  font-size: 11px;
  background: linear-gradient(135deg, #8fb0ff, #3058d9);
  flex: none;
}
.lv {
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
  color: #8341c6;
  background: #8341c616;
}
.tag.exp {
  color: #b26a05;
  background: #b26a0514;
}
.measured {
  max-width: 60ch;
  line-height: 1.6;
}
@media (max-width: 1100px) {
  .cards {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .two {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
