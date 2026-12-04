<script setup lang="ts">
import { nextTick, ref } from 'vue'

interface ChatMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  sources?: string[]
}

const kbOptions = [
  { value: '1', label: '产品手册知识库' },
  { value: '2', label: 'API 文档知识库' },
  { value: '3', label: '内部制度知识库' },
]
const selectedKb = ref('1')

const messages = ref<ChatMessage[]>([
  {
    id: 1,
    role: 'assistant',
    content: '您好，我是知识库问答助手（演示模式）。请选择左侧知识库后进行提问。',
  },
  {
    id: 2,
    role: 'user',
    content: '如何重置登录密码？',
  },
  {
    id: 3,
    role: 'assistant',
    content: '（演示模式）未连接后端，以下为占位回答：可在「个人中心-安全设置」中发起密码重置流程。',
    sources: ['产品使用手册v2.pdf 第 12 页', '常见问题FAQ.docx 第 3 节'],
  },
])

const input = ref('')
const listRef = ref<HTMLElement>()

async function handleSend() {
  const text = input.value.trim()
  if (!text) return
  messages.value.push({ id: Date.now(), role: 'user', content: text })
  input.value = ''
  await nextTick()
  scrollBottom()

  // 演示模式：本地写死回复，不调接口
  messages.value.push({
    id: Date.now() + 1,
    role: 'assistant',
    content: '（演示模式）未连接后端',
  })
  await nextTick()
  scrollBottom()
}

function scrollBottom() {
  listRef.value?.scrollTo({ top: listRef.value.scrollHeight, behavior: 'smooth' })
}
</script>

<template>
  <div class="chat-page">
    <el-card shadow="never" class="kb-panel">
      <template #header>
        <span>知识库选择</span>
      </template>
      <el-select v-model="selectedKb" class="kb-select">
        <el-option v-for="opt in kbOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
      </el-select>
      <p class="kb-tip">演示模式：下拉仅为 mock 选项，切换不加载真实数据。</p>
    </el-card>

    <el-card shadow="never" class="chat-panel">
      <div ref="listRef" class="message-list">
        <div
          v-for="msg in messages"
          :key="msg.id"
          class="message-row"
          :class="msg.role === 'user' ? 'is-user' : 'is-assistant'"
        >
          <div class="bubble">
            <div class="bubble-content">{{ msg.content }}</div>
            <div v-if="msg.sources && msg.sources.length" class="sources">
              <div class="sources-title">引用来源：</div>
              <div v-for="(s, i) in msg.sources" :key="i" class="source-item">· {{ s }}</div>
            </div>
          </div>
        </div>
      </div>

      <div class="input-bar">
        <el-input
          v-model="input"
          placeholder="请输入问题，Enter 发送（演示模式）"
          @keyup.enter="handleSend"
        />
        <el-button type="primary" @click="handleSend">发送</el-button>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.chat-page {
  display: flex;
  gap: 16px;
  height: calc(100vh - 120px);
}
.kb-panel {
  width: 260px;
  flex-shrink: 0;
}
.kb-select {
  width: 100%;
}
.kb-tip {
  margin-top: 12px;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.chat-panel {
  flex: 1;
  display: flex;
  flex-direction: column;
}
.chat-panel :deep(.el-card__body) {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  padding-bottom: 12px;
}
.message-list {
  flex: 1;
  overflow-y: auto;
  padding: 4px 8px;
}
.message-row {
  display: flex;
  margin-bottom: 14px;
}
.message-row.is-user {
  justify-content: flex-end;
}
.message-row.is-assistant {
  justify-content: flex-start;
}
.bubble {
  max-width: 70%;
  padding: 10px 14px;
  border-radius: 8px;
  font-size: 14px;
  line-height: 1.6;
}
.is-user .bubble {
  background: #409eff;
  color: #fff;
}
.is-assistant .bubble {
  background: #f4f4f5;
  color: #303133;
}
.sources {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed #dcdfe6;
  font-size: 12px;
  color: #909399;
}
.sources-title {
  font-weight: 600;
  color: #606266;
  margin-bottom: 4px;
}
.source-item {
  margin: 2px 0;
}
.input-bar {
  display: flex;
  gap: 8px;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid #ebeef5;
}
.input-bar .el-input {
  flex: 1;
}
</style>
