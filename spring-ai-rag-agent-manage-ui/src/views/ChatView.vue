<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { listKbs, type KbView } from '@/api/knowledge'
import {
  getChatSession,
  resetChatSession,
  streamChat,
  type ChatCitation,
} from '@/api/chat'
import { ApiError } from '@/api/http'
import { myFeedback, submitFeedback, type FeedbackView } from '@/api/feedback'
import { renderHighlighted } from '@/utils/highlight'
import { clientFeedbackKey } from '@/utils/feedbackKey'

/**
 * 对话页（排期 M4 #5；功能设计 4.6）。
 * - 左侧知识库下拉（仅列当前用户可见库）；服务端按 用户×知识库 维度维护会话，刷新可续
 * - 发送中态、拒答气泡（固定话术、无引用区）、引用区 [查看原文] 抽屉
 * - "新建对话"清空历史与摘要；库被删 → 提示并禁用输入；未授权/异常 → toast 友好文案
 */

interface FeedbackState {
  rating?: 'UP' | 'DOWN'
  reason?: string
  comment?: string
  showReason?: boolean
  loading?: boolean
  submitted?: boolean
}

interface UiMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  citations?: ChatCitation[]
  refusal?: boolean
  pending?: boolean
  /** 本次检索 trace id（G8c 反馈关联；历史消息/异常时可为空） */
  traceId?: string | null
  /** 助手消息稳定身份（e:{eventId}；S24） */
  messageKey?: string | null
  /** 稳定幂等键（m:{sessionId}#{messageKey}；G8c/S22/S24） */
  clientKey?: string
  feedback?: FeedbackState
}

const FEEDBACK_REASONS = ['答非所问', '信息过时', '引用不对', '其他']

const kbs = ref<KbView[]>([])
const selectedKb = ref('')
const messages = ref<UiMessage[]>([])
const input = ref('')
const sending = ref(false)
const kbUnavailable = ref(false) // 库被删/无权限 → 禁用输入
const listRef = ref<HTMLElement>()
const abortController = ref<AbortController | null>(null)
const sessionId = ref('')

const canSend = computed(
  () => !!selectedKb.value && !sending.value && !kbUnavailable.value && input.value.trim().length > 0,
)

const KB_STORAGE_KEY = 'chat-selected-kb'

async function loadKbs() {
  try {
    kbs.value = await listKbs()
    const remembered = sessionStorage.getItem(KB_STORAGE_KEY)
    const initial = remembered && kbs.value.some((k) => k.id === remembered)
      ? remembered
      : kbs.value[0]?.id || ''
    if (initial) {
      selectedKb.value = initial
      await loadSession()
    }
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载知识库失败')
  }
}

/** 读取当前会话历史（刷新/切库后续接） */
async function loadSession() {
  if (!selectedKb.value) return
  kbUnavailable.value = false
  try {
    const view = await getChatSession(selectedKb.value)
    sessionId.value = view.sessionId || ''
    messages.value = view.messages.map((m, i) => ({
      id: Date.now() + i,
      role: m.role,
      content: m.content,
      messageKey: m.messageKey ?? null,
    }))
    await prefillFeedback(view.sessionId)
    await nextTick()
    scrollBottom()
  } catch (e) {
    if (e instanceof ApiError && e.code === 404) {
      kbUnavailable.value = true
      ElMessage.error('该知识库已被删除')
      messages.value = []
    } else if (e instanceof ApiError && e.code === 403) {
      kbUnavailable.value = true
      ElMessage.error('无权限访问该知识库')
      messages.value = []
    } else {
      ElMessage.error(e instanceof ApiError ? e.message : '加载会话失败')
    }
  }
}

watch(selectedKb, async (val, old) => {
  if (val === old) return
  sessionStorage.setItem(KB_STORAGE_KEY, val)
  messages.value = []
  input.value = ''
  await loadSession()
})

/** 新建对话：清空历史与摘要（服务端删除旧会话并重建） */
async function handleNewChat() {
  if (!selectedKb.value) return
  try {
    await resetChatSession(selectedKb.value)
    messages.value = []
    input.value = ''
    kbUnavailable.value = false
    ElMessage.success('已开始新对话')
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '新建对话失败')
  }
}

async function send() {
  if (!canSend.value) return
  const question = input.value.trim()
  input.value = ''
  sending.value = true

  messages.value.push({ id: Date.now(), role: 'user', content: question })
  const pendingId = Date.now() + 1
  messages.value.push({ id: pendingId, role: 'assistant', content: '', pending: true })
  await nextTick()
  scrollBottom()

  const controller = new AbortController()
  abortController.value = controller
  let gotText = false

  try {
    await streamChat(
      selectedKb.value,
      question,
      {
        onMeta(meta) {
          const idx = messages.value.findIndex((m) => m.id === pendingId)
          if (idx < 0) return
          const m = messages.value[idx]
          m.pending = false
          m.refusal = meta.refusal
          sessionId.value = meta.sessionId || sessionId.value
          if (meta.traceId) m.traceId = meta.traceId
          if (meta.citations && meta.citations.length) m.citations = meta.citations
        },
        onDelta(content) {
          const idx = messages.value.findIndex((m) => m.id === pendingId)
          if (idx < 0) return
          gotText = true
          const m = messages.value[idx]
          m.pending = false
          m.content += content
          void nextTick().then(scrollBottom)
        },
        onDone(done) {
          const idx = messages.value.findIndex((m) => m.id === pendingId)
          if (idx < 0) return
          const m = messages.value[idx]
          m.citations = done.citations
          m.refusal = done.refusal
          m.pending = false
          if (done.traceId) m.traceId = done.traceId
          if (done.messageKey) m.messageKey = done.messageKey
          m.clientKey = keyForMessage(m)
        },
      },
      controller.signal,
    )
  } catch (e) {
    const idx = messages.value.findIndex((m) => m.id === pendingId)
    if (e instanceof DOMException && e.name === 'AbortError') {
      // 用户点「停止生成」：保留已收到的部分文本
      if (idx >= 0) {
        const m = messages.value[idx]
        m.pending = false
        if (!m.content) m.content = '（已停止生成）'
      }
      ElMessage.info('已停止生成')
    } else if (e instanceof ApiError && e.code === 404) {
      if (idx >= 0) messages.value[idx].pending = false
      kbUnavailable.value = true
      ElMessage.error('该知识库已被删除，无法继续问答')
    } else if (!gotText) {
      // 完全没有输出：移除占位气泡，问题文本放回输入框便于重试
      messages.value = messages.value.filter((m) => m.id !== pendingId)
      input.value = question
      ElMessage.error(e instanceof ApiError ? e.message : '发送失败，请稍后重试')
    } else {
      // 已有部分输出：保留气泡并提示错误
      if (idx >= 0) messages.value[idx].pending = false
      ElMessage.error(e instanceof ApiError ? e.message : '生成中断，请稍后重试')
    }
  } finally {
    if (abortController.value === controller) abortController.value = null
    sending.value = false
    await nextTick()
    scrollBottom()
  }
}

/** 停止生成：中止 fetch → 服务端 SseEmitter 断开回调 dispose 上游并记录已收到部分用量 */
function stop() {
  abortController.value?.abort()
}

// ===== 引用抽屉（原文高亮 G8b） =====
const drawerVisible = ref(false)
const drawerCitation = ref<ChatCitation | null>(null)
const drawerContentRef = ref<HTMLElement>()
const drawerHtml = computed(() =>
  drawerCitation.value
    ? renderHighlighted(drawerCitation.value.content, drawerCitation.value.highlights)
    : '',
)

function openCitation(c: ChatCitation) {
  drawerCitation.value = c
  drawerVisible.value = true
  // 抽屉动画后再滚到首处命中
  void nextTick(() => {
    setTimeout(() => {
      drawerContentRef.value?.querySelector('mark')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
    }, 60)
  })
}

// ===== 答案反馈（G8c） =====
function canFeedback(m: UiMessage): boolean {
  return m.role === 'assistant' && !m.pending && !!m.content
}

function rateUp(m: UiMessage) {
  void sendFeedback(m, 'UP')
}

function rateDown(m: UiMessage) {
  m.feedback = {
    ...m.feedback,
    rating: 'DOWN',
    showReason: true,
    submitted: false,
  }
}

async function confirmDown(m: UiMessage) {
  await sendFeedback(m, 'DOWN', m.feedback?.reason, m.feedback?.comment)
}

/** 会话内助手消息序号（messageKey 缺失时的兜底 q{n}）。 */
function assistantIndexOf(target: UiMessage): number {
  let index = 0
  for (const m of messages.value) {
    if (m.role !== 'assistant' || !m.content) continue
    if (m.id === target.id) return index
    index++
  }
  return index
}

/** 助手消息的稳定 clientKey；优先 e:{eventId}，缺失才退化为 q{n}（S24）。 */
function keyForMessage(m: UiMessage): string | undefined {
  if (!sessionId.value) return undefined
  const stableId = m.messageKey || `q${assistantIndexOf(m)}`
  return clientFeedbackKey(sessionId.value, stableId)
}

/**
 * 刷新/切库后回填历史消息的反馈状态（S22/S24）：
 * 历史消息没有 traceId，用后端回传的 messageKey（e:{eventId}）生成 clientKey 对齐；
 * 不再对答案正文做 hash，避免渲染差异导致 key 漂移、预显失效或重复插行。
 */
async function prefillFeedback(sid: string) {
  if (!sid) return
  try {
    const list = await myFeedback(sid)
    const byKey = new Map<string, FeedbackView>()
    for (const f of list) {
      if (f.clientKey) byKey.set(f.clientKey, f)
    }
    let assistantIndex = 0
    for (const m of messages.value) {
      if (m.role !== 'assistant' || !m.content) continue
      const stableId = m.messageKey || `q${assistantIndex}`
      assistantIndex++
      const key = clientFeedbackKey(sid, stableId)
      m.clientKey = key
      const f = byKey.get(key)
      if (f && (f.rating === 'UP' || f.rating === 'DOWN')) {
        m.feedback = {
          rating: f.rating as 'UP' | 'DOWN',
          reason: f.reason ?? undefined,
          comment: f.comment ?? undefined,
          submitted: true,
        }
      }
    }
  } catch {
    // 预显失败不影响聊天主流程
  }
}

async function sendFeedback(m: UiMessage, rating: 'UP' | 'DOWN', reason?: string, comment?: string) {
  if (m.feedback?.loading) return
  if (!m.traceId && !sessionId.value) {
    ElMessage.error('当前会话已失效，无法反馈')
    return
  }
  const clientKey = m.clientKey || keyForMessage(m)
  m.clientKey = clientKey
  m.feedback = { ...m.feedback, rating, loading: true }
  try {
    await submitFeedback({
      traceId: m.traceId,
      sessionId: sessionId.value || null,
      clientKey,
      rating,
      reason,
      comment: comment?.trim() || undefined,
    })
    m.feedback = { rating, reason, comment, submitted: true, showReason: false, loading: false }
    ElMessage.success('反馈已提交，可点击修改')
  } catch (e) {
    m.feedback = { ...m.feedback, loading: false }
    ElMessage.error(e instanceof ApiError ? e.message : '反馈提交失败')
  }
}

function scrollBottom() {
  listRef.value?.scrollTo({ top: listRef.value.scrollHeight, behavior: 'smooth' })
}

onMounted(loadKbs)
</script>

<template>
  <div class="chat-page">
    <!-- 左：知识库选择 -->
    <el-card shadow="never" class="side">
      <div class="side-title">知识库</div>
      <el-select
        v-model="selectedKb"
        placeholder="选择知识库"
        style="width: 100%"
        :disabled="sending"
      >
        <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
      </el-select>
      <div v-if="!kbs.length" class="side-empty">暂无可问答的知识库</div>
      <el-button class="new-chat" :disabled="!selectedKb || sending" @click="handleNewChat">
        新建对话
      </el-button>
      <div class="side-hint">每轮问答只检索当前问题；刷新后历史自动恢复</div>
    </el-card>

    <!-- 右：对话窗口 -->
    <el-card shadow="never" class="main">
      <div ref="listRef" class="message-list">
        <el-empty
          v-if="!messages.length"
          description="选择知识库后输入问题开始对话"
        />
        <div
          v-for="m in messages"
          :key="m.id"
          class="bubble-row"
          :class="m.role === 'user' ? 'row-user' : 'row-assistant'"
        >
          <div class="bubble" :class="[m.role, m.refusal ? 'refusal' : '']">
            <template v-if="m.pending">
              <span class="thinking">正在思考…</span>
            </template>
            <template v-else>
              <div class="bubble-text">{{ m.content }}</div>
              <!-- 引用区（拒答不显示；引用开关关 → 后端已返回空列表） -->
              <div v-if="m.role === 'assistant' && m.citations && m.citations.length" class="citations">
                <div v-for="c in m.citations" :key="c.rank" class="citation-item">
                  来源：《{{ c.filename }}》分段 #{{ c.chunkSeq }}
                  <el-button link type="primary" size="small" @click="openCitation(c)">
                    查看原文
                  </el-button>
                </div>
              </div>

              <!-- 答案反馈（G8c）：每条回答下方 👍/👎；提交后高亮选中、可修改 -->
              <div v-if="canFeedback(m)" class="feedback-row">
                <button
                  type="button"
                  class="feedback-btn"
                  :class="{ active: m.feedback?.rating === 'UP' }"
                  :disabled="m.feedback?.loading"
                  @click="rateUp(m)"
                >
                  👍 有帮助
                </button>
                <button
                  type="button"
                  class="feedback-btn"
                  :class="{ active: m.feedback?.rating === 'DOWN' }"
                  :disabled="m.feedback?.loading"
                  @click="rateDown(m)"
                >
                  👎 待改进
                </button>
                <span v-if="m.feedback?.submitted" class="feedback-done">
                  已反馈{{ m.feedback.reason ? `（${m.feedback.reason}）` : '' }}，可点击修改
                </span>
              </div>

              <!-- 点 👎 后展开原因选择 -->
              <div v-if="m.feedback && m.feedback.showReason" class="feedback-reason">
                <el-radio-group v-model="m.feedback.reason" size="small">
                  <el-radio-button v-for="r in FEEDBACK_REASONS" :key="r" :label="r">
                    {{ r }}
                  </el-radio-button>
                </el-radio-group>
                <el-input
                  v-model="m.feedback.comment"
                  size="small"
                  maxlength="500"
                  placeholder="补充说明（可选）"
                  class="feedback-comment"
                />
                <el-button
                  size="small"
                  type="primary"
                  :loading="m.feedback.loading"
                  @click="confirmDown(m)"
                >
                  提交反馈
                </el-button>
                <el-button size="small" @click="m.feedback.showReason = false">取消</el-button>
              </div>
            </template>
          </div>
        </div>
      </div>

      <div class="input-row">
        <el-input
          v-model="input"
          type="textarea"
          :rows="2"
          resize="none"
          :disabled="!selectedKb || sending || kbUnavailable"
          :placeholder="kbUnavailable ? '该知识库不可用' : '输入问题，回车发送'"
          @keydown.enter.exact.prevent="send"
        />
        <el-button v-if="sending" type="warning" @click="stop">停止生成</el-button>
        <el-button type="primary" :loading="sending" :disabled="!canSend" @click="send">
          发送
        </el-button>
      </div>
    </el-card>

    <!-- 引用原文抽屉 -->
    <el-drawer v-model="drawerVisible" title="引用原文" size="420px">
      <template v-if="drawerCitation">
        <div class="drawer-meta">
          《{{ drawerCitation.filename }}》 分段 #{{ drawerCitation.chunkSeq }}
          （引用 [{{ drawerCitation.rank }}]）
        </div>
        <!-- 只允许渲染 highlight.ts 产出的“已转义 + mark”HTML（G8b XSS 防线） -->
        <div ref="drawerContentRef" class="drawer-content" v-html="drawerHtml"></div>
        <div v-if="drawerHtml === ''" class="drawer-empty">该引用暂无原文</div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.chat-page {
  display: flex;
  gap: 16px;
  height: calc(100vh - 140px);
}
.side {
  width: 260px;
  flex-shrink: 0;
}
.side-title {
  font-weight: 600;
  margin-bottom: 10px;
}
.side-empty {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
}
.new-chat {
  width: 100%;
  margin-top: 12px;
}
.side-hint {
  margin-top: 12px;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.message-list {
  flex: 1;
  overflow-y: auto;
  padding: 4px 8px 12px;
}
.bubble-row {
  display: flex;
  margin-bottom: 14px;
}
.row-user {
  justify-content: flex-end;
}
.row-assistant {
  justify-content: flex-start;
}
.bubble {
  max-width: 78%;
  padding: 10px 14px;
  border-radius: 10px;
  font-size: 14px;
  line-height: 1.7;
  word-break: break-word;
}
.bubble.user {
  background: #409eff;
  color: #fff;
  border-top-right-radius: 2px;
}
.bubble.assistant {
  background: #f4f4f5;
  color: #303133;
  border-top-left-radius: 2px;
}
.bubble.refusal {
  background: #fdf6ec;
  color: #b88230;
}
.bubble-text {
  white-space: pre-wrap;
}
.thinking {
  color: #909399;
}
.citations {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed #dcdfe6;
}
.citation-item {
  font-size: 12px;
  color: #606266;
  line-height: 1.9;
}
.feedback-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}
.feedback-btn {
  border: 1px solid #dcdfe6;
  background: #fff;
  color: #606266;
  border-radius: 14px;
  padding: 2px 10px;
  font-size: 12px;
  cursor: pointer;
  line-height: 1.6;
}
.feedback-btn:hover {
  border-color: #409eff;
  color: #409eff;
}
.feedback-btn.active {
  border-color: #409eff;
  background: #ecf5ff;
  color: #409eff;
}
.feedback-btn:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}
.feedback-done {
  color: #67c23a;
  font-size: 12px;
}
.feedback-reason {
  margin-top: 8px;
  padding: 8px;
  background: #fafafa;
  border: 1px dashed #dcdfe6;
  border-radius: 6px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.feedback-comment {
  max-width: 360px;
}
.input-row {
  display: flex;
  gap: 12px;
  align-items: flex-end;
  padding-top: 12px;
  border-top: 1px solid #ebeef5;
}
.drawer-meta {
  color: #606266;
  font-size: 13px;
  margin-bottom: 10px;
}
.drawer-content {
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 13px;
  line-height: 1.8;
}
.drawer-content :deep(mark) {
  background: #ffe58f;
  color: #303133;
  padding: 0 1px;
  border-radius: 2px;
}
.drawer-empty {
  color: #909399;
  font-size: 12px;
}
</style>