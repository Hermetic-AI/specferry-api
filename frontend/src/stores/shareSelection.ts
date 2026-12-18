// 桌面端从本机文档发起登录时，仅在这一次跳转中保留已选接口的引用。
export const shareSelection: {
  pending?: { source: string; ids: string[]; title: string }
} = {}
