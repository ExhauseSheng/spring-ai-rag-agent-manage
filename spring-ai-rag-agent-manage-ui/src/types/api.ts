/** 后端统一响应体（Result<T>，见功能设计文档 §6） */
export interface ApiResult<T> {
  code: number
  message: string
  data: T
}

export interface UserView {
  /** 雪花 id 为 19 位 Long，后端以 JSON 字符串输出以避免 JS 精度丢失（M1-001） */
  id: string
  username: string
  nickname: string | null
  role: 'ADMIN' | 'USER'
  status: number
}

export interface LoginResponse {
  token: string
  user: UserView
}

/** GET /api/auth/captcha 响应（不含答案） */
export interface CaptchaView {
  captchaId: string
  image: string
  expiresIn: number
  length: number
}
