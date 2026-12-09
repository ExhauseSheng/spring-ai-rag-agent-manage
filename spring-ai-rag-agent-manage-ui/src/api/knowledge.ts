import { request } from '@/api/http'

export interface KbView {
  /** 雪花 id 为 19 位 Long，后端以 JSON 字符串输出以避免 JS 精度丢失（M1-001） */
  id: string
  name: string
  description: string | null
  /** 真实统计（M2 起后端计算，M1 为占位 0） */
  docCount: number
  chunkCount: number
  createdBy: string | null
  createdAt: string
  /** 库级默认分段策略（M2；上传弹窗带出，仅影响新上传文档） */
  defaultStrategy: string
  defaultTargetLength: number
  defaultOverlap: number
  defaultHeadingLevel: number
}

export interface AuthorizedUserView {
  /** 同上，userId 统一 string，避免授权勾选框圆整 */
  userId: string
  username: string
  nickname: string | null
}

export function listKbs(search?: string): Promise<KbView[]> {
  const q = search && search.trim() ? `?search=${encodeURIComponent(search.trim())}` : ''
  return request<KbView[]>(`/api/knowledge-bases${q}`)
}

/** 库详情（文档页面包屑 + 上传弹窗带出库默认策略用，按授权） */
export function getKb(kbId: string): Promise<KbView> {
  return request<KbView>(`/api/knowledge-bases/${kbId}`)
}

/** 知识库新建/编辑入参（字段名与后端 KbUpsertRequest 对齐；策略字段可空→后端回落默认） */
export interface KbUpsertPayload {
  name: string
  description?: string
  defaultStrategy?: string
  defaultTargetLength?: number
  defaultOverlap?: number
  defaultHeadingLevel?: number
}

export function createKb(data: KbUpsertPayload): Promise<KbView> {
  return request<KbView>('/api/knowledge-bases', { method: 'POST', body: JSON.stringify(data) })
}

// id 统一为 string：雪花 id 超出 JS 安全整数范围，必须原样透传（M1-001）
export function updateKb(id: string, data: KbUpsertPayload): Promise<KbView> {
  return request<KbView>(`/api/knowledge-bases/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

export function deleteKb(id: string): Promise<void> {
  return request<void>(`/api/knowledge-bases/${id}`, { method: 'DELETE' })
}

export function getAuthorizations(kbId: string): Promise<AuthorizedUserView[]> {
  return request<AuthorizedUserView[]>(`/api/knowledge-bases/${kbId}/authorizations`)
}

export function saveAuthorizations(kbId: string, userIds: string[]): Promise<void> {
  return request<void>(`/api/knowledge-bases/${kbId}/authorizations`, {
    method: 'PUT',
    body: JSON.stringify({ userIds }),
  })
}
