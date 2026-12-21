import { expect, test } from '@playwright/test'
import { desktop, onlineProject } from './runtime'

test('保存个人信息后停留在项目页，刷新仍显示新资料，取消编辑不写入', async ({ page }) => {
  await onlineProject(page)
  const me = { userId: 'tester', username: 'tester', displayName: '???', avatar: 'portrait', email: '' }
  await page.route('**/v1/auth/me', r => r.fulfill({ json: me }))
  let writes = 0
  await page.route('**/v1/auth/profile', async r => {
    writes++
    expect(r.request().method()).toBe('PUT')
    expect(r.request().postDataJSON()).toEqual({
      expectedUserId: me.userId, displayName: '林知远', email: 'lin@example.com', avatar: 'blue',
    })
    if (writes === 1) {
      return r.fulfill({ status: 422, json: { code: 'VALIDATION_FAILED', message: '请检查个人信息' } })
    }
    Object.assign(me, { displayName: '林知远', email: 'lin@example.com', avatar: 'blue' })
    return r.fulfill({ json: me })
  })
  const account = page.locator('#top .account')
  const dialog = page.getByRole('dialog', { name: '个人信息' })
  const open = async () => {
    await account.click()
    await page.getByRole('button', { name: '个人信息' }).click()
  }
  await page.goto('/projects')
  await expect(account).toContainText('tester')
  await open()
  await dialog.getByLabel('显示名').fill('  林知远  ')
  await dialog.getByLabel('联系邮箱').fill('lin@example.com')
  await dialog.getByRole('radio', { name: '蓝色' }).check()
  const save = dialog.getByRole('button', { name: '保存修改' })
  await save.click()
  await expect(dialog.getByRole('alert')).toContainText('请检查个人信息')
  await expect(account).toContainText('tester')
  await save.click()
  await expect(dialog).toHaveCount(0)
  await expect(account).toContainText('林知远')
  await expect(page).toHaveURL(/\/projects$/)
  await page.reload()
  await expect(account).toContainText('林知远')
  await page.setViewportSize({ width: 375, height: 812 })
  await open()
  await expect(dialog.getByLabel('联系邮箱')).toHaveValue('lin@example.com')
  await expect(dialog.getByRole('radio', { name: '蓝色' })).toBeChecked()
  await expect(save).toBeDisabled()
  await dialog.getByLabel('显示名').fill('未保存')
  await dialog.getByRole('button', { name: '取消' }).click()
  await open()
  await expect(dialog.getByLabel('显示名')).toHaveValue('林知远')
  expect(writes).toBe(2)
})

test('离线桌面模式不显示在线个人信息入口', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  await page.locator('#top .account').click()
  await expect(page.getByText('登录平台（在线协作）')).toBeVisible()
  await expect(page.getByRole('button', { name: '个人信息' })).toHaveCount(0)
})
