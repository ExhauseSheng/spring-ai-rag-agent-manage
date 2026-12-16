import { request } from '@/api/http'

/** 文档解析状态（与后端 ParseStatus 枚举名一致） */
export type DashboardDocStatus = 'PARSING' | 'SUCCESS' | 'FAILED'

/** 最近上传（后端最多 5 条，created_at DESC, id DESC） */
export interface DashboardRecentDocument {
  /** 雪花 id 为 19 位 Long，后端以 JSON 字符串下发 */
  id: string
  filename: string
  kbId: string
  kbName: string
  status: DashboardDocStatus
  createdAt: string
}

/** 解析失败文档（后端最多 100 条；弹窗数据源） */
export interface DashboardFailedDocument {
  id: string
  filename: string
  kbId: string
  kbName: string
  failReason: string | null
  createdAt: string
}

/** 首页概览：4 个计数均为 JSON number（后端 int），id 均为 string */
export interface DashboardOverview {
  kbCount: number
  docCount: number
  docFailedCount: number
  todayQaCount: number
  recentDocuments: DashboardRecentDocument[]
  failedDocuments: DashboardFailedDocument[]
}

export function getDashboardOverview(): Promise<DashboardOverview> {
  return request<DashboardOverview>('/api/dashboard/overview')
}