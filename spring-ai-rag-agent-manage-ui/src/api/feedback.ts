import { request } from '@/api/http'

/** 反馈提交/更新（G8c；登录用户，只能反馈自己的 trace/session） */
export interface FeedbackPayload {
  /** qa_trace id（字符串；关联不上时可为空，用 sessionId 归属校验） */
  traceId?: string | null
  sessionId?: string | null
  /** 稳定幂等键：无 traceId 时必填 m:{sessionId}#{answerHash} */
  clientKey?: string | null
  rating: 'UP' | 'DOWN'
  reason?: string
  comment?: string
}

export interface FeedbackView {
  id: string
  traceId: string | null
  sessionId: string | null
  userId: string | null
  feedbackKey: string | null
  clientKey: string | null
  rating: 'UP' | 'DOWN' | string
  reason: string | null
  comment: string | null
  createdAt: string | null
  updatedAt: string | null
  /** 以下为 ADMIN 列表关联的 trace 摘要（用户提交返回时也可能为空） */
  question: string | null
  retrievalMode: string | null
  hitCount: number | null
  rerankApplied: boolean | null
}

export interface FeedbackPage {
  total: number
  size: number
  current: number
  records: FeedbackView[]
}

export function submitFeedback(payload: FeedbackPayload): Promise<FeedbackView> {
  return request<FeedbackView>('/api/feedback', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

/** 当前用户某会话的反馈（历史消息刷新后预显评级） */
export function myFeedback(sessionId: string): Promise<FeedbackView[]> {
  const params = new URLSearchParams({ sessionId })
  return request<FeedbackView[]>(`/api/feedback/mine?${params.toString()}`)
}

export function pageFeedback(page: number, size: number, rating?: string): Promise<FeedbackPage> {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  if (rating) params.set('rating', rating)
  return request<FeedbackPage>(`/api/admin/feedback?${params.toString()}`)
}