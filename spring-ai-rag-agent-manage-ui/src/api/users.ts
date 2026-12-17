import { request } from '@/api/http'
import type { UserView } from '@/types/api'

export interface UserUpsert {
  username?: string
  password?: string
  nickname?: string
  role?: 'ADMIN' | 'USER'
}

export function listUsers(): Promise<UserView[]> {
  return request<UserView[]>('/api/users')
}

export function createUser(data: Required<Pick<UserUpsert, 'username' | 'password' | 'role'>> & UserUpsert): Promise<UserView> {
  return request<UserView>('/api/users', { method: 'POST', body: JSON.stringify(data) })
}

// id 统一为 string：雪花 id 超出 JS 安全整数范围，必须原样透传（M1-001）
export function updateUser(id: string, data: UserUpsert): Promise<UserView> {
  return request<UserView>(`/api/users/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

export interface ResetPasswordResult {
  /** SEC-03：随机生成的新密码，仅在本次响应返回一次 */
  password: string
}

export function resetPassword(id: string): Promise<ResetPasswordResult> {
  return request<ResetPasswordResult>(`/api/users/${id}/reset-password`, { method: 'PUT' })
}

export function updateUserStatus(id: string, status: 0 | 1): Promise<void> {
  return request<void>(`/api/users/${id}/status`, {
    method: 'PUT',
    body: JSON.stringify({ status }),
  })
}

export function deleteUser(id: string): Promise<void> {
  return request<void>(`/api/users/${id}`, { method: 'DELETE' })
}
