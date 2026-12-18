import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router, {
  isChunkLoadError,
  lazyLoadErrorState,
  reloadLazyLoadApp,
  reportLazyLoadError,
  retryLazyLoad,
} from './router'
import LazyLoadError from '@/components/feedback/LazyLoadError.vue'

const app = createApp(App)

app.use(createPinia())
app.use(router)

// F17：组件内动态 import 等非路由导航触发的 chunk 失败也进入全局恢复页
app.config.errorHandler = (error, _instance, info) => {
  console.error('[app] 未捕获错误（' + info + '）', error)
  if (isChunkLoadError(error)) {
    reportLazyLoadError(error, router.currentRoute.value.fullPath)
  }
}
window.addEventListener('unhandledrejection', (event) => {
  if (isChunkLoadError(event.reason)) {
    console.error('[app] 未处理的懒加载失败', event.reason)
    reportLazyLoadError(event.reason, router.currentRoute.value.fullPath)
  }
})

// F17：独立挂载懒加载失败恢复页（不改 App.vue）；覆盖全屏，路由 chunk 加载失败时展示
const recoveryHost = document.createElement('div')
recoveryHost.id = 'lazy-load-recovery'
document.body.appendChild(recoveryHost)
createApp(LazyLoadError, {
  state: lazyLoadErrorState,
  onRetry: retryLazyLoad,
  onReload: reloadLazyLoadApp,
}).mount(recoveryHost)

app.mount('#app')
