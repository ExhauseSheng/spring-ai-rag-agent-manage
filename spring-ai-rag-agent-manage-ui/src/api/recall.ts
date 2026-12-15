import { request } from '@/api/http'

/** 单条召回命中（后端 RecallResult.Hit；雪花 id 为字符串防 JS 精度丢失） */
export interface RecallHit {
  /** 排名（1 起，过滤已删分段后连续） */
  rank: number
  /** 相似度分数（COSINE，0~1 越高越相似） */
  score: number
  docId: string
  filename: string
  chunkSeq: number
  chunkId: string
  content: string
}

export interface RecallResult {
  /** 本次实际生效的 TopN（临时参数或库配置回落值） */
  topN: number
  /** 本次实际生效的阈值 */
  threshold: number
  /** 命中列表（空 = 无命中空态） */
  hits: RecallHit[]
}

export interface RecallTestPayload {
  question: string
  /** 临时参数：仅当次生效，不写库（缺省由后端回落库配置） */
  topN?: number
  threshold?: number
}

/** 召回测试（POST /api/knowledge-bases/{kbId}/recall-test，按授权） */
export function recallTest(kbId: string, data: RecallTestPayload): Promise<RecallResult> {
  return request<RecallResult>(`/api/knowledge-bases/${kbId}/recall-test`, {
    method: 'POST',
    body: JSON.stringify(data),
  })
}
