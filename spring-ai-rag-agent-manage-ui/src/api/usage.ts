import { request } from '@/api/http'

/**
 * 用量与成本报表（A1；后端 UsageSummary / UsageGroup）。
 *
 * 金额 costUsd 后端用 BigDecimal，但 JSON 仍是 number；前端统一 toFixed(6) 展示。
 * token/耗时是 double（后端刻意不用 Long，避免全局 Long→String 把数字变字符串）。
 */
export type UsageGranularity = 'day' | 'kb' | 'user'

export interface UsageGroup {
  key: string
  label: string
  /** 知识库分组的 id（字符串）；其余为 null */
  kbId: string | null
  /** 用户分组的 id（字符串）；「未知用户（无归属）」为 null */
  userId: string | null
  questionCount: number
  promptTokens: number
  completionTokens: number
  cacheHitTokens: number
  costUsd: number
  avgLatencyMs: number
  interruptedCount: number
}

export interface UsageSummary {
  questionCount: number
  promptTokens: number
  completionTokens: number
  cacheHitTokens: number
  costUsd: number
  avgLatencyMs: number
  interruptedCount: number
  /** kb/user 分组超过 200 行时为 true；day 恒 false */
  truncated: boolean
  /** 截断前真实分组数（含未知用户） */
  groupCount: number
  groups: UsageGroup[]
}

export interface UsageQuery {
  from: string
  to: string
  granularity: UsageGranularity
  kbId?: string
  userId?: string
}

export function getUsageSummary(query: UsageQuery): Promise<UsageSummary> {
  const params = new URLSearchParams({
    from: query.from,
    to: query.to,
    granularity: query.granularity,
  })
  if (query.kbId) params.set('kbId', query.kbId)
  if (query.userId) params.set('userId', query.userId)
  return request<UsageSummary>(`/api/admin/usage/summary?${params.toString()}`)
}