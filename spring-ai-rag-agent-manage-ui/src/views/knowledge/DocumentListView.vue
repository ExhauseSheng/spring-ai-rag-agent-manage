<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  deleteDocument,
  downloadDocument,
  listDocuments,
  reparseDocument,
  uploadDocuments,
  type DocView,
  type SplitStrategy,
} from '@/api/documents'
import { getKb, type KbView } from '@/api/knowledge'
import { ApiError } from '@/api/http'
import { useRequest } from '@/composables/useRequest'
import { useUserStore } from '@/stores/user'

/**
 * 文档管理页（知识库详情，功能设计 4.2；排期 M2 #6 #7）。
 * - 上传弹窗：策略选择 + 参数联动 + 带出库默认
 * - 列表自动轮询（3~5s，仅在有"解析中"文档时），失败原因展示，解析中操作禁用
 * - 管理员：上传/重新解析/下载/删除；普通用户（被授权）：查看分段 + 下载（只读）
 */

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin())

const kbId = computed(() => String(route.params.id ?? ''))
const kb = ref<KbView | null>(null)
const docs = ref<DocView[]>([])

// 列表加载统一走 useRequest；轮询用 run({silent}) 保持既有 4s 刷新时序
const { loading, error, run } = useRequest(() => listDocuments(kbId.value))

// ===== 轮询：仅当存在解析中文档时以 4s 间隔刷新（功能设计 4.2：3~5s 直至终态）=====
let pollTimer: number | null = null
const hasParsing = computed(() => docs.value.some((d) => d.status === 'PARSING'))

function startPolling() {
  stopPolling()
  pollTimer = window.setInterval(async () => {
    if (!hasParsing.value) {
      stopPolling()
      return
    }
    await loadDocs(true)
  }, 4000)
}

function stopPolling() {
  if (pollTimer != null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function loadDocs(silent = false) {
  const data = await run({ silent })
  if (data === undefined) return
  docs.value = data
  // 列表变化后维持轮询状态（有解析中则继续）——原时序不变
  if (hasParsing.value) startPolling()
  else stopPolling()
}

async function loadKb() {
  try {
    kb.value = await getKb(kbId.value)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载知识库失败')
    router.push('/knowledge')
  }
}

// ===== 上传弹窗 =====
const uploadVisible = ref(false)
const uploading = ref(false)
const selectedFiles = ref<File[]>([])

// 策略与参数（打开弹窗时带出库默认，可逐文档改选——功能设计 4.2）
const strategy = ref<SplitStrategy>('RECURSIVE_SEPARATOR')
const targetLength = ref(500)
const overlap = ref(50)
const headingLevel = ref(2)

const STRATEGY_OPTIONS: { value: SplitStrategy; label: string; desc: string }[] = [
  { value: 'RECURSIVE_SEPARATOR', label: '递归分隔符（通用，默认）', desc: '优先在空行、换行、句末标点处切断，尽量不在句子中间切' },
  { value: 'FIXED_LENGTH', label: '固定长度', desc: '每 N 字切一刀，相邻段重叠 M 字' },
  { value: 'PARAGRAPH', label: '按段落', desc: "以空行为界分段，过长段落再二次切" },
  { value: 'HEADING', label: '按标题层级', desc: '按文档标题/章节切分，标题作为该段上下文' },
]

// 参数联动：不同策略暴露不同参数（功能设计 4.2 参数表）
const showLengthParams = computed(() =>
  strategy.value === 'RECURSIVE_SEPARATOR' || strategy.value === 'FIXED_LENGTH')
const showParagraphParam = computed(() => strategy.value === 'PARAGRAPH')
const showHeadingParam = computed(() => strategy.value === 'HEADING')

// 格式白名单（与后端 ALLOWED_EXT 一致；上传前拦截并提示具体规则——验收项）
const ACCEPT_EXT = ['pdf', 'docx', 'doc', 'txt', 'md', 'xlsx', 'pptx']
const MAX_FILE_SIZE = 50 * 1024 * 1024 // 50MB
const MAX_FILES = 10

function openUpload() {
  // 带出库默认策略与参数
  if (kb.value) {
    strategy.value = (kb.value.defaultStrategy as SplitStrategy) || 'RECURSIVE_SEPARATOR'
    targetLength.value = kb.value.defaultTargetLength
    overlap.value = kb.value.defaultOverlap
    headingLevel.value = kb.value.defaultHeadingLevel
  }
  selectedFiles.value = []
  uploadVisible.value = true
}

function pickFiles(e: Event) {
  const input = e.target as HTMLInputElement
  const picked = Array.from(input.files ?? [])
  input.value = '' // 允许重复选择同名文件
  if (picked.length === 0) return

  // 预检：数量 / 格式 / 大小（前端第一道闸；后端双保险）
  if (selectedFiles.value.length + picked.length > MAX_FILES) {
    ElMessage.error(`单次最多上传 ${MAX_FILES} 个文件`)
    return
  }
  for (const f of picked) {
    const ext = (f.name.split('.').pop() || '').toLowerCase()
    if (!ACCEPT_EXT.includes(ext)) {
      ElMessage.error(`不支持的格式 .${ext}（支持：${ACCEPT_EXT.join(' ')}）`)
      return
    }
    if (f.size > MAX_FILE_SIZE) {
      ElMessage.error(`文件超过 50MB：${f.name}`)
      return
    }
  }
  selectedFiles.value = [...selectedFiles.value, ...picked]
}

function removeFile(idx: number) {
  selectedFiles.value.splice(idx, 1)
}

// 参数范围提示（与后端 SplitParams 断言同源）。
// M2-011：控件不再用 min/max 钳制，越界值（如 99）原样进入此校验并弹出范围提示
// ——排期验收口径为"越界参数被拒并提示范围"，钳制会让提示永远不可达；
// 同时 Number.isInteger 兼拦清空（null）与小数，保证发给后端的必为合法整数
function validateParams(): boolean {
  if (showLengthParams.value || showParagraphParam.value) {
    if (!Number.isInteger(targetLength.value) || targetLength.value < 100 || targetLength.value > 2000) {
      ElMessage.error('目标长度需在 100~2000 字之间')
      return false
    }
  }
  if (showLengthParams.value) {
    if (!Number.isInteger(overlap.value) || overlap.value < 0 || overlap.value > 500) {
      ElMessage.error('重叠长度需在 0~500 字之间')
      return false
    }
    if (overlap.value >= targetLength.value) {
      ElMessage.error('重叠长度必须小于目标长度')
      return false
    }
  }
  if (
    showHeadingParam.value &&
    (!Number.isInteger(headingLevel.value) || headingLevel.value < 1 || headingLevel.value > 6)
  ) {
    ElMessage.error('标题层级需在 1~6 级之间')
    return false
  }
  return true
}

async function submitUpload() {
  if (selectedFiles.value.length === 0) {
    ElMessage.error('请选择要上传的文件')
    return
  }
  if (!validateParams()) return

  uploading.value = true
  try {
    await uploadDocuments(kbId.value, selectedFiles.value, {
      strategy: strategy.value,
      targetLength: targetLength.value,
      overlap: overlap.value,
      headingLevel: headingLevel.value,
    })
    ElMessage.success('上传成功，正在解析')
    uploadVisible.value = false
    await loadDocs()
    startPolling() // 立即进入轮询
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : e instanceof Error ? e.message : '上传失败')
  } finally {
    uploading.value = false
  }
}

// ===== 行操作 =====

/** 解析中禁止重新解析/删除（功能设计 4.2 状态机；后端 409 兜底，前端先禁用） */
function isBusy(d: DocView): boolean {
  return d.status === 'PARSING'
}

async function handleReparse(d: DocView) {
  try {
    await ElMessageBox.confirm(
      `重新解析将按文档自身策略重新切分并替换现有分段，确认？`,
      '重新解析',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await reparseDocument(d.id)
    ElMessage.success('已重新提交解析')
    await loadDocs()
    startPolling()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '操作失败')
  }
}

async function handleDelete(d: DocView) {
  try {
    await ElMessageBox.confirm(
      `确认删除文档「${d.filename}」？将同时删除其下全部分段。`,
      '删除文档',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteDocument(d.id)
    ElMessage.success('已删除')
    await loadDocs()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

async function handleDownload(d: DocView) {
  try {
    await downloadDocument(d.id, d.filename)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '下载失败')
  }
}

function gotoChunks(d: DocView) {
  router.push(`/knowledge/${kbId.value}/documents/${d.id}/chunks`)
}

// ===== 展示辅助 =====

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

const STATUS_MAP: Record<DocView['status'], { label: string; type: 'warning' | 'success' | 'danger' }> = {
  PARSING: { label: '解析中', type: 'warning' },
  SUCCESS: { label: '解析成功', type: 'success' },
  FAILED: { label: '解析失败', type: 'danger' },
}

interface RowStatusInfo {
  label: string
  type: 'warning' | 'success' | 'danger'
  tooltip: string | null
  detail: string | null
}

/** 列表必须直接显示 OCR 的 PENDING/RUNNING/PARTIAL，不能只显示“解析成功”。 */
function statusInfo(row: DocView): RowStatusInfo {
  const done = row.ocrPagesDone ?? 0
  const total = row.ocrPagesTotal ?? 0
  if (row.ocrStatus === 'PARTIAL') {
    return {
      label: `部分成功 (${done}/${total} 页)`,
      type: 'warning',
      tooltip: row.ocrFailReason || '部分页面识别失败',
      detail: row.ocrFailReason,
    }
  }
  if (row.ocrStatus === 'RUNNING') {
    return { label: `识别中 ${done}/${total} 页`, type: 'warning', tooltip: null, detail: null }
  }
  if (row.ocrStatus === 'PENDING') {
    return {
      label: '等待 OCR',
      type: 'warning',
      tooltip: row.ocrFailReason || '排队或等待显卡空闲',
      detail: null,
    }
  }
  const base = STATUS_MAP[row.status]
  return {
    label: base.label,
    type: base.type,
    tooltip: row.status === 'FAILED' ? row.failReason : null,
    detail: row.status === 'FAILED' ? row.failReason : null,
  }
}

onMounted(async () => {
  await Promise.all([loadKb(), loadDocs()])
  if (hasParsing.value) startPolling()
})

onUnmounted(stopPolling)
</script>

<template>
  <div>
    <el-breadcrumb separator="/" class="breadcrumb">
      <el-breadcrumb-item :to="{ path: '/knowledge' }">知识库管理</el-breadcrumb-item>
      <el-breadcrumb-item>
        文档管理{{ kb ? `（${kb.name}）` : '' }}
      </el-breadcrumb-item>
    </el-breadcrumb>

    <div class="toolbar">
      <el-button v-if="isAdmin" type="primary" @click="openUpload">上传文档</el-button>
      <span class="hint">支持 {{ ACCEPT_EXT.join(' ') }}；单文件 ≤50MB；单次最多 {{ MAX_FILES }} 个</span>
    </div>

    <el-card shadow="never">
      <el-alert v-if="error" type="error" :closable="false" show-icon class="load-error">
        <template #title>
          <span>加载失败：{{ error }}</span>
          <el-button link type="primary" @click="loadDocs()">重试</el-button>
        </template>
      </el-alert>
      <el-table :data="docs" border stripe v-loading="loading">
        <el-table-column prop="filename" label="文件名" min-width="200" show-overflow-tooltip />
        <el-table-column prop="ext" label="格式" width="80" align="center" />
        <el-table-column label="大小" width="100" align="center">
          <template #default="{ row }">{{ formatSize(row.sizeBytes) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="160" align="center">
          <template #default="{ row }">
            <el-tooltip
              :disabled="!statusInfo(row).tooltip"
              :content="statusInfo(row).tooltip || ''"
              placement="top"
            >
              <el-tag :type="statusInfo(row).type">{{ statusInfo(row).label }}</el-tag>
            </el-tooltip>
            <div v-if="statusInfo(row).detail" class="fail-reason">
              {{ statusInfo(row).detail }}
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="chunkCount" label="分段数" width="90" align="center" />
        <el-table-column label="上传人" width="110" align="center">
          <template #default="{ row }">{{ row.uploadedByName || '-' }}</template>
        </el-table-column>
        <el-table-column label="上传时间" width="170">
          <template #default="{ row }">{{ (row.createdAt || '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="操作" :width="isAdmin ? 300 : 160" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="gotoChunks(row)">查看分段</el-button>
            <el-button link type="primary" @click="handleDownload(row)">下载</el-button>
            <template v-if="isAdmin">
              <!-- 解析中禁用重新解析/删除（状态机约束，后端 409 兜底） -->
              <el-button
                link
                type="warning"
                :disabled="isBusy(row)"
                @click="handleReparse(row)"
              >
                重新解析
              </el-button>
              <el-button
                link
                type="danger"
                :disabled="isBusy(row)"
                @click="handleDelete(row)"
              >
                删除
              </el-button>
            </template>
          </template>
        </el-table-column>
        <template #empty>
          <span>暂无文档，点击左上角"上传文档"开始入库</span>
        </template>
      </el-table>
    </el-card>

    <!-- 上传弹窗：策略选择 + 参数联动 + 带出库默认（功能设计 4.2） -->
    <el-dialog v-model="uploadVisible" title="上传文档" width="560px" :close-on-click-modal="false">
      <el-form label-width="100px">
        <el-form-item label="选择文件">
          <div class="file-picker">
            <input
              type="file"
              multiple
              :accept="ACCEPT_EXT.map((e) => '.' + e).join(',')"
              @change="pickFiles"
            />
            <div v-if="selectedFiles.length" class="file-list">
              <div v-for="(f, i) in selectedFiles" :key="i" class="file-item">
                <span class="file-name" :title="f.name">{{ f.name }}</span>
                <span class="file-size">{{ formatSize(f.size) }}</span>
                <el-button link type="danger" @click="removeFile(i)">移除</el-button>
              </div>
            </div>
            <div v-else class="file-empty">点击选择文件（{{ ACCEPT_EXT.join(' ') }}，≤50MB，最多 {{ MAX_FILES }} 个）</div>
          </div>
        </el-form-item>

        <el-form-item label="分段策略">
          <el-radio-group v-model="strategy">
            <div v-for="opt in STRATEGY_OPTIONS" :key="opt.value" class="strategy-option">
              <el-radio :value="opt.value">{{ opt.label }}</el-radio>
              <div class="strategy-desc">{{ opt.desc }}</div>
            </div>
          </el-radio-group>
        </el-form-item>

        <!-- 参数联动：按所选策略展开对应参数（可改可不改，均有默认值） -->
        <el-form-item v-if="showLengthParams" label="目标长度">
          <el-input-number v-model="targetLength" :precision="0" />
          <span class="param-range">100~2000 字</span>
        </el-form-item>
        <el-form-item v-if="showLengthParams" label="重叠长度">
          <el-input-number v-model="overlap" :precision="0" />
          <span class="param-range">0~500 字，且小于目标长度</span>
        </el-form-item>
        <el-form-item v-if="showParagraphParam" label="最大段长">
          <el-input-number v-model="targetLength" :precision="0" />
          <span class="param-range">100~2000 字</span>
        </el-form-item>
        <el-form-item v-if="showHeadingParam" label="切分层级">
          <el-input-number v-model="headingLevel" :precision="0" />
          <span class="param-range">1~6 级（默认到二级标题）</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="uploadVisible = false">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="submitUpload">
          确认上传（{{ selectedFiles.length }} 个）
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.breadcrumb {
  margin-bottom: 16px;
}
.toolbar {
  margin-bottom: 16px;
  display: flex;
  gap: 12px;
  align-items: center;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.fail-reason {
  color: #f56c6c;
  font-size: 12px;
  margin-top: 4px;
  word-break: break-all;
}
.file-picker input {
  margin-bottom: 8px;
}
.file-list {
  width: 100%;
}
.file-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  border-bottom: 1px dashed #ebeef5;
}
.file-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.file-size {
  color: #909399;
  font-size: 12px;
}
.file-empty {
  color: #909399;
  font-size: 12px;
}
.strategy-option {
  width: 100%;
  text-align: left;
}
.strategy-desc {
  margin: 0 0 6px 24px;
  color: #909399;
  font-size: 12px;
}
.param-range {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
}
.load-error {
  margin-bottom: 12px;
}
</style>
