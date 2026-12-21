/** vite.config.ts 在构建期从 branding.local/brand.json 注入；未配置品牌时为 null */
interface BrandConfig {
  name: string
  fullName?: string
  slogan?: string
  sloganNote?: string
  copyright?: string
  logo: string
  logoLight: string
  lockup?: string
  lockupLight?: string
  scene?: string
  theme?: Record<string, string>
}

const custom = import.meta.env.VITE_PRODUCT_BRAND as BrandConfig | null | undefined
// 品牌主题：在 <html> 上声明 --brand-*，tokens.less 的语义变量回退引用它们
for (const [key, value] of Object.entries(custom?.theme ?? {})) {
  document.documentElement.style.setProperty(key, value)
}
const short = custom?.name ?? 'SpecFerry'

export const brand = {
  /** 界面显示名：优先品牌全名 */
  name: custom?.fullName ?? short,
  /** 短名：桌面应用名、关于对话框、服务端名称映射 */
  short,
  /** 是否为自定义品牌（false 时沿用默认的 SpecFerry 外观） */
  custom: !!custom,
  logo: custom?.logo,
  logoLight: custom?.logoLight,
  /** 「标志 + 文字」组合标及其浅色版本 */
  lockup: custom?.lockup,
  lockupLight: custom?.lockupLight,
  /** 登录页标语、副标题与页脚版权（仅品牌构建生效） */
  slogan: custom?.slogan,
  sloganNote: custom?.sloganNote,
  copyright: custom?.copyright,
  /** 登录页背景图 */
  scene: custom?.scene,
  about: custom ? (custom.fullName ? short + ' · ' + custom.fullName : short) : 'SpecFerry · 契舟',
  serverName: (server: string) => (server === 'SpecFerry' && custom ? short : server),
}
