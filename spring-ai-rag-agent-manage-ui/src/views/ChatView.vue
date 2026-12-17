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

/**
 * 对话页（排期 M4 #5；功能设计 4.6）。
 * - 左侧知识库下拉（仅列当前用户可见库）；服务端按 用户×知识库 维度维护会话，刷新可续
 * - 发送中态、拒答气泡（固定话术、无引用区）、引用区 [查看原文] 抽屉
 * - "新建对话"清空历史与摘要；库被删 → 提示并禁用输入；未授权/异常 → toast 友好文案
 */

interface UiMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  citations?: ChatCitation[]
  refusal?: boolean
  pending?: boolean
}

const kbs = ref<KbView[]>([])
const selectedKb = ref('')
const messages = ref<UiMessage[]>([])
const input = ref('')
const sending = ref(false)
const kbUnavailable = ref(false) // 库被删/无权限 → 禁用输入
const listRef = ref<HTMLElement>()
const abortController = ref<AbortController | null>(null)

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
    messages.value = view.messages.map((m, i) => ({
      id: Date.now() + i,
      role: m.role,
      content: m.content,
    }))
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

// ===== 引用抽屉 =====
const drawerVisible = ref(false)
const drawerCitation = ref<ChatCitation | null>(null)

function openCitation(c: ChatCitation) {
  drawerCitation.value = c
  drawerVisible.value = true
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
        <div class="drawer-content">{{ drawerCitation.content }}</div>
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
</style>