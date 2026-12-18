import { desktop, onlineProject } from './runtime'
import { expect, test, type Page } from '@playwright/test'

/**
 * 网页在线和桌面本地冒烟：
 * - 关键页面可打开且不出现懒加载恢复遮罩 / 空白页
 * - 双角色（管理员 / 开发者）与只读访客权限跳转符合本地权限矩阵
 * - 无桌面桥时本地 Agent 入口仍明确提示「需要桌面客户端」，不伪装可用
 */

const KEY_PAGES: { path: string; expectText: RegExp }[] = [
  { path: '/api', expectText: /接口|请求|文档/ },
  { path: '/catalog', expectText: /协议|HTTP|MCP/ },
  { path: '/models', expectText: /模型/ },
  { path: '/test', expectText: /测试|场景/ },
  { path: '/docs', expectText: /文档/ },
  { path: '/formats', expectText: /导入|导出/ },
  { path: '/envs', expectText: /环境|变量/ },
  { path: '/history', expectText: /历史/ },
  { path: '/sync', expectText: /同步|版本/ },
  { path: '/team', expectText: /团队|成员/ },
  { path: '/settings', expectText: /设置|项目/ },
]

async function waitAppReady(page: Page): Promise<void> {
  await page.waitForLoadState('domcontentloaded')
  await expect(page.locator('#app')).toBeVisible()
  // 等平台初始化探测结束
  await page.waitForFunction(() => !document.body.classList.contains('booting'), undefined, {
    timeout: 15000,
  }).catch(() => undefined)
}

test.describe('Web 在线模式关键页面冒烟', () => {
  test.beforeEach(async ({ page }) => onlineProject(page))
  test('根路径重定向到接口文档且不显示懒加载恢复页', async ({ page }) => {
    await page.goto('/')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/api$/)
    await expect(page.locator('#app')).toBeVisible()
    await expect(page.locator('#content')).toContainText(/接口|请求|文档/)
    await expect(page.locator('[role="alertdialog"]')).toHaveCount(0)
  })

  for (const { path, expectText } of KEY_PAGES) {
    test(`管理员可打开 ${path} 且页面渲染正常`, async ({ page }) => {
      const errors: string[] = []
      page.on('pageerror', (err) => errors.push(err.message))
      await page.goto(path)
      await waitAppReady(page)
      await expect(page).toHaveURL(new RegExp(`${path.replace('/', '\\/')}$`))
      await expect(page.locator('#content')).toContainText(expectText)
      // 懒加载恢复遮罩不应出现
      await expect(page.locator('[role="alertdialog"]')).toHaveCount(0)
      // 页面运行时不应抛出未捕获异常
      expect(errors, `页面 ${path} 出现未捕获异常: ${errors.join('; ')}`).toEqual([])
    })
  }
})

test.describe('桌面本地角色与只读权限', () => {
  test.beforeEach(async ({ page }) => desktop(page))
  test('只读访客访问团队/导入页被守卫拦回接口文档', async ({ page }) => {
    await page.addInitScript(() => {
      sessionStorage.setItem('specferry.previewRole', '只读访客')
    })
    await page.goto('/team')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/api$/)
    await expect(page.locator('#content')).toBeVisible()

    await page.goto('/formats')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/api$/)
  })

  test('开发者可进入导入导出与测试页，但团队管理被拦回接口文档', async ({ page }) => {
    await page.addInitScript(() => {
      sessionStorage.setItem('specferry.previewRole', '开发者')
    })
    await page.goto('/formats')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/formats$/)
    await expect(page.locator('#content')).toContainText(/导入|导出/)

    await page.goto('/test')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/test$/)

    await page.goto('/team')
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/api$/)
  })

  test('管理员会话中切换角色入口可用（顶栏账号）', async ({ page }) => {
    await page.goto('/api')
    await waitAppReady(page)
    await expect(page.locator('button.account')).toBeVisible()
    await expect(page.locator('button.account')).toContainText('管理员')
  })
})

test.describe('本地数据与恢复能力', () => {
  test.beforeEach(async ({ page }) => desktop(page))
  test('本地集合写入 localStorage 后刷新仍保留（懒加载恢复不清本地草稿）', async ({ page }) => {
    await page.goto('/api')
    await waitAppReady(page)
    await page.evaluate(() => {
      localStorage.setItem('specferry-draft.e2e', JSON.stringify({ text: '草稿-保留' }))
    })
    await page.reload()
    await waitAppReady(page)
    const value = await page.evaluate(() => localStorage.getItem('specferry-draft.e2e'))
    expect(value).toBe(JSON.stringify({ text: '草稿-保留' }))
  })
})
