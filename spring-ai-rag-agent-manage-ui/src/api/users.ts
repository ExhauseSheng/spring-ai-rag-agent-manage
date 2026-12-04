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

export function updateUser(id: number, data: UserUpsert): Promise<UserView> {
  return request<UserView>(`/api/users/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

export function resetPassword(id: number): Promise<void> {
  return request<void>(`/api/users/${id}/reset-password`, { method: 'PUT' })
}

export function updateUserStatus(id: number, status: 0 | 1): Promise<void> {
  return request<void>(`/api/users/${id}/status`, {
    method: 'PUT',
    body: JSON.stringify({ status }),
  })
}

export function deleteUser(id: number): Promise<void> {
  return request<void>(`/api/users/${id}`, { method: 'DELETE' })
}
