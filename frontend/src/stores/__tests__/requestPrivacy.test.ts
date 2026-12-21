import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { execute } from '@/exec'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useWorkspace } from '@/stores/workspace'
import { exportSpecFerry } from '@/formats/specferry'
import { exportPostmanEnv } from '@/formats/postman'
import { sanitizeLocalBackup } from '@/vars/sanitize'
import { requestPrivacy } from '@/vars/requestPrivacy'
import { createApis, type ApiItem } from '@/mocks/apis'

vi.mock('@/exec', async (original) => ({
  ...await original<typeof import('@/exec')>(),
  execute: vi.fn(),
}))

// Never print the command, history, marker or any derived value, even on failure.
const marker = (n: number) => 'fixture-' + n + '-A +/z'
const credentials = [
  ...Array.from({ length: 20 }, (_, i) => marker(i)),
  btoa(marker(1) + ':' + marker(2)),
]
function clean(value: unknown) {
  const text = JSON.stringify(value)
  const leaked = credentials.some((s) =>
    [s, encodeURIComponent(s), encodeURIComponent(s).replaceAll('%20', '+')].some(v => text.includes(v)),
  )
  expect(leaked).toBe(false)
}
let clipboard = ''
beforeEach(() => {
  clipboard = ''
  vi.stubGlobal('navigator', { clipboard: { writeText: async (value: string) => { clipboard = value } } })
  localStorage.clear()
  setActivePinia(createPinia())
})
afterEach(() => { vi.unstubAllGlobals() })

function fixture(extra: Partial<ApiItem> = {}): ApiItem {
  return {
    ...createApis()[0]!, m: 'PATCH', auth: '无需认证', token: '', headers: [], params: [],
    bodyType: 'none', body: '', url: 'http://127.0.0.1/items', pre: '', post: '', assert: '',
    ...extra,
  }
}

describe('share request privacy', () => {
  const variants: [string, Partial<ApiItem>][] = [
    ['Bearer', { auth: 'Bearer Token', token: marker(0) }],
    ['Basic', { auth: 'Basic Auth', authConfig: { username: marker(1), password: marker(2) } }],
    ['custom header', { auth: 'API Key', authConfig: { apiKeyName: 'X-Custom-ID', apiKeyValue: marker(3) } }],
    ['custom query', { auth: 'API Key', authConfig: { apiKeyIn: 'query', apiKeyName: 'custom.id', apiKeyValue: marker(4) } }],
    ['Cookie', { params: [['sid', marker(5), 'Cookie', '']], headers: [['Cookie', 'lang=' + marker(6), '', '']] }],
    ['sensitive headers', { headers: [['X-Client-Secret', marker(7), '', ''], ['X-Signature', marker(8), '', '']] }],
    ['JSON', { bodyType: 'json', body: JSON.stringify({ list: [{ password: marker(9), normal: 'keep' }] }) }],
    ['form', { bodyType: 'form-urlencoded', bodyFields: [['api_key', marker(10), 'text', '']] }],
    ['URL', { url: 'http://user:' + encodeURIComponent(marker(11)) + '@127.0.0.1/?token=' + encodeURIComponent(marker(12)) }],
  ]
  it.each(variants)('does not copy %s in local or online stores', (_name, extra) => {
    for (const store of [useApis(), useOnlineApis()]) {
      store.items = [fixture(extra)]
      const original = JSON.stringify(store.item())
      clipboard = ''
      store.copyCurl()
      clean(clipboard)
      expect(clipboard.startsWith('curl -X PATCH ')).toBe(true)
      expect(JSON.stringify(store.item()) === original).toBe(true)
    }
  })

  it('keeps ordinary and repeated query values in order, quote escaping, body structure and disables unchecked fields', () => {
    const store = useApis()
    const project = useProject()
    project.globalVars = [
      { key: 'opaque', value: '{{source}}', secret: true, note: '' },
      { key: 'source', value: marker(13), note: '' },
      { key: 'accessToken', value: marker(14), note: '' },
    ]
    store.items = [fixture({
      url: 'http://127.0.0.1/test?first=yes#fragment',
      params: [['tag', 'red', 'Query', ''], ['tag', 'skip', 'Query', '', true], ['tag', 'blue', 'Query', ''], ['user', '{{opaque}}', 'Query', '']],
      headers: [['X-Note', "it's ok", '', '']],
      bodyType: 'json', body: '{"nested":[{"password":"{{accessToken}}","ordinary":"keep"}],"alias":"{{opaque}}"}',
    })]
    store.copyCurl()
    clean(clipboard)
    expect(clipboard.includes('?first=yes&tag=red&tag=blue&user=')).toBe(true)
    expect(clipboard.includes('skip')).toBe(false)
    expect(clipboard.includes("X-Note: it'\\''s ok")).toBe(true)
    expect(clipboard.includes('"ordinary":"keep"')).toBe(true)
    expect(clipboard.includes('password')).toBe(true)
  })

  it.each(['multipart', 'binary'] as const)('makes %s file loss explicit without copying a local path', (bodyType) => {
    const store = useApis()
    store.items = [fixture({
      bodyType, bodyFields: [['upload', 'file:' + marker(15), 'file', ''], ['note', 'keep', 'text', '']],
    })]
    store.copyCurl()
    clean(clipboard)
    expect(clipboard.includes('FILE')).toBe(true)
    if (bodyType === 'multipart') expect(clipboard.includes('note=keep')).toBe(true)
  })

  it('captures safe original and final URLs, redirect hops and failed assertions even after settings change', async () => {
    const store = useApis()
    store.items = [fixture({
      auth: 'API Key', authConfig: { apiKeyIn: 'query', apiKeyName: 'ticket', apiKeyValue: marker(3) },
      headers: [['Authorization', 'Bearer ' + marker(0), '', '']],
      assertRules: [{ type: 'header', expr: 'X-Token', op: 'eq', expected: 'missing', id: 's', enabled: true }],
    })]
    store.setExecMode('browser')
    store.historyList = []
    const finalUrl = 'http://127.0.0.1/?ticket=' + encodeURIComponent(marker(16)) + '&page=2'
    const location = '/next?token=' + encodeURIComponent(marker(17))
    vi.mocked(execute).mockResolvedValueOnce({
      ok: false, status: 401, headers: [['X-Token', marker(19)]], bodySize: 0, events: [],
      timing: { total: 1, dns: null, tcp: null, tls: null, wait: null, download: null },
      error: { phase: 'network', message: 'Bearer ' + marker(0) },
      finalUrl, redirects: [{ url: finalUrl, method: 'PATCH', status: 302, location }],
    })
    store.send()
    store.item().authConfig = {}
    await vi.waitFor(() => expect(store.historyList.length).toBe(1))
    expect(vi.mocked(execute).mock.calls[0]?.[2].url.includes(encodeURIComponent(marker(3)))).toBe(true)
    clean(store.historyList)
    expect(store.historyList[0]?.[4]?.finalUrl?.includes('page=2')).toBe(true)
    expect(store.historyList[0]?.[4]?.redirects?.[0]?.method).toBe('PATCH')
  })

  it('cleans exports and legacy history without mutating originals', () => {
    const api = fixture({
      auth: 'API Key', authConfig: { apiKeyIn: 'query', apiKeyName: 'ticket', apiKeyValue: marker(3) },
      url: 'http://127.0.0.1/?ticket=' + encodeURIComponent(marker(4)),
      headers: [['X-Signature', marker(5), '', '']],
      params: [['ticket', marker(6), 'Query', '']],
      assertRules: [{ type: 'header', expr: 'X-Token', op: 'eq', expected: marker(18), id: 't', enabled: true }],
      bodyType: 'json', body: JSON.stringify({ password: marker(7), tag: 'keep' }),
    })
    const project = useProject()
    project.envs = [{ id: 'test', name: 'test', vars: [{ key: 'accessToken', value: marker(8), note: '' }] }]
    const shared = exportSpecFerry([api], project.envs)
    clean(shared)
    useApis().items = [api]
    clean(useApis().curlTemplate())
    expect(shared.includes('ticket') && shared.includes('keep')).toBe(true)
    clean(project.exportEnvsJson())
    clean(exportPostmanEnv(project.envs[0]!))
    const original = {
      'workbench.v1': {
        items: [api],
        history: [[0, '', 1, 0, { apiId: api.id, finalUrl: '/?ticket=' + marker(9), redirects: [{ location: '/?password=' + marker(10) }] }]],
      },
    }
    clean(sanitizeLocalBackup(original))
    expect(api.params[0]?.[1] === marker(6)).toBe(true)
  })

  it('masks desktop workspace exports from both memory and disk without synchronizing changes', async () => {
    const store = useApis()
    const workspace = useWorkspace()
    const api = fixture({ auth: 'Bearer Token', token: marker(1) })
    const envs = [{ id: 't', name: 'Test', vars: [{ key: 'baseUrl', value: 'http://127.0.0.1/?token=' + marker(3) }] }]
    store.items = [api]
    useProject().envs = envs
    useProject().globalVars = [{ key: 'secretId', value: marker(5) }]
    const sync = vi.fn()
    workspace.root = 'fixture'
    workspace.activeCollectionId = 'local'
    vi.stubGlobal('specferry', {
      isDesktop: true, workspace: { sync, load: async () => ({
        status: 'valid', root: 'fixture', manifest: { version: 2, activeCollectionId: 'local',
          collections: [{ id: 'local', name: 'local' }, { id: 'other', name: 'other' }] },
        files: [
          { path: 'collections/other.json', content: JSON.stringify({ apis: [api] }) },
          { path: 'environments/other.json', content: JSON.stringify({ envs }) },
        ],
      }) },
    })
    for (const id of ['local', 'other']) {
      const exported = await workspace.exportCollectionJson(id)
      clean(exported)
      const parsed = JSON.parse(exported)
      expect(parsed.redacted).toBe(true)
      expect(parsed.apis[0].auth === 'Bearer Token').toBe(true)
    }
    expect(sync).not.toHaveBeenCalled()
    expect(store.item().token === marker(1)).toBe(true)
  })

  it('keeps cookie names and ordinary JSON keys, hides credential aliases, XML and malformed JSON', () => {
    const store = useApis()
    store.items = [fixture({
      params: [['sid', marker(8), 'Cookie', ''], ['user', 'keep', 'Query', '']],
      auth: 'Basic Auth', authConfig: { username: 'user', password: marker(0) },
      bodyType: 'json', body: '{"user":"keep","password":"' + marker(0) + '"}',
    })]
    store.copyCurl()
    clean(clipboard)
    expect(clipboard.includes('sid={{SECRET}}') && clipboard.includes('user=keep') && clipboard.includes('"user":"keep"')).toBe(true)
    for (const body of ['<secret>' + marker(8) + '</secret>', '{"token":"' + marker(8)]) {
      store.items = [fixture({ bodyType: 'text', body })]
      store.copyCurl()
      clean(clipboard)
      clean(exportSpecFerry(store.items))
    }
  })

  it.each(['raw', 'encoded', 'double', 'deep'])('protects %s nested URLs, including history and download context', async depth => {
    const store = useApis()
    let next = '/callback?token=' + encodeURIComponent(marker(1))
    const n = { raw: 0, encoded: 1, double: 2, deep: 8 }[depth]!
    for (let i = 0; i < n; i++) next = encodeURIComponent(next)
    const url = 'http://127.0.0.1/?next=' + next + '&tag=red&tag=blue'
    store.items = [fixture({ url })]
    store.copyCurl()
    expect(clipboard.includes('fixture-')).toBe(false)
    expect(clipboard.includes('tag=red&tag=blue')).toBe(true)
    expect(exportSpecFerry(store.items).includes('fixture-')).toBe(false)
    expect(store.maskedUrlAt(0).includes('fixture-')).toBe(false)
    vi.mocked(execute).mockResolvedValueOnce({
      ok: true, status: 200, headers: [], events: [], finalUrl: url,
      timing: { total: 1, dns: null, tcp: null, tls: null, wait: null, download: null },
      redirects: [{ method: 'PATCH', status: 302, url, location: url }],
    })
    store.historyList = []
    store.setExecMode('browser')
    store.send()
    await vi.waitFor(() => expect(store.historyList.length).toBe(1))
    expect(JSON.stringify(store.historyList).includes('fixture-')).toBe(false)
  })

  it.each(['json', 'form-urlencoded', 'multipart'] as const)('protects URLs in headers, %s fields and response examples', bodyType => {
    const store = useApis()
    const url = 'http://127.0.0.1/?token=' + encodeURIComponent(marker(2)) + '&p=2'
    store.items = [fixture({
      headers: [['Referer', url, '', ''], ['X-Note', 'keep', '', '']],
      examples: [{
        id: 'e', name: 'demo', status: 302, statusText: '', body: JSON.stringify({ callback: url }),
        headers: [['Location', url], ['Link', '<' + url + '>; rel="next"']], sizeBytes: 1, elapsed: 1, savedAt: '',
      }],
      bodyType, body: JSON.stringify({ list: [{ callback: url }], note: 'ordinary' }),
      bodyFields: [['callback', url, 'text', ''], ['note', 'ordinary', 'text', '']],
    })]
    store.copyCurl()
    for (const output of [clipboard, exportSpecFerry(store.items)]) {
      expect(output.includes('fixture-')).toBe(false)
      expect(output.includes('ordinary') && output.includes('keep')).toBe(true)
    }
  })

  it('masks transitive secret aliases through cycles in all default environment exports', async () => {
    const project = useProject()
    project.envs = [{ id: 'test', name: 'Test', vars: [
      { key: 'opaque', secret: true, value: '{{alias}}' },
      { key: 'alias', value: '{{opaque}}-{{source}}' },
      { key: 'source', value: marker(12) },
      { key: 'ordinary', value: 'unchanged' },
    ] }]
    const workspace = useWorkspace()
    workspace.activeCollectionId = 'test'
    for (const text of [
      project.exportEnvsJson(), exportPostmanEnv(project.envs[0]!),
      exportSpecFerry([fixture()], project.envs), await workspace.exportCollectionJson('test'),
    ]) {
      clean(text)
      expect(text.includes('unchanged')).toBe(true)
    }
    expect(project.exportEnvsJson(true).includes(marker(12))).toBe(true)
  })

  it('does not replace a public host or path with a Basic username mask, but hides authentication echoes', () => {
    const store = useApis()
    const url = 'https://api.example.test/api/list'
    store.items = [fixture({ url, auth: 'Basic Auth', authConfig: { username: 'api', password: marker(2) } })]
    store.copyCurl()
    expect(clipboard.includes(url) && store.maskedUrlAt(0) === url).toBe(true)
    const privacy = requestPrivacy(store.buildRequestAt(0, 'http'), store.secretValuesAt(0))
    expect(privacy.text('authenticated as api').includes('api')).toBe(false)
    expect(privacy.text(url) === url).toBe(true)
  })

  it('preserves JSON integer literals beyond Number.MAX_SAFE_INTEGER', () => {
    const store = useApis()
    store.items = [fixture({ bodyType: 'json', body: '{"id":9007199254740993,"token":"' + marker(5) + '"}' })]
    store.copyCurl()
    for (const output of [clipboard, exportSpecFerry(store.items)]) {
      clean(output)
      expect(output.includes('9007199254740993')).toBe(true)
    }
  })
})
