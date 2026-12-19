/**
 * 反馈稳定 key（P1.1-S24）。
 *
 * 不再对答案正文做哈希（渲染差异会让 key 漂移）。助手消息的稳定身份由后端提供：
 * - 历史消息：`e:{ai_session_event.id}`（UUID，刷新/重建稳定）；
 * - 实时回答：done 事件回传同一 `messageKey`；
 * - 极端兜底：`q{会话内助手消息序号}`。
 *
 * clientKey = `m:{sessionId}#{messageKey}`；服务端只校验 session 前缀与字符白名单，
 * 权限仍由 session/trace 归属决定。
 */
export function clientFeedbackKey(sessionId: string, messageKey: string): string {
  return `m:${sessionId}#${messageKey}`
}