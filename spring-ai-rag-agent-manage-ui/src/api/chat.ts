import { ApiError, clearToken, getToken, request } from '@/api/http'

/** 历史消息（role: user | assistant） */
export interface ChatHistoryMessage {
  role: 'user' | 'assistant'
  content: string
  /** 助手消息稳定身份（`e:{eventId}`；user 消息为 null）- S24 */
  messageKey?: string | null
}

export interface ChatSessionView {
  sessionId: string
  messages: ChatHistoryMessage[]
}

/** 答案原文高亮区间（G8b；后端只给偏移，前端转义后再插 mark） */
export interface CitationHighlightRange {
  start: number
  end: number
}

/** 单条引用（答案中 [n] 对应分段） */
export interface ChatCitation {
  rank: number
  docId: string
  filename: string
  chunkId: string
  chunkSeq: number
  content: string
  /** 句子级匹配得到的原文高亮区间；无命中为空数组 */
  highlights?: CitationHighlightRange[] | null
}

export interface ChatAnswer {
  answer: string
  citations: ChatCitation[]
  refusal: boolean
  sessionId: string
  /** 本次检索 trace id（G8c 反馈关联；可能为 null） */
  traceId?: string | null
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

// ===== 流式问答（P1.1 G8a，SSE；复用 http.ts 的 token / 401·403 处理） =====

export interface ChatStreamMeta {
  sessionId: string
  /** 本次检索 trace id（G8c 反馈关联） */
  traceId?: string | null
  citations: ChatCitation[]
  refusal: boolean
}

export interface ChatStreamUsage {
  model?: string
  promptTokens?: number
  completionTokens?: number
  totalTokens?: number
  cacheReadTokens?: number
  cacheWriteTokens?: number
  costUsd?: number
  pricingPhase?: string
}

export interface ChatStreamDone {
  citations: ChatCitation[]
  refusal: boolean
  /** 本次检索 trace id（G8c 反馈关联） */
  traceId?: string | null
  /** 助手消息稳定身份（`e:{eventId}`，S24：刷新后用同一 key 预显/更新反馈） */
  messageKey?: string | null
  usage: ChatStreamUsage | null
}

export interface ChatStreamHandlers {
  onMeta?: (meta: ChatStreamMeta) => void
  onDelta?: (content: string) => void
  onDone?: (done: ChatStreamDone) => void
}

async function throwHttpError(res: Response): Promise<never> {
  let body: { code?: number; message?: string } | null = null
  try {
    body = (await res.json()) as { code?: number; message?: string }
  } catch {
    body = null
  }
  const code = body?.code ?? res.status
  const message = body?.message || '请求失败'
  if (code === 401) {
    clearToken()
    localStorage.removeItem('user')
    if (!location.pathname.startsWith('/login')) {
      location.href = '/login'
    }
  }
  if (code === 403 && !location.pathname.startsWith('/403')) {
    location.href = `/403?from=${encodeURIComponent(location.pathname + location.search)}`
  }
  throw new ApiError(code, message)
}

/**
 * 流式提问（POST + 原生 fetch + ReadableStream 解析 SSE，JWT 走 Authorization header）。
 * 事件 meta → delta* → done；服务端 error 事件以 ApiError 抛出；客户端 abort 以 AbortError 抛出。
 */
export async function streamChat(
  kbId: string,
  question: string,
  handlers: ChatStreamHandlers = {},
  signal?: AbortSignal,
): Promise<ChatStreamDone | null> {
  const token = getToken()
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
  }
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }

  let res: Response
  try {
    res = await fetch(`/api/knowledge-bases/${kbId}/chat/stream`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ question }),
      signal,
    })
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e
    throw new ApiError(0, '网络错误，请检查服务是否可用')
  }

  if (!res.ok || !res.body) {
    await throwHttpError(res)
  }

  const reader = res.body!.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let doneResult: ChatStreamDone | null = null

  const dispatch = (block: string) => {
    let event = 'message'
    const dataLines: string[] = []
    for (const rawLine of block.split('\n')) {
      const line = rawLine.replace(/\r$/, '')
      if (!line || line.startsWith(':')) continue
      const idx = line.indexOf(':')
      const field = idx < 0 ? line : line.slice(0, idx)
      const value = idx < 0 ? '' : line.slice(idx + 1).replace(/^ /, '')
      if (field === 'event') event = value
      else if (field === 'data') dataLines.push(value)
    }
    if (!dataLines.length) return
    const dataStr = dataLines.join('\n')
    let payload: unknown = dataStr
    try {
      payload = JSON.parse(dataStr)
    } catch {
      // 非 JSON 也按文本处理
    }
    if (event === 'meta') {
      handlers.onMeta?.(payload as ChatStreamMeta)
    } else if (event === 'delta') {
      const content =
        typeof payload === 'object' && payload !== null && 'content' in payload
          ? String((payload as { content?: unknown }).content ?? '')
          : String(payload ?? '')
      handlers.onDelta?.(content)
    } else if (event === 'done') {
      doneResult = payload as ChatStreamDone
      handlers.onDone?.(doneResult)
    } else if (event === 'error') {
      const p = payload as { code?: number; message?: string }
      throw new ApiError(p?.code ?? 500, p?.message || '流式问答失败')
    }
  }

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      let sep = buffer.indexOf('\n\n')
      while (sep >= 0) {
        const block = buffer.slice(0, sep)
        buffer = buffer.slice(sep + 2)
        dispatch(block)
        sep = buffer.indexOf('\n\n')
      }
    }
    buffer += decoder.decode()
    if (buffer.trim()) dispatch(buffer)
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e
    throw e
  } finally {
    try {
      reader.releaseLock()
    } catch {
      // ignore
    }
  }
  return doneResult
}