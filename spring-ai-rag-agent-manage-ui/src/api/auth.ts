import { request } from '@/api/http'
import type { CaptchaView, LoginResponse, UserView } from '@/types/api'

export function getCaptcha(): Promise<CaptchaView> {
  return request<CaptchaView>('/api/auth/captcha')
}

export function login(
  username: string,
  password: string,
  captchaId: string,
  captchaCode: string,
): Promise<LoginResponse> {
  return request<LoginResponse>('/api/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username, password, captchaId, captchaCode }),
  })
}

export function logout(): Promise<void> {
  return request<void>('/api/auth/logout', { method: 'POST' })
}

export function me(): Promise<UserView> {
  return request<UserView>('/api/auth/me')
}
