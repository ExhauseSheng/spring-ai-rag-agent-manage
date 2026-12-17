import { request } from '@/api/http'
import type { TraceHit } from '@/api/traces'

/**
 * 检索评测（G4；后端 EvalRunView / EvalRunPage）。
 *
 * id/datasetId/createdBy/caseId 均为雪花 Long，后端以字符串下发。
 */
export interface EvalMetrics {
  question_count?: number
  answer_question_count?: number
  no_answer_question_count?: number
  recall_at_5?: number
  mrr_at_5?: number
  ndcg_at_5?: number
  correct_refusal_rate?: number
  p50_ms?: number
  p95_ms?: number
  /** difficulty → 指标；no_answer 只有 count + correct_refusal_rate */
  by_difficulty?: Record<
    string,
    {
      count?: number
      recall_at_5?: number
      mrr_at_5?: number
      ndcg_at_5?: number
      correct_refusal_rate?: number
    }
  >
}

export interface EvalCaseView {
  caseId: string
  qid: string | null
  difficulty: string | null
  question: string | null
  passed: boolean
  rank: number
  latencyMs: number
  hits: TraceHit[] | null
}

export interface EvalRunView {
  id: string
  datasetId: string
  label: string | null
  /** RUNNING / DONE / FAILED */
  status: string
  config: Record<string, unknown> | null
  /** RUNNING 时为空对象 */
  metrics: EvalMetrics | null
  startedAt: string | null
  finishedAt: string | null
  createdBy: string | null
  /** 列表行为空数组；详情才有 */
  cases: EvalCaseView[] | null
}

export interface EvalRunPage {
  total: number
  size: number
  current: number
  records: EvalRunView[]
}

/** 数据集列表（P1.1-S17 D；id 为字符串，caseCount 为 number）。 */
export interface EvalDatasetView {
  id: string
  name: string
  version: string
  description: string | null
  caseCount: number
  createdAt: string | null
}

export function listEvalDatasets(): Promise<EvalDatasetView[]> {
  return request<EvalDatasetView[]>('/api/admin/eval/datasets')
}

export function pageEvalRuns(page: number, size: number): Promise<EvalRunPage> {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  return request<EvalRunPage>(`/api/admin/eval/runs?${params.toString()}`)
}

export function getEvalRun(id: string): Promise<EvalRunView> {
  return request<EvalRunView>(`/api/admin/eval/runs/${id}`)
}

export interface EvalRunPayload {
  /** 雪花 id 字符串；后端 Long 支持字符串数值反序列化 */
  datasetId: string
  label?: string
  /** mode=vector|hybrid / dense_weight / rerank_enabled（只传需要覆盖的键） */
  config?: Record<string, unknown>
}

export interface EvalRunStarted {
  runId: string
  status: string
}

export function startEvalRun(payload: EvalRunPayload): Promise<EvalRunStarted> {
  return request<EvalRunStarted>('/api/admin/eval/runs', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}