import { request } from '@/api/http'
import type { LoginResponse, UserView } from '@/types/api'

export function login(username: string, password: string): Promise<LoginResponse> {
  return request<LoginResponse>('/api/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  })
}

export function logout(): Promise<void> {
  return request<void>('/api/auth/logout', { method: 'POST' })
}

export function me(): Promise<UserView> {
  return request<UserView>('/api/auth/me')
}
