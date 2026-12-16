import { request } from '@/api/http'

/** 历史消息（role: user | assistant） */
export interface ChatHistoryMessage {
  role: 'user' | 'assistant'
  content: string
}

export interface ChatSessionView {
  sessionId: string
  messages: ChatHistoryMessage[]
}

/** 单条引用（答案中 [n] 对应分段） */
export interface ChatCitation {
  rank: number
  docId: string
  filename: string
  chunkId: string
  chunkSeq: number
  content: string
}

export interface ChatAnswer {
  answer: string
  citations: ChatCitation[]
  refusal: boolean
  sessionId: string
}

/** 读取当前会话（用户×知识库维度；不存在则服务端创建） */
export function getChatSession(kbId: string): Promise<ChatSessionView> {
  return request<ChatSessionView>(`/api/knowledge-bases/${kbId}/chat-session`)
}

/** 新建对话（清空历史与摘要） */
export function resetChatSession(kbId: string): Promise<ChatSessionView> {
  return request<ChatSessionView>(`/api/knowledge-bases/${kbId}/chat-session`, { method: 'POST' })
}

/** 提问（服务端自动带历史并压缩；引用开关关 → citations 为空；拒答 → refusal=true） */
export function askChat(kbId: string, question: string): Promise<ChatAnswer> {
  return request<ChatAnswer>(`/api/knowledge-bases/${kbId}/chat`, {
    method: 'POST',
    body: JSON.stringify({ question }),
  })
}