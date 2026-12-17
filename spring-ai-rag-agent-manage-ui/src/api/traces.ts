import { request } from '@/api/http'

/**
 * 检索 trace（G11a；后端 QaTraceView）。
 *
 * 注意：id/kbId/userId/usageId 及 hits 内的 docId/chunkId 都是雪花 Long，
 * 全局 Jackson 以字符串下发——前端一律按 string 处理，禁止 Number/parseInt。
 */
export interface TraceHit {
  rank: number
  score: number | null
  docId: string | null
  chunkId: string | null
  chunkSeq: number | null
  filename: string | null
  source: string | null
  fusionScore: number | null
  rerankScore: number | null
  content: string | null
}

/** 列表行（hits 为 null，详情才有） */
export interface TraceRecord {
  id: string
  sessionId: string | null
  kbId: string | null
  userId: string | null
  question: string
  effectiveQuery: string
  retrievalMode: 'VECTOR' | 'HYBRID' | string
  rerankApplied: boolean
  hitCount: number
  top1Score: number | null
  recallMs: number
  rerankMs: number
  usageId: string | null
  createdAt: string | null
  hits: TraceHit[] | null
}

/** total/size/current 后端显式 int（可直接参与分页算术） */
export interface TracePage {
  total: number
  size: number
  current: number
  records: TraceRecord[]
}

export interface TracePageQuery {
  page: number
  size: number
  /** 雪花 id 字符串，后端按 Long 解析 */
  kbId?: string
  /** vector | hybrid（后端会转大写） */
  mode?: string
}

export function pageTraces(query: TracePageQuery): Promise<TracePage> {
  const params = new URLSearchParams({
    page: String(query.page),
    size: String(query.size),
  })
  if (query.kbId) {
    params.set('kbId', query.kbId)
  }
  if (query.mode && query.mode.trim()) {
    params.set('mode', query.mode.trim())
  }
  return request<TracePage>(`/api/admin/search/traces?${params.toString()}`)
}

export function getTrace(id: string): Promise<TraceRecord> {
  return request<TraceRecord>(`/api/admin/search/traces/${id}`)
}