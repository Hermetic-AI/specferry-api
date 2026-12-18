import type { Page } from '@playwright/test'

/** 调试器专项场景从项目默认清单进入目标接口。 */
export async function enterDebug(page: Page, name = '获取订单详情') {
  await page
    .getByRole('region', { name: '接口清单' })
    .getByRole('button', { name: '调试 ' + name, exact: true })
    .click()
}
