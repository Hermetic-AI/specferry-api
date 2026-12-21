import { expect, test } from '@playwright/test'
import { enterDebug } from './enterDebug'
import { desktop } from './runtime'

// A retry must never capture the seeded credentials in screenshots or a trace.
test.use({ trace: 'off', screenshot: 'off', video: 'off' })
test('复制 cURL 与运行报告共用脱敏规则，保留方法与重复参数', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => {
    const marker = 'g1-' + crypto.randomUUID() + '+/'
    const check = (s: string) => !s.includes(marker) && !s.includes(encodeURIComponent(marker))
    const facts: Record<string, boolean> = {}
    Object.defineProperty(window, 'privacyFacts', { value: facts })
    Object.defineProperty(navigator, 'clipboard', {
      value: {
        writeText: async (value: string) => {
          facts.curl = check(value) && value.startsWith('curl -X GET ') &&
            value.includes('Authorization: Bearer {{SECRET}}') &&
            value.includes('tag=red&tag=blue') && value.includes('X-Note: keep')
        },
      },
    })
    // Inspect the actual exported Blob without saving a potentially unsafe artifact.
    const blobs = new Map<string, Blob>()
    const create = URL.createObjectURL.bind(URL)
    URL.createObjectURL = (data) => {
      const url = create(data)
      if (data instanceof Blob) blobs.set(url, data)
      return url
    }
    const click = HTMLAnchorElement.prototype.click
    HTMLAnchorElement.prototype.click = function () {
      const blob = blobs.get(this.href)
      if (!blob || !/^specferry-(run|junit)-/.test(this.download)) return click.call(this)
      const format = this.download.endsWith('.json') ? 'json' : 'xml'
      void blob.text().then(s => {
        facts[format] = check(s) && s.includes('Privacy demo') && s.includes('GET')
      })
    }
    const item = {
      id: 'privacy', name: 'Privacy demo', g: 0, m: 'GET', auth: 'Bearer Token', token: marker,
      url: 'http://127.0.0.1:1/never?token=' + encodeURIComponent(marker),
      params: [['tag', 'red', 'Query', ''], ['tag', 'blue', 'Query', '']],
      headers: [['X-Note', 'keep', '', ''], ['X-Client-Secret', marker, '', '']],
      body: '', examples: [],
      assertRules: [{ id: 'private', type: 'header', expr: 'X-Secret', expected: marker, op: 'eq', enabled: true }],
    }
    localStorage.setItem('specferry.workbench.v1', JSON.stringify({
      items: [item], current: 0, opened: [0], stars: [], history: [], closed: [],
    }))
  })
  const facts = () => page.evaluate(() =>
    (window as unknown as { privacyFacts: Record<string, boolean> }).privacyFacts,
  )
  await page.goto('/api')
  await enterDebug(page, 'Privacy demo')
  await page.getByRole('button', { name: '发送选项' }).click()
  await page.getByText('复制 cURL', { exact: true }).click()
  expect(await facts()).toEqual({ curl: true })
  await page.goto('/test')
  await page.locator('select[title^="模式"]').selectOption('sim')
  await page.getByRole('button', { name: '全选', exact: true }).click()
  await page.getByRole('button', { name: '运行集合', exact: true }).click()
  await page.locator('.runConfirm button.primary').click()
  await page.getByRole('button', { name: '导出 JSON', exact: true }).click()
  await page.getByRole('button', { name: '导出 JUnit', exact: true }).click()
  await expect.poll(facts).toEqual({ json: true, xml: true })
})
