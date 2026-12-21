import router from '@/router'
import { useDataSource } from '@/stores/dataSource'
import { onlineActions } from './onlineActions'
import { useApis } from '@/stores/apis'
import { useUi } from '@/stores/ui'
import NewFolderModal from '@/components/domain/NewFolderModal.vue'
import type { PopItem } from '@/stores/ui'

export function openNewMenu(anchor: EventTarget | null | undefined): void {
  if (!(anchor instanceof Element)) return
  const ui = useUi()
  const apis = useApis()
  const online = useDataSource().mode.value === 'online'

  const items: PopItem[] = [
    { action: 'new:grp-api', label: '', heading: '新建' },
    { action: 'new:http', label: 'HTTP 接口', icon: 'globe', iconColor: '#3186ee' },
    { action: 'new:quick', label: '快捷请求', icon: 'zap', iconColor: '#16aa72' },
    { action: 'new:ws', label: 'WebSocket', icon: 'cable', iconColor: '#ef7735' },
    { action: 'new:socketio', label: 'Socket.IO', icon: 'zap', iconColor: '#d99c12' },
    { action: 'new:mcp', label: 'MCP 服务', icon: 'bot', iconColor: '#54637a' },
    { action: 'new:a2a', label: 'A2A 智能体', icon: 'workflow', iconColor: '#8661d6' },
    { action: 'new:sse', label: 'SSE 订阅', icon: 'radio', iconColor: '#119aa3' },
    { action: 'new:grp-desktop', label: '', heading: '桌面端协议' },
    { action: 'new:webhook', label: 'Webhook', icon: 'activity' },
    { action: 'new:grpc', label: 'gRPC', icon: 'boxes' },
    { action: 'new:dubbo', label: 'Dubbo', icon: 'layers' },
    { action: 'new:tcp', label: 'TCP（Socket）', icon: 'terminal' },
    { action: 'new:grp-doc', label: '', heading: '项目资源' },
    { action: 'new:folder', label: '接口目录', icon: 'folder' },
    { action: 'new:model', label: '数据模型', icon: 'braces' },
    { action: 'new:markdown', label: 'Markdown 文档', icon: 'text' },
    { action: 'new:grp-other', label: '', heading: '导入方式' },
    { action: 'new:import', label: '导入', icon: 'download', sub: 'Ctrl + O' },
    { action: 'new:curl', label: '导入 cURL', icon: 'terminal', sub: 'Ctrl + I' },
  ]

  const protocols = {
    'new:http': 'HTTP',
    'new:ws': 'WS',
    'new:sse': 'SSE',
    'new:mcp': 'MCP',
    'new:a2a': 'A2A',
    'new:socketio': 'SIO',
    'new:webhook': 'WEBHOOK',
    'new:grpc': 'GRPC',
    'new:dubbo': 'DUBBO',
    'new:tcp': 'TCP',
  } as const
  const localOnly = new Set(['new:quick', 'new:model', 'new:markdown'])
  ui.openPop(online ? items.filter((x) => !localOnly.has(x.action)) : items, anchor, {
    layout: 'create',
    keyboardTrigger: anchor instanceof HTMLElement ? anchor : undefined,
    onAction: (action) => {
      const kind = protocols[action as keyof typeof protocols]
      if (kind) return online ? onlineActions().edit(undefined, '', kind) : apis.addItem(kind)
      switch (action) {
        case 'new:quick':
          return apis.addQuick()
        case 'new:model':
          void router.push('/models')
          return
        case 'new:markdown':
          void router.push('/docs')
          return
        case 'new:folder':
          if (online) return onlineActions().folder()
          ui.openModal({ title: '新建接口目录', component: NewFolderModal })
          return
        case 'new:import':
          void router.push(online ? '/formats?target=online' : '/formats?anchor=import')
          return
        case 'new:curl':
          if (online) return onlineActions().edit(undefined, '', 'HTTP', true)
          void router.push('/formats?anchor=import&import=curl')
      }
    },
  })
}
