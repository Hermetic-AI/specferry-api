import { expect, test, type Page } from '@playwright/test'
import { desktop, onlineProject } from './runtime'

const user = { userId: 'fixture-id', username: 'fixture', displayName: '测试账号' }
const meta = { name: 'SpecFerry', version: 'test', apiVersion: 'v1' }

async function loginPage(page: Page) {
  let authenticated = false
  const state = { service: true, login: 200, keepSession: true, submitted: 0 }
  await page.route('**/v1/**', async (route) => {
    const path = new URL(route.request().url()).pathname.split('/v1/')[1]
    if (path === 'meta') return state.service ? route.fulfill({ json: meta }) : route.abort()
    if (path === 'auth/login') {
      state.submitted++
      expect(route.request().method()).toBe('POST')
      expect(route.request().postDataJSON()).toEqual({
        username: user.username,
        password: 'test-only',
      })
      authenticated = state.login === 200 && state.keepSession
      return route.fulfill({
        status: state.login,
        json: state.login === 200 ? user : { code: 'UNAUTHENTICATED', message: '认证失败' },
      })
    }
    if (path === 'auth/me')
      return authenticated
        ? route.fulfill({ json: user })
        : route.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED', message: '需要登录' } })
    if (path === 'auth/logout') {
      authenticated = false
      return route.fulfill({ json: { ok: true } })
    }
    if (path === 'projects')
      return route.fulfill({
        json: [
          { projectId: 'project', displayName: '测试项目', slug: 'fixture', workspaceId: 'w' },
        ],
      })
    if (path === 'projects/project/capabilities')
      return route.fulfill({ json: { projectId: 'project', actions: ['contract.read'] } })
    return route.fulfill({ json: [] })
  })
  await page.goto('/login')
  await expect(page.getByText('服务已连接 · 未登录')).toBeVisible()
  return state
}

test('网页未登录或断线不能通过旧网址和偏好打开本地工作台', async ({ page }) => {
  await page.addInitScript(() => sessionStorage.setItem('specferry.datasource.mode.v1', 'local'))
  await page.route('**/v1/**', (route) => route.abort())
  await page.goto('/api?shell=desk')
  await expect(page.getByRole('heading', { name: '平台登录' })).toBeVisible()
  await expect(page.getByText('返回本地工作台')).toHaveCount(0)
  await page.keyboard.press('Control+k')
  await expect(page.locator('#tree, .projectTrigger, [role=dialog]')).toHaveCount(0)
  await page.reload()
  await expect(page.getByText('服务连接失败')).toBeVisible()
})

test('网页登录回原页面，退出登录后浏览器返回仍须登录', async ({ page }) => {
  await loginPage(page)
  await page.goto('/formats?target=local')
  await expect(page).toHaveURL(/\/login\?redirect=/)
  await page.locator('[autocomplete=username]').fill(user.username)
  await page.locator('[autocomplete=current-password]').fill('test-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.locator('#serverPanel')).toBeVisible()
  await expect(page.locator('#importPanel')).toHaveCount(0)
  await page.goto('/settings')
  await page.getByRole('button', { name: '退出登录', exact: true }).click()
  await expect(page).toHaveURL(/\/login$/)
  await page.goBack()
  await expect(page.getByRole('heading', { name: '平台登录' })).toBeVisible()
  await expect(page.locator('#serverPanel, #importPanel')).toHaveCount(0)
})

test('在线会话失效立即离开网页工作台', async ({ page }) => {
  await onlineProject(page)
  await page.goto('/docs')
  await page.route('**/doc-shares', (r) =>
    r.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED', message: '未登录' } }),
  )
  await page.getByText('我的分享', { exact: true }).click()
  await expect(page).toHaveURL(/\/login\?redirect=/)
  await expect(page.locator('.projectTrigger, .manager')).toHaveCount(0)
})

test('桌面端未登录使用本地，登录和恢复会话使用在线，退出后恢复本地', async ({ page }) => {
  await desktop(page, true)
  await loginPage(page)
  await page.getByText('返回本地工作台').click()
  const trigger = page.getByRole('button', { name: '当前项目', exact: true })
  await expect(trigger).toContainText('本地集合')
  await expect(page.locator('#tree')).toContainText('获取订单详情')
  await page.goto('/login')
  await page.locator('[autocomplete=username]').fill(user.username)
  await page.locator('[autocomplete=current-password]').fill('test-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(trigger).toContainText('测试项目')
  await page.reload()
  await expect(trigger).toContainText('测试项目')
  await expect(page.locator('#tree')).not.toContainText('获取订单详情')
  await trigger.click()
  await expect(page.getByRole('group', { name: '数据源上下文' })).toHaveCount(0)
  await page.goto('/settings')
  await page.getByRole('button', { name: '退出登录', exact: true }).click()
  await expect(trigger).toContainText('本地集合')
  await expect(page.locator('#tree')).toContainText('获取订单详情')
})

test('检查连接有明确结果，断线时清除旧版本信息，恢复后仍未登录', async ({ page }) => {
  const state = await loginPage(page)
  const details = page.getByRole('button', { name: '服务已连接 · 未登录' })
  await expect(page.getByText(/服务端 test/)).toBeHidden()
  await details.click()
  await expect(page.getByText(/服务端 test/)).toBeVisible()
  const check = page.getByRole('button', { name: '检查连接' })
  state.service = false
  await check.click()
  await expect(page.getByText('服务连接失败')).toBeVisible()
  await expect(page.getByText(/服务端 test/)).toHaveCount(0)
  state.service = true
  await check.click()
  await expect(page.getByText(/检查通过.*ms/)).toBeVisible()
  await expect(page.getByText('服务已连接 · 未登录')).toBeVisible()
  expect(state.submitted).toBe(0)
})

test('窄屏可切换登录与注册，密码可见状态独立且提交后隐藏', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 812 })
  const state = await loginPage(page)
  const password = page.getByLabel('密码', { exact: true })
  await password.fill('test-only')
  await page.getByRole('button', { name: '显示密码' }).click()
  await expect(password).toHaveAttribute('type', 'text')
  await page.getByRole('button', { name: '注册账号' }).click()
  await expect(password).toHaveAttribute('type', 'password')
  await expect(password).toHaveValue('')
  await page.getByLabel('用户名').fill('fixture-test')
  await password.fill('test-only')
  const confirm = page.getByLabel('确认密码', { exact: true })
  await confirm.fill('different')
  await page.getByRole('button', { name: '显示确认密码' }).click()
  await expect(confirm).toHaveAttribute('type', 'text')
  await expect(password).toHaveAttribute('type', 'password')
  await page.getByRole('button', { name: '注册并登录' }).click()
  await expect(page.getByRole('alert')).toContainText('两次输入的密码不一致')
  await expect(confirm).toHaveAttribute('type', 'password')
  await page.getByRole('button', { name: '返回登录' }).click()
  await expect(page.getByRole('alert')).toHaveCount(0)
  await expect(password).toHaveValue('')
  expect(state.submitted).toBe(0)
})

test('自动填充后提交、会话恢复和退出', async ({ page }) => {
  const state = await loginPage(page)
  await page.locator('[autocomplete=username]').evaluate((el: HTMLInputElement) => {
    el.value = 'fixture'
  })
  await page.locator('[autocomplete=current-password]').evaluate((el: HTMLInputElement) => {
    el.value = 'test-only'
  })
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(/\/api$/)
  expect(state.submitted).toBe(1)
  await page.goto('/login')
  await expect(page.getByText('当前已登录')).toBeVisible()
  await page.getByRole('button', { name: '退出登录' }).click()
  await expect(page.getByText('服务已连接 · 未登录')).toBeVisible()
})

test('区分登录拒绝与登录后会话丢失，失败保留表单并允许重试', async ({ page }) => {
  const state = await loginPage(page)
  state.login = 401
  await page.locator('[autocomplete=username]').fill(user.username)
  const password = page.locator('[autocomplete=current-password]')
  await password.fill('test-only')
  await password.press('Enter')
  await expect(page.getByRole('alert')).toContainText('用户名或密码不正确')
  state.login = 200
  state.keepSession = false
  await password.press('Enter')
  await expect(page.getByRole('alert')).toContainText('会话未生效')
  await expect(page).toHaveURL(/\/login$/)
  expect(state.submitted).toBe(2)
})
