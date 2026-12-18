const custom = import.meta.env.VITE_PRODUCT_BRAND as { name: string; logo: string } | undefined

export const brand = {
  name: custom?.name ?? 'SpecFerry',
  logo: custom?.logo,
  about: custom?.name ?? 'SpecFerry · 契舟',
  serverName: (name: string) => (name === 'SpecFerry' && custom ? custom.name : name),
}
