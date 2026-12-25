import { request } from '@/api/http'

export interface KbView {
  /** 雪花 id 为 19 位 Long，后端以 JSON 字符串输出以避免 JS 精度丢失（M1-001） */
  id: string
  name: string
  description: string | null
  /** 真实统计（M2 起后端计算，M1 为占位 0） */
  docCount: number
  chunkCount: number
  createdBy: string | null
  createdAt: string
  /** 库级默认分段策略（M2；上传弹窗带出，仅影响新上传文档） */
  defaultStrategy: string
  defaultTargetLength: number
  defaultOverlap: number
  defaultHeadingLevel: number
}

export interface AuthorizedUserView {
  /** 同上，userId 统一 string，避免授权勾选框圆整 */
  userId: string
  username: string
  nickname: string | null
}

export function listKbs(search?: string): Promise<KbView[]> {
  const q = search && search.trim() ? `?search=${encodeURIComponent(search.trim())}` : ''
  return request<KbView[]>(`/api/knowledge-bases${q}`)
}

/**
 * 服务端分页（T3）：后端 MP 物理分页，total/size/current 显式转 int，
 * 前端可安全参与 `total + 1` / `Math.ceil` 等算术（M2-007/008 教训）。
 */
export interface KbPage {
  total: number
  size: number
  current: number
  records: KbView[]
}

export function pageKbs(page: number, size: number, search?: string): Promise<KbPage> {
  const params = new URLSearchParams({ page: String(page), size: String(size) })
  if (search && search.trim()) {
    params.set('search', search.trim())
  }
  return request<KbPage>(`/api/knowledge-bases/page?${params.toString()}`)
}

/** 批量删除结果：逐条尽力，单条失败在 failures 中返回，整体仍 code=0（T3 口径 1）。 */
export interface BatchDeleteFailure {
  id: string
  code: number
  message: string
}

export interface BatchDeleteResult {
  requested: number
  deleted: number
  failures: BatchDeleteFailure[]
}

export function batchDeleteKbs(ids: string[]): Promise<BatchDeleteResult> {
  return request<BatchDeleteResult>('/api/knowledge-bases/batch-delete', {
    method: 'POST',
    body: JSON.stringify({ ids }),
  })
}

/** 库详情（文档页面包屑 + 上传弹窗带出库默认策略用，按授权） */
export function getKb(kbId: string): Promise<KbView> {
  return request<KbView>(`/api/knowledge-bases/${kbId}`)
}

/** 知识库新建/编辑入参（字段名与后端 KbUpsertRequest 对齐；策略字段可空→后端回落默认） */
export interface KbUpsertPayload {
  name: string
  description?: string
  defaultStrategy?: string
  defaultTargetLength?: number
  defaultOverlap?: number
  defaultHeadingLevel?: number
}

export function createKb(data: KbUpsertPayload): Promise<KbView> {
  return request<KbView>('/api/knowledge-bases', { method: 'POST', body: JSON.stringify(data) })
}

// id 统一为 string：雪花 id 超出 JS 安全整数范围，必须原样透传（M1-001）
export function updateKb(id: string, data: KbUpsertPayload): Promise<KbView> {
  return request<KbView>(`/api/knowledge-bases/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

export function deleteKb(id: string): Promise<void> {
  return request<void>(`/api/knowledge-bases/${id}`, { method: 'DELETE' })
}

/** 问答配置（功能设计 4.5 五项；无配置行时后端返回内置默认） */
export interface QaConfigView {
  systemPrompt: string
  topN: number
  threshold: number
  citationEnabled: boolean
  /** 知识库显式检索方式（null=跟随全局） */
  retrievalMode: string | null
  /** 知识库显式精排开关（null=跟随全局） */
  rerankEnabled: boolean | null
  /** 知识库显式 Query 改写开关（null=跟随全局；B1/V15） */
  queryRewriteEnabled: boolean | null
  /** inherit / doc / table / custom */
  preset: string
  effectiveRetrievalMode: string
  effectiveRerankEnabled: boolean
  /** 实际生效的 Query 改写开关（KB 三态 > 全局） */
  effectiveQueryRewriteEnabled: boolean
  /** 库体检：片段数与阈值 */
  chunkCount: number
  hybridMinChunks: number
  hybridWarnChunks: number
  /** 非阻断提示（片段偏少） */
  retrievalWarning: string | null
  /** P0 强制开，接口层拒绝改 false——前端置灰 */
  refusalEnabled: boolean
  /** 默认提示词模板（"恢复默认"按钮数据源，后端下发防漂移） */
  defaultSystemPrompt: string
}

export function getQaConfig(kbId: string): Promise<QaConfigView> {
  return request<QaConfigView>(`/api/knowledge-bases/${kbId}/qa-config`)
}

/** 写入不含 refusalEnabled（强制开，后端拒收 false；不传即保持开） */
export interface QaConfigPayload {
  systemPrompt: string
  topN: number
  threshold: number
  citationEnabled: boolean
  /** 检索策略：preset=doc/table/custom/inherit；custom 时用下面两项显式值 */
  preset?: string
  retrievalMode?: string | null
  rerankEnabled?: boolean | null
  /** Query 改写三态：inherit/on/off（B1/V15；custom 时生效） */
  queryRewriteMode?: string | null
}

export function updateQaConfig(kbId: string, data: QaConfigPayload): Promise<QaConfigView> {
  return request<QaConfigView>(`/api/knowledge-bases/${kbId}/qa-config`, {
    method: 'PUT',
    body: JSON.stringify(data),
  })
}

export function getAuthorizations(kbId: string): Promise<AuthorizedUserView[]> {
  return request<AuthorizedUserView[]>(`/api/knowledge-bases/${kbId}/authorizations`)
}

export function saveAuthorizations(kbId: string, userIds: string[]): Promise<void> {
  return request<void>(`/api/knowledge-bases/${kbId}/authorizations`, {
    method: 'PUT',
    body: JSON.stringify({ userIds }),
  })
}
