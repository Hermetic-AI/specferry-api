/** 平台服务端（apps:server）DTO 契约；字段以服务端 dto 目录为准。 */

/** 第三方登录方式摘要（/meta 匿名返回，只列已启用的；登录页据此渲染入口）。 */
export interface LoginProviderSummary {
  code: string
  kind: 'CUSTOM_HTTP' | 'OIDC' | string
  displayName: string
}

export interface MetaResponse {
  name: string
  version: string
  apiVersion: string
  /** 开放注册开关（匿名）；登录页据此决定是否显示「注册账号」。 */
  allowRegister?: boolean
  /** 已启用的第三方登录方式。 */
  loginProviders?: LoginProviderSummary[]
}

export interface MeResponse {
  userId: string
  displayName: string
  username: string
  email?: string | null
  avatar?: AvatarStyle
  /** 平台管理员：顶栏「用户与权限」入口显隐与 /admin 页可达性只看它。 */
  instanceAdmin?: boolean
  /** 首登强制改密：为 true 时除改密外的请求返回 403 PASSWORD_CHANGE_REQUIRED。 */
  mustChangePassword?: boolean
}

export type AvatarStyle = 'portrait' | 'blue' | 'teal' | 'violet' | 'amber' | 'rose'

export interface ProfileUpdate {
  expectedUserId: string
  displayName: string
  email: string | null
  avatar: AvatarStyle
}

export interface LoginRequest {
  username: string
  password: string
}

export interface ProjectView {
  projectId: string
  workspaceId: string
  slug: string
  displayName: string
}

/** 创建项目请求体（对齐服务端 ProjectCreateRequestDto；workspaceId 空时服务端取默认空间）。 */
export interface ProjectCreateRequest {
  workspaceId?: string
  slug: string
  displayName?: string
}

/** 创建项目响应（对齐服务端 ProjectCreatedResponse：项目资料 + 原子创建的 main 线水位）。 */
export interface ProjectCreatedResponse {
  projectId: string
  workspaceId: string
  slug: string
  displayName: string
  state: string
  defaultLineId: string
  defaultLineName: string
  rev: number
  rootHash: string
}

/** 空间目录视图（对齐服务端 WorkspaceView：ACTIVE 成员空间，default 排最前）。 */
export interface WorkspaceView {
  workspaceId: string
  slug: string
  displayName: string
  isDefault: boolean
  canCreateProject: boolean
}

export interface LineView {
  lineId: string
  name: string
  rev: number
  rootHash: string
}

export interface CapabilitiesResponse {
  projectId: string
  actions: string[]
}

export interface SnapshotObject {
  digest: string
  /** 完整扁平 IR 对象：外层五键与 payload 平铺 */
  object: Record<string, unknown>
}

export interface SnapshotResponse {
  projectId: string
  lineId: string
  rev: number
  rootHash: string
  objects: SnapshotObject[]
}

export interface ImportLossView {
  severity: 'warning' | 'blocked' | string
  objectId: string | null
  pointer: string
  reason: string
  fallback: string
}

export interface ImportCounts {
  operations: number
  schemas: number
  folders: number
  hasSettings: boolean
}

export interface ImportPreview {
  baseRev: number
  planToken: string
  changes: {
    action: 'add' | 'update' | 'keep'
    objectId: string
    kind: string
    identity: string
    fieldChanges?: { path: string; reason: 'removed' | 'incompatible' | 'retained' | 'updated' }[]
  }[]
  conflicts: { objectId: string | null; reason: string; message: string }[]
  losses: ImportLossView[]
  warning: string | null
}

export interface ImportOpenApiResponse {
  noop?: boolean
  rev: number
  rootHash: string
  replay: boolean
  counts: ImportCounts
  losses: ImportLossView[]
  warning: string | null
}

export interface ExportSelection {
  expectedRev: number
  keep: string[]
}

export interface ExportPreview {
  rev: number
  conflicts: import('@/formats/openapiConflicts').OpenApiConflict[]
  losses: ImportLossView[]
}

export interface ExportOpenApiFile {
  body: ArrayBuffer
  contentType: string
  filename: string
  /** X-Specferry-Export-Warnings：转换提醒条目数（0 表示无该头） */
  warnings: number
}

export interface ChangeResponse {
  rev: number
  rootHash: string
  replay: boolean
}

export interface ChangeItem {
  op: 'upsert' | 'delete'
  object?: Record<string, unknown>
  id?: string
  ifDigest?: string
}

export interface ChangeRequest {
  expectedRev: number
  changes: ChangeItem[]
}

export interface DocSite {
  siteId: string
  projectId: string
  slug: string
  audience: string
  currentReleaseId: string | null
  lockVersion: number
}

export type DocReleaseState = 'QUEUED' | 'BUILDING' | 'READY' | 'FAILED' | string

export interface DocRelease {
  releaseId: string
  siteId: string
  projectId: string
  lineId: string
  rev: number
  audience: string
  themeVersion: string
  manifestHash: string | null
  state: DocReleaseState
  error: string | null
  creator: string
}

export interface DocSiteDetail {
  site: DocSite
  releases: DocRelease[]
}

export interface CreateSiteRequest {
  slug: string
  audience: 'MEMBERS'
  /** 可选客户端幂等标识；服务端通过 Idempotency-Key 头接收，不会作为请求体字段发送 */
  clientRequestId?: string
}

export interface CreateReleaseRequest {
  projectId: string
  lineId: string
  rev: number
  expectedSiteVersion: number
  /** 可选客户端幂等标识；服务端通过 Idempotency-Key 头接收，不会作为请求体字段发送 */
  clientRequestId?: string
}

export interface RollbackRequest {
  releaseId: string
  expectedSiteVersion: number
}
