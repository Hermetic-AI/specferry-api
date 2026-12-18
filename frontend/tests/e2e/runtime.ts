import { objectDigest, rootDigest } from '../../src/utils/merge3'
import type { Page } from '@playwright/test'
import { createApis, groups } from '../../src/mocks/apis'

// 模拟 Electron 预加载桥接。页面仍走实际的桌面路由、会话恢复和工作区逻辑。
export async function desktop(page: Page, connected = false) {
  await page.addInitScript((connected) => {
    if (location.pathname === '/share') return
    if (!location.hash.startsWith('#/'))
      history.replaceState(null, '', '/#' + location.pathname + location.search)
    const noop = () => () => {}
    Object.defineProperty(window, 'specferry', {
      value: {
        isDesktop: true,
        secrets: { available: async () => false },
        app: { onMenu: noop, onDeepLink: noop },
        workspace: { recent: async () => [], onChanged: noop },
        mock: { onRequest: noop, status: async () => ({ running: false }) },
        platform: {
          info: async () => ({
            configured: connected,
            baseUrl: connected ? location.origin + '/api' : '',
          }),
          cancel: async () => {},
          async request(req: {
            method: string
            path: string
            headers: [string, string][]
            bodyText?: string
          }) {
            if (!connected) throw new Error('未配置团队服务')
            // 与主进程一致，为当前测试会话的写请求提供同源 CSRF 保护。
            if (req.method !== 'GET' && req.path !== '/v1/auth/login') {
              await fetch('/dev-api/v1/meta')
              const csrf = document.cookie.split('; ').find((c) => c.startsWith('XSRF-TOKEN='))
              if (csrf) req.headers.push(['X-XSRF-TOKEN', decodeURIComponent(csrf.slice(11))])
            }
            const result = await fetch('/dev-api' + req.path, {
              method: req.method,
              headers: req.headers,
              body: req.bodyText,
            })
            return {
              ok: result.ok,
              status: result.status,
              statusText: result.statusText,
              headers: Array.from(result.headers.entries()),
              bodyText: await result.text(),
            }
          },
        },
      },
    })
  }, connected)
}

export async function onlineProject(page: Page) {
  const projectId = 'online',
    lineId = 'main'
  const objects = [
    ...groups.map((name, i) => ({ id: 'folder-' + i, kind: 'folder', name })),
    ...createApis().map((item, i) => ({
      id: 'operation-' + i,
      kind: 'operation',
      parentId: 'folder-' + item.g,
      manual: { summary: item.name },
      contract: {
        method: item.m,
        path: item.url
          .replace('{{baseUrl}}', '')
          .split('?')[0]!
          .replace(/\{\{(\w+)\}\}/g, '{$1}'),
        parameters: item.params.map(([name, , where, description]) => ({
          name,
          in: where.toLowerCase(),
          description,
          schema: { type: 'string' },
        })),
      },
    })),
  ]
  const rootHash = rootDigest(Object.fromEntries(objects.map((o) => [o.id, o])))
  const fixtures: Record<string, unknown> = {
    meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
    me: { userId: 'tester', username: 'tester', displayName: '测试员' },
    projects: [{ projectId, displayName: '线上订单', workspaceId: 'w', slug: 'orders' }],
    lines: [{ lineId, name: 'main', rev: 1, rootHash }],
    capabilities: {
      projectId,
      actions: [
        'contract.read',
        'contract.write',
        'manual.write',
        'docs.publish',
        'project.export',
        'project.sync',
        'member.manage',
      ],
    },
    snapshot: {
      projectId,
      lineId,
      rev: 1,
      rootHash,
      objects: objects.map((object) => ({ object, digest: objectDigest(object) })),
    },
  }
  await page.route('**/v1/**', (r) =>
    r.fulfill({
      json: fixtures[new URL(r.request().url()).pathname.split('/').pop()!] ?? [],
    }),
  )
}

export async function workbench(page: Page, shell: string) {
  if (shell === 'desk') await desktop(page)
  else await onlineProject(page)
}
