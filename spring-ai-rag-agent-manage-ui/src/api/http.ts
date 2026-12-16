import type { ApiResult } from '@/types/api'

const TOKEN_KEY = 'token'

export class ApiError extends Error {
  code: number
  constructor(code: number, message: string) {
    super(message)
    this.code = code
  }
}

export function getToken(): string {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function setToken(token: string) {
  localStorage.setItem(TOKEN_KEY, token)
}

export function clearToken() {
  localStorage.removeItem(TOKEN_KEY)
}

export async function request<T>(path: string, options: RequestInit = {}): Promise<T> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(options.headers as Record<string, string>),
  }
  const token = getToken()
  if (token) {
    headers['Authorization'] = `Bearer ${token}`
  }

  let res: Response
  try {
    res = await fetch(path, { ...options, headers })
  } catch {
    throw new ApiError(0, '网络错误，请检查服务是否可用')
  }

  let body: ApiResult<T>
  try {
    body = (await res.json()) as ApiResult<T>
  } catch {
    throw new ApiError(res.status, '响应解析失败')
  }

  if (body.code === 401) {
    clearToken()
    localStorage.removeItem('user')
    if (!location.pathname.startsWith('/login')) {
      location.href = '/login'
    }
    throw new ApiError(401, body.message || '登录已失效')
  }
  if (body.code === 403) {
    // 接口级 403 统一收口到 /403；已在 403 页不再跳，防循环
    if (!location.pathname.startsWith('/403')) {
      const from = encodeURIComponent(location.pathname + location.search)
      location.href = `/403?from=${from}`
    }
    throw new ApiError(403, body.message || '无权限')
  }
  if (body.code !== 0) {
    throw new ApiError(body.code, body.message || '请求失败')
  }
  return body.data
}
