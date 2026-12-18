import { desktop, onlineProject } from './runtime'
import { enterDebug } from './enterDebug'
import { expect, test, type Page } from '@playwright/test'

/**
 * 产品优化验收冒烟（对应《SpecFerry 产品功能与体验优化报告》12 项）：
 * - P0·03 未登录不显示"已发布"，本地保存显示"已存本机"
 * - P0·01 运行确认框展示变量环境与实际目标分组
 * - P1·06 导入页本地导入前置、HAR 显示"仅导入"
 * - P1·07 协议创建对话框 gRPC 分字段并预览目标
 * - P1·09 团队/同步页演示空间与个人工作区分离
 * - P2·10 全局搜索任务别名与无结果推荐
 * - P2·12 顶栏"接口调试"与独立"文档"入口
 */

async function waitAppReady(page: Page): Promise<void> {
  await page.waitForLoadState('domcontentloaded')
  await expect(page.locator('#app')).toBeVisible()
  await page
    .waitForFunction(() => !document.body.classList.contains('booting'), undefined, {
      timeout: 15000,
    })
    .catch(() => undefined)
}

async function openPalette(page: Page): Promise<void> {
  await page.getByRole('button', { name: '全局搜索' }).click()
  const input = page.getByPlaceholder('输入接口名称、路径或功能…')
  await expect(input).toBeVisible()
  await input.click()
}

test.beforeEach(async ({ page }, info) => {
  if (info.title.includes('顶栏展示')) await onlineProject(page)
  else await desktop(page)
})

test.describe('P0·03 状态标签', () => {
  test('未登录调试页标题区不显示"已发布"，本地保存态显示"已存本机"', async ({ page }) => {
    await page.goto('/api')
    await enterDebug(page)
    await waitAppReady(page)
    await expect(page.locator('#content')).not.toContainText('已发布')
    await expect(page.locator('#content')).toContainText('已存本机')
    await expect(page.locator('#content')).toContainText(/团队版本/)
    await expect(page.locator('#content')).toContainText(/成员文档/)
  })
})

test.describe('P2·12 导航改名', () => {
  test('顶栏展示"接口调试"，文档入口可达', async ({ page }) => {
    await page.goto('/api')
    await waitAppReady(page)
    await expect(page.getByRole('navigation', { name: '网页端导航' })).toContainText('接口调试')
    await page.getByRole('button', { name: '当前项目', exact: true }).click()
    await page
      .getByRole('navigation', { name: '项目菜单' })
      .getByRole('button', { name: '文档管理', exact: true })
      .click()
    await waitAppReady(page)
    await expect(page).toHaveURL(/\/docs$/)
    await expect(page.locator('#content')).toContainText(/文档/)
  })
})

test.describe('P1·09 演示空间', () => {
  test('团队页提供演示空间/个人工作区切换且演示数据常驻说明', async ({ page }) => {
    await page.goto('/team')
    await waitAppReady(page)
    await expect(page.locator('#content')).toContainText('演示空间')
    await expect(page.locator('#content')).toContainText('个人工作区')
    await expect(page.locator('#content')).toContainText(/演示数据|仅供演示/)
    await page.getByRole('button', { name: '个人工作区' }).click()
    await expect(page.locator('#content')).toContainText(/唯一成员|仅本机/)
  })

  test('同步页演示协作数据有显式标注', async ({ page }) => {
    await page.goto('/sync')
    await waitAppReady(page)
    await expect(page.locator('#content')).toContainText(/演示/)
  })
})

test.describe('P2·10 全局搜索', () => {
  test('HAR 关键词命中导入任务别名', async ({ page }) => {
    await page.goto('/api')
    await waitAppReady(page)
    await openPalette(page)
    await page.keyboard.type('har')
    await expect(page.locator('#app')).toContainText('导入 HAR')
  })

  test('无结果时给出可执行推荐', async ({ page }) => {
    await page.goto('/api')
    await waitAppReady(page)
    await openPalette(page)
    await page.keyboard.type('zzz_不存在的词')
    await expect(page.locator('#app')).toContainText('没有匹配结果')
    await expect(page.locator('#app')).toContainText('试试')
  })
})

test.describe('P1·06 导入页', () => {
  test('桌面端格式提示随操作和文件格式更新，HAR 仅支持导入', async ({
    page,
  }) => {
    await page.goto('/formats')
    await waitAppReady(page)
    const help = page.locator('.format-help')
    await expect(help.locator('summary')).toContainText('HAR')
    await expect(help.locator('summary')).not.toContainText('Markdown')
    await page.getByLabel('文件格式').selectOption('har')
    await help.locator('summary').click()
    await expect(help.locator('p')).toContainText('普通 HTTP 请求')
    await page.getByLabel('文件格式').selectOption('curl')
    await expect(help.locator('p')).toContainText('粘贴命令')
    await expect(page.locator('#importPanel')).toBeVisible()
    await expect(page.locator('#serverPanel')).toBeHidden()
    await page.locator('.flow-choice select').selectOption('export')
    await expect(page.locator('#exportPanel')).toBeVisible()
    await expect(help.locator('summary')).not.toContainText('HAR')
    await expect(help.locator('summary')).toContainText('Markdown')
    await expect(help.locator('p')).toBeHidden()
    await expect(page.locator('#serverPanel')).toBeHidden()
  })
})

test.describe('P1·07 协议创建', () => {
  test('新建协议对话框提供 gRPC 分字段表单与目标预览说明', async ({ page }) => {
    await page.goto('/catalog')
    await waitAppReady(page)
    await page.getByRole('button', { name: /新建协议/ }).click()
    const dialog = page.locator('[role="dialog"], .dialog, .modal').first()
    await expect(dialog).toBeVisible()
    await page.locator('#app').getByText('gRPC', { exact: false }).first().click()
    await expect(dialog).toContainText(/主机/)
    await expect(dialog).toContainText(/端口/)
    await expect(dialog).toContainText(/不与 HTTP 环境基址拼接|环境基址/)
  })
})

test.describe('P0·01 运行确认框', () => {
  test('集合运行确认框区分变量环境与实际目标', async ({ page }) => {
    await page.goto('/test')
    await waitAppReady(page)
    await page.getByRole('button', { name: /运行集合/ }).click()
    const dialog = page.locator('[role="dialog"], .dialog, .modal').first()
    await expect(dialog).toBeVisible()
    await expect(dialog).toContainText(/变量环境/)
    await expect(dialog).toContainText(/实际目标/)
    await dialog.getByRole('button', { name: /取消/ }).click()
  })
})
