import { brand } from '@/brand'
import '@/styles/base.less'
import { createApp } from 'vue'

// Public links use a fragment so the web server's page request never contains the token.
// Do not bootstrap the workbench, its session, router or workspace on a public visit.
if (/\/share\/?$/.test(location.pathname)) {
  document.title = '只读接口文档 · ' + brand.name
  void import('./views/docs/PublicDocs.vue').then(({ default: Reader }) =>
    createApp(Reader).mount('#app'),
  )
} else {
  void import('./workbench')
}
