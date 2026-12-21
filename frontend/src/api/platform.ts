/** 平台服务端接口封装（路径相对 /api/v1，基础路径由 http.ts 统一拼接）。 */
import {
  apiUrl,
  isApiError,
  contentDispositionFilename,
  http,
  request,
} from '@/api/http'
import type {
  CapabilitiesResponse,
  ChangeRequest,
  ChangeResponse,
  CreateReleaseRequest,
  CreateSiteRequest,
  DocRelease,
  DocSite,
  DocSiteDetail,
  ExportOpenApiFile,
  ExportPreview,
  ExportSelection,
  ImportOpenApiResponse,
  ImportPreview,
  LineView,
  LoginRequest,
  MeResponse,
  ProfileUpdate,
  MetaResponse,
  ProjectCreateRequest,
  ProjectCreatedResponse,
  ProjectView,
  RollbackRequest,
  SnapshotResponse,
  WorkspaceView,
} from '@/api/types'

import { rootDigest, type ObjectMap } from '@/utils/merge3'

export const platformApi = {
  meta: (signal?: AbortSignal) =>
    http.get<MetaResponse>('/v1/meta', { csrf: false, signal, timeoutMs: 5000 }),

  register: (body: LoginRequest) =>
    http.post<void>('/v1/auth/register', body, { csrf: false, timeoutMs: 15000 }),

  login: (body: LoginRequest) =>
    http.post<MeResponse>('/v1/auth/login', body, {
      csrf: false,
      timeoutMs: 15000,
      suppressUnauthorized: true,
    }),

  /** 第三方登录（自定义登录接口类型）：匿名免 CSRF；成功即建立会话，响应同 /auth/login。 */
  externalLogin: (providerCode: string, body: LoginRequest) =>
    http.post<MeResponse>(`/v1/auth/providers/${encodeURIComponent(providerCode)}/login`, body, {
      csrf: false,
      timeoutMs: 20000,
      suppressUnauthorized: true,
    }),

  /** OpenID Connect 登录入口：整页跳转到服务端授权地址，回调后回到工作台。 */
  providerStartUrl: (providerCode: string) =>
    apiUrl(`/v1/auth/providers/${encodeURIComponent(providerCode)}/start`),

  /** 本人改密（含首登强制改密）；成功返回更新后的 Profile。 */
  changePassword: (body: { currentPassword: string; newPassword: string }) =>
    http.put<MeResponse>('/v1/auth/password', body, {
      suppressForbidden: true,
      timeoutMs: 15000,
    }),

  me: (signal?: AbortSignal) =>
    http.get<MeResponse>('/v1/auth/me', {
      signal,
      timeoutMs: 8000,
      suppressUnauthorized: true,
    }),

  updateProfile: (body: ProfileUpdate) =>
    http.put<MeResponse>('/v1/auth/profile', body, { suppressForbidden: true }),

  logout: () =>
    http.post<{ ok: boolean }>('/v1/auth/logout', undefined, {
      csrf: true,
      timeoutMs: 10000,
      suppressUnauthorized: true,
    }),

  listProjects: (signal?: AbortSignal) =>
    http.get<ProjectView[]>('/v1/projects', { signal, timeoutMs: 10000 }),

  /** 空间目录：当前主体为 ACTIVE 成员的空间，default 空间排最前。 */
  listWorkspaces: (signal?: AbortSignal) =>
    http.get<WorkspaceView[]>('/v1/workspaces', { signal, timeoutMs: 10000 }),

  /**
   * 创建在线项目（后端原子创建默认 main 协作线）。
   * 建项请求只提交项目资料，不携带任何接口内容；返回的 main 线为 r0。
   */
  createProject: (body: ProjectCreateRequest, signal?: AbortSignal) =>
    http.post<ProjectCreatedResponse>('/v1/projects', body, { signal, timeoutMs: 15000 }),

  listLines: (projectId: string, signal?: AbortSignal) =>
    http.get<LineView[]>(
      `/v1/projects/${encodeURIComponent(projectId)}/lines`,
      { signal, timeoutMs: 10000 },
    ),

  capabilities: (projectId: string, signal?: AbortSignal) =>
    http.get<CapabilitiesResponse>(
      `/v1/projects/${encodeURIComponent(projectId)}/capabilities`,
      { signal, timeoutMs: 10000 },
    ),

  async snapshot(projectId: string, lineId: string, rev?: number, signal?: AbortSignal): Promise<SnapshotResponse> {
    const path = '/v1/projects/' + encodeURIComponent(projectId) + '/lines/' + encodeURIComponent(lineId) + '/snapshot'
    const objects: SnapshotResponse['objects'] = []
    const byId: ObjectMap = Object.create(null)
    let root: string | undefined
    let limit = 500
    for (;;) {
      const query = new URLSearchParams({ offset: String(objects.length), limit: String(limit) })
      if (rev !== undefined) query.set('rev', String(rev))
      let page: SnapshotResponse
      try {
        page = await http.get<SnapshotResponse>(path + '?' + query, { signal, timeoutMs: 15000 })
      } catch (err) {
        if (limit <= 1 || !isApiError(err) || err.code !== 'SNAPSHOT_TOO_LARGE') throw err
        limit = Math.max(1, Math.floor(limit / 2))
        continue
      }
      rev ??= page.rev
      root ??= page.rootHash
      if (page.projectId !== projectId || page.lineId !== lineId || page.rev !== rev || page.rootHash !== root) {
        throw new Error('快照分页版本不一致，请重新读取')
      }
      for (const entry of page.objects) {
        const id = entry.object.id
        if (typeof id !== 'string' || Object.hasOwn(byId, id)) throw new Error('快照对象 ID 缺失或重复')
        byId[id] = entry.object
        objects.push(entry)
      }
      if (page.objects.length < limit) {
        if (rootDigest(byId) !== root) throw new Error('快照根摘要校验失败，请重新读取')
        return { ...page, objects }
      }
    }
  },

  /**
   * 导入 OpenAPI 原始文档字节。
   * 幂等键由调用方持有：网络超时后以同键同字节重试；换文档/重新格式化前必须换新键。
   */
  previewOpenApi: (projectId: string, lineId: string, bytes: Uint8Array, contentType: string) =>
    http.postRaw<ImportPreview>(`/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/import/openapi/preview`, bytes, { contentType, timeoutMs: 30000 }),

  importOpenApi: (
    projectId: string,
    lineId: string,
    bytes: Uint8Array,
    idempotencyKey: string,
    contentType: string,
    preview: { baseRev: number; planToken: string },
    signal?: AbortSignal,
  ) =>
    http.postRaw<ImportOpenApiResponse>(
      `/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/import/openapi?expectedRev=${preview.baseRev}&planToken=${encodeURIComponent(preview.planToken)}`,
      bytes,
      {
        headers: { 'Idempotency-Key': idempotencyKey },
        contentType,
        signal,
        timeoutMs: 30000,
      },
    ),

  previewExport: (projectId: string, lineId: string, selection?: ExportSelection) => {
    const path = `/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/export/openapi/preview`
    return selection
      ? http.post<ExportPreview>(path, selection, { timeoutMs: 30000 })
      : http.get<ExportPreview>(path, { timeoutMs: 30000 })
  },

  /** 按已检查过的版本和对象 ID 下载 OpenAPI。 */
  exportOpenApi: async (
    projectId: string,
    lineId: string,
    format: 'json' | 'yaml',
    selection: ExportSelection,
    signal?: AbortSignal,
  ): Promise<ExportOpenApiFile> => {
    const response = await request<Response>(
      `/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/export/openapi?format=${format}`,
      {
        method: 'POST',
        json: selection,
        headers: { Accept: '*/*' },
        responseType: 'response',
        signal,
        timeoutMs: 30000,
      },
    )
    const body = await response.arrayBuffer()
    const warningsRaw = response.headers.get('X-Specferry-Export-Warnings')
    const warnings = warningsRaw && /^\d+$/.test(warningsRaw) ? Number(warningsRaw) : 0
    return {
      body,
      contentType: response.headers.get('Content-Type') ?? '',
      filename: contentDispositionFilename(response.headers.get('Content-Disposition')) ?? `openapi.${format}`,
      warnings,
    }
  },

  /** 受控提交协作线变更（联调用；在线编辑待快照接口配套后开放）。 */
  submitChanges: (
    projectId: string,
    lineId: string,
    body: ChangeRequest,
    idempotencyKey: string,
    signal?: AbortSignal,
  ) =>
    http.post<ChangeResponse>(
      `/v1/projects/${encodeURIComponent(projectId)}/lines/${encodeURIComponent(lineId)}/changes`,
      body,
      {
        headers: { 'Idempotency-Key': idempotencyKey },
        signal,
        timeoutMs: 15000,
      },
    ),

  listSites: (projectId: string, signal?: AbortSignal) =>
    http.get<DocSite[]>(`/v1/projects/${encodeURIComponent(projectId)}/sites`, {
      signal,
      timeoutMs: 10000,
    }),

  createSite: (
    projectId: string,
    body: CreateSiteRequest,
    signal?: AbortSignal,
    idempotencyKey?: string,
  ) => {
    const key = idempotencyKey ?? body.clientRequestId ?? ''
    const payload: CreateSiteRequest = { slug: body.slug, audience: body.audience }
    return http.post<DocSite>(
      `/v1/projects/${encodeURIComponent(projectId)}/sites`,
      payload,
      {
        headers: key ? { 'Idempotency-Key': key } : undefined,
        signal,
        timeoutMs: 10000,
      },
    )
  },

  siteDetail: (siteId: string, signal?: AbortSignal) =>
    http.get<DocSiteDetail>(`/v1/sites/${encodeURIComponent(siteId)}`, {
      signal,
      timeoutMs: 10000,
    }),

  createRelease: (
    siteId: string,
    body: CreateReleaseRequest,
    signal?: AbortSignal,
    idempotencyKey?: string,
  ) => {
    const key = idempotencyKey ?? body.clientRequestId ?? ''
    const payload: CreateReleaseRequest = {
      projectId: body.projectId,
      lineId: body.lineId,
      rev: body.rev,
      expectedSiteVersion: body.expectedSiteVersion,
    }
    return http.post<DocRelease>(
      `/v1/sites/${encodeURIComponent(siteId)}/releases`,
      payload,
      {
        headers: key ? { 'Idempotency-Key': key } : undefined,
        signal,
        timeoutMs: 15000,
      },
    )
  },

  rollbackSite: (siteId: string, body: RollbackRequest, signal?: AbortSignal) =>
    http.post<DocSite>(`/v1/sites/${encodeURIComponent(siteId)}/rollback`, body, {
      signal,
      timeoutMs: 10000,
    }),

  siteContent: (siteId: string, signal?: AbortSignal) =>
    http.get<unknown>(`/v1/sites/${encodeURIComponent(siteId)}/content`, {
      signal,
      timeoutMs: 10000,
    }),

  /** 成员站页面同源地址（登录会话 Cookie 随同源请求发送）。 */
  siteIndexUrl: (siteId: string) => apiUrl(`/v1/sites/${encodeURIComponent(siteId)}/index.html`),
}
