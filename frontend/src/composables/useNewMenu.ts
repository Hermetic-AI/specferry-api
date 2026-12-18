/**
 * 「新建」菜单（Apifox 风格）：接口类 / 文档与目录 / 其他 三组入口。
 * 已实化：HTTP 接口、快捷请求、WebSocket、SSE、MCP、A2A、Socket.IO、Webhook、gRPC、
 *         Dubbo、TCP(Socket)、数据模型、Markdown 文档、接口目录、导入、导入 cURL。
 * 明确标注计划中：其他类型接口、模块、AI 维护。
 */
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
  const online = useDataSource().mode.value==='online'

  const planned = (label: string): string => {
    ui.toast(label + ' · 计划中，当前版本尚未支持')
    return ''
  }

  const items: PopItem[] = [
    { action: 'new:grp-api', label: '', heading: '接口' },
    { action: 'new:http', label: 'HTTP 接口', icon: 'globe' },
    { action: 'new:curl', label: '导入 cURL', icon: 'terminal', sub: 'Ctrl + I' },
    { action: 'new:quick', label: '快捷请求', icon: 'zap', sub: '会话级临时标签页，保存后写入集合' },
    { action: 'new:ws', label: 'WebSocket', icon: 'cable' },
    { action: 'new:sse', label: 'SSE 订阅', icon: 'radio' },
    { action: 'new:mcp', label: 'MCP 服务', icon: 'bot' },
    { action: 'new:a2a', label: 'A2A 智能体', icon: 'workflow' },
    { action: 'new:socketio', label: 'Socket.IO', icon: 'zap' },
    { action: 'new:webhook', label: 'Webhook', icon: 'activity', sub: '桌面端本地监听' },
    { action: 'new:grpc', label: 'gRPC', icon: 'boxes', sub: '桌面端 · Proto' },
    { action: 'new:dubbo', label: 'Dubbo', icon: 'layers', sub: '桌面端 · Telnet 泛化' },
    { action: 'new:tcp', label: 'TCP（Socket）', icon: 'terminal', sub: '桌面端' },
    { action: 'new:other', label: '其他类型接口', icon: 'ellipsis', sub: '计划中' },
    { action: 'new:grp-doc', label: '', heading: '文档与目录' },
    { action: 'new:model', label: '数据模型', icon: 'braces' },
    { action: 'new:markdown', label: 'Markdown 文档', icon: 'text' },
    { action: 'new:folder', label: '接口目录', icon: 'folder' },
    { action: 'new:module', label: '模块', icon: 'boxes', sub: '计划中（当前为单集合）' },
    { action: 'new:grp-other', label: '', heading: '其他' },
    { action: 'new:import', label: '导入', icon: 'download', sub: 'Ctrl + O' },
    { action: 'new:aimaintain', label: 'AI 自动维护接口和测试', icon: 'bot', sub: '计划中' },
  ]

  const protocols = {
    'new:http': 'HTTP', 'new:ws': 'WS', 'new:sse': 'SSE', 'new:mcp': 'MCP',
    'new:a2a': 'A2A', 'new:socketio': 'SIO', 'new:webhook': 'WEBHOOK',
    'new:grpc': 'GRPC', 'new:dubbo': 'DUBBO', 'new:tcp': 'TCP',
  } as const
  const supported=['new:grp-api', ...Object.keys(protocols),'new:folder','new:import','new:curl']
  ui.openPop(online?items.filter(x=>supported.includes(x.action??'')):items, anchor, {
    onAction: (action) => {
      if(online){
        if(action==='new:curl')return onlineActions().edit(undefined, '', 'HTTP', true)
        const kind = protocols[action as keyof typeof protocols]
        if (kind) return onlineActions().edit(undefined, '', kind)
        if(action==='new:folder')return onlineActions().folder()
        if(action==='new:import')void router.push('/formats?target=online')
        return
      }
      switch (action) {
        case 'new:http':
          return apis.addItem('HTTP')
        case 'new:quick':
          return apis.addQuick()
        case 'new:ws':
          return apis.addItem('WS')
        case 'new:sse':
          return apis.addItem('SSE')
        case 'new:mcp':
          return apis.addItem('MCP')
        case 'new:a2a':
          return apis.addItem('A2A')
        case 'new:socketio':
          return apis.addItem('SIO')
        case 'new:webhook':
          return apis.addItem('WEBHOOK')
        case 'new:grpc':
          return apis.addItem('GRPC')
        case 'new:dubbo':
          return apis.addItem('DUBBO')
        case 'new:tcp':
          return apis.addItem('TCP')
        case 'new:model':
          void router.push('/models')
          return
        case 'new:markdown':
          void router.push('/docs')
          return
        case 'new:folder':
          ui.openModal({ title: '新建接口目录', component: NewFolderModal })
          return
        case 'new:import':
          void router.push('/formats?anchor=import')
          return
        case 'new:curl':
          void router.push('/formats?anchor=import&import=curl')
          return
        default: {
          const label = items.find((it) => it.action === action)?.label ?? '该功能'
          planned(label)
        }
      }
    },
  })
}
