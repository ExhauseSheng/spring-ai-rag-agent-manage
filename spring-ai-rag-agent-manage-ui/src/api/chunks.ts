import { request } from '@/api/http'

/**
 * 分段管理 API（M2，功能设计 §6 契约 #11 #12）。
 * 列表按授权（20/页）；增删改仅管理员（后端 @PreAuthorize 兜底）。
 */

export interface ChunkView {
  id: string
  seq: number
  content: string
  charCount: number
  /** 来源位置：章节标题链 / "第N页"，无则 null（前端显示 -） */
  sourceRef: string | null
  updatedAt: string | null
}

/** 分页出参（后端 ChunkService.Page） */
export interface ChunkPage {
  total: number
  size: number
  page: number
  list: ChunkView[]
}

/** 分段分页列表（契约 #11；page 从 1 起，固定 20/页） */
export function listChunks(docId: string, page: number): Promise<ChunkPage> {
  return request<ChunkPage>(`/api/documents/${docId}/chunks?page=${page}`)
}

/**
 * 新增分段（契约 #12，管理员）。
 * @param afterSeq 插入位置：undefined=末尾；n=在第 n 号分段之后
 */
export function createChunk(docId: string, content: string, afterSeq?: number): Promise<ChunkView> {
  return request<ChunkView>(`/api/documents/${docId}/chunks`, {
    method: 'POST',
    body: JSON.stringify({ content, afterSeq }),
  })
}

/** 编辑分段（契约 #12，≤2000 字由后端裁决并给统一文案） */
export function updateChunk(chunkId: string, content: string): Promise<ChunkView> {
  return request<ChunkView>(`/api/chunks/${chunkId}`, {
    method: 'PUT',
    body: JSON.stringify({ content }),
  })
}

/** 删除分段（契约 #12，管理员；调用方负责二次确认） */
export function deleteChunk(chunkId: string): Promise<void> {
  return request<void>(`/api/chunks/${chunkId}`, { method: 'DELETE' })
}
