/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** 服务端 API 基础路径（开发态经 Vite proxy 转发到 apps:server） */
  readonly VITE_API_BASE_URL: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
