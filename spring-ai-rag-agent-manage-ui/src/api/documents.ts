import { clearToken, getToken, request } from '@/api/http'

/**
 * 文档管理 API（M2，功能设计 §6 契约 #7~#10）。
 * id 均为雪花 Long 的字符串形式（后端全局序列化定制，M1-001）。
 */

/** 解析状态机状态（后端 ParseStatus 枚举名） */
export type DocStatus = 'PARSING' | 'SUCCESS' | 'FAILED'

/** OCR 状态（后端 ocr_status；null=无需 OCR） */
export type OcrStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'PARTIAL' | 'FAILED'

/** 分段策略类型（后端 SplitStrategyType 枚举名） */
export type SplitStrategy = 'RECURSIVE_SEPARATOR' | 'FIXED_LENGTH' | 'PARAGRAPH' | 'HEADING'

export interface DocView {
  id: string
  filename: string
  ext: string
  sizeBytes: number
  status: DocStatus
  failReason: string | null
  ocrStatus: OcrStatus | null
  ocrPagesDone: number | null
  ocrPagesTotal: number | null
  ocrEngine: string | null
  ocrFailReason: string | null
  chunkCount: number
  splitStrategy: SplitStrategy
  splitTargetLength: number
  splitOverlap: number
  splitHeadingLevel: number
  uploadedByName: string | null
  createdAt: string | null
}

/** 上传时的分段策略参数（全部可选，缺省回落库默认） */
export interface SplitOptions {
  strategy?: SplitStrategy
  targetLength?: number
  overlap?: number
  headingLevel?: number
}

/** 文档列表（按授权，契约 #7） */
export function listDocuments(kbId: string): Promise<DocView[]> {
  return request<DocView[]>(`/api/knowledge-bases/${kbId}/documents`)
}

/**
 * 批量上传（契约 #8，管理员）：multipart，单次 ≤10 个、单文件 ≤50MB、格式白名单。
 * 后端逐文件校验并各自提交异步解析任务（失败隔离）。
 */
export async function uploadDocuments(kbId: string, files: File[], opts: SplitOptions = {}): Promise<DocView[]> {
  const fd = new FormData()
  files.forEach((f) => fd.append('files', f))
  if (opts.strategy) fd.append('strategy', opts.strategy)
  if (opts.targetLength != null) fd.append('targetLength', String(opts.targetLength))
  if (opts.overlap != null) fd.append('overlap', String(opts.overlap))
  if (opts.headingLevel != null) fd.append('headingLevel', String(opts.headingLevel))

  const headers: Record<string, string> = {}
  const token = getToken()
  if (token) headers['Authorization'] = `Bearer ${token}`
  // 注意：不设 Content-Type——让浏览器自动带 boundary
  const res = await fetch(`/api/knowledge-bases/${kbId}/documents`, {
    method: 'POST',
    headers,
    body: fd,
  })
  const body = await res.json()
  if (body.code === 401) {
    clearToken()
    localStorage.removeItem('user')
    if (!location.pathname.startsWith('/login')) location.href = '/login'
    throw new Error(body.message || '登录已失效')
  }
  if (body.code !== 0) {
    throw new Error(body.message || '上传失败')
  }
  return body.data as DocView[]
}

/** 文档详情（分段页头部，按授权） */
export function getDocument(docId: string): Promise<DocView> {
  return request<DocView>(`/api/documents/${docId}`)
}

/** 重新解析（契约 #9，管理员；沿用文档自身策略） */
export function reparseDocument(docId: string): Promise<DocView> {
  return request<DocView>(`/api/documents/${docId}/reparse`, { method: 'PUT' })
}

/** 删除文档（契约 #10，管理员；级联分段与存储对象） */
export function deleteDocument(docId: string): Promise<void> {
  return request<void>(`/api/documents/${docId}`, { method: 'DELETE' })
}

/**
 * 下载原文件（契约 #10，按授权——普通用户已拍板允许下载）。
 * fetch 带鉴权头取 blob 后触发浏览器保存（无法用 <a href> 直链，需带 token）。
 */
export async function downloadDocument(docId: string, filename: string): Promise<void> {
  const res = await fetch(`/api/documents/${docId}/download`, {
    headers: { Authorization: `Bearer ${getToken()}` },
  })
  if (!res.ok) {
    let msg = '下载失败'
    try {
      const body = await res.json()
      msg = body.message || msg
    } catch {
      /* 非 JSON 响应（如网关错误），保留默认文案 */
    }
    throw new Error(msg)
  }
  const blob = await res.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}
