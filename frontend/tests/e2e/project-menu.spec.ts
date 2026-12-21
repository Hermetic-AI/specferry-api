import { desktop, workbench } from './runtime'
import { expect, test } from '@playwright/test'

const destinations = {
  自动化测试: 'test',
  文档管理: 'docs',
  版本与同步: 'sync',
  请求历史: 'history',
  导入与导出: 'formats',
  环境变量: 'envs',
  团队与权限: 'team',
  项目设置: 'settings',
}

for (const shell of ['web', 'desk']) {
  test(shell + ' 项目菜单保留快捷工具，空间与项目可直接打开', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/api?shell=' + shell)
    const trigger = page.getByRole('button', { name: '当前项目', exact: true })
    const menu = page.getByRole('navigation', { name: '项目菜单' })
    await expect(trigger).toHaveCount(1)
    const primary = page.locator(shell === 'web' ? '.webnav button' : '#rail .railbtn')
    await expect(primary).toHaveCount(shell === 'web' ? 6 : 4)
    const canvas = page.locator(shell === 'web' ? '.webnav' : '#rail').getByRole('button',{name:'接口画布',exact:true})
    await expect(canvas).toBeVisible()
    await canvas.click()
    // 画布已并入测试页（P1·13）：导航到 /test?edit=canvas，画布工作台照常可用
    await expect(page).toHaveURL(/\/test\?edit=canvas/)
    await expect(page.locator('.wb-stage')).toBeVisible()
    await expect(page.locator('#top').getByRole('button', { name: '文档管理', exact: true })).toBeVisible()
    await expect(page.getByRole('button',{name:'空间与项目',exact:true})).toBeVisible()
    for (const [name, path] of Object.entries(destinations)) {
      const urlPattern = path === 'canvas' ? '/test\\?edit=canvas$' : '/' + path + '$'
      await trigger.click()
      await expect(menu.locator('.groups button')).toHaveCount(8)
      await expect(menu.getByRole('group', { name: '数据源上下文' })).toHaveCount(0)
      await menu.getByRole('button', { name, exact: true }).click()
      await expect(page).toHaveURL(new RegExp(urlPattern))
      await expect(menu).toBeHidden()
    }
    await expect(page.locator('#side')).toHaveCount(0)
    for (const width of [1024, 768, 390, 320]) {
      await page.setViewportSize({ width, height: 610 })
      await trigger.click()
      await expect(menu.locator('[aria-current="page"]')).toHaveText('项目设置')
      await expect(menu).toBeInViewport({ ratio: 0.99 })
      await expect(trigger).toBeInViewport({ ratio: 0.99 })
      await page.keyboard.press('Escape')
      await expect(menu).toBeHidden()
    }
  })
}

test('开发者只看到有权限的工具和管理项', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => sessionStorage.setItem('specferry.previewRole', '开发者'))
  await page.goto('/api')
  await page.getByRole('button', { name: '当前项目', exact: true }).click()
  const menu = page.getByRole('navigation', { name: '项目菜单' })
  await expect(menu.getByRole('button')).toHaveCount(5)
  await expect(menu).not.toContainText(/团队与权限|项目设置|环境变量/)
})
