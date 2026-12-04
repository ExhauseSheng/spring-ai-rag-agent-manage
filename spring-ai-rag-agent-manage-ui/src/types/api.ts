/** 后端统一响应体（Result<T>，见功能设计文档 §6） */
export interface ApiResult<T> {
  code: number
  message: string
  data: T
}

export interface UserView {
  id: number
  username: string
  nickname: string | null
  role: 'ADMIN' | 'USER'
  status: number
}

export interface LoginResponse {
  token: string
  user: UserView
}
