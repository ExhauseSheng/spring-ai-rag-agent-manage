import { request } from '@/api/http'

export interface KbView {
  id: number
  name: string
  description: string | null
  docCount: number
  chunkCount: number
  createdBy: number
  createdAt: string
}

export interface AuthorizedUserView {
  userId: number
  username: string
  nickname: string | null
}

export function listKbs(search?: string): Promise<KbView[]> {
  const q = search && search.trim() ? `?search=${encodeURIComponent(search.trim())}` : ''
  return request<KbView[]>(`/api/knowledge-bases${q}`)
}

export function createKb(data: { name: string; description?: string }): Promise<KbView> {
  return request<KbView>('/api/knowledge-bases', { method: 'POST', body: JSON.stringify(data) })
}

export function updateKb(id: number, data: { name: string; description?: string }): Promise<KbView> {
  return request<KbView>(`/api/knowledge-bases/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

export function deleteKb(id: number): Promise<void> {
  return request<void>(`/api/knowledge-bases/${id}`, { method: 'DELETE' })
}

export function getAuthorizations(kbId: number): Promise<AuthorizedUserView[]> {
  return request<AuthorizedUserView[]>(`/api/knowledge-bases/${kbId}/authorizations`)
}

export function saveAuthorizations(kbId: number, userIds: number[]): Promise<void> {
  return request<void>(`/api/knowledge-bases/${kbId}/authorizations`, {
    method: 'PUT',
    body: JSON.stringify({ userIds }),
  })
}
