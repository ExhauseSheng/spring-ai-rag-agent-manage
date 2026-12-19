<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { pageFeedback, type FeedbackView } from '@/api/feedback'
import { getTrace, type TraceRecord } from '@/api/traces'
import { ApiError } from '@/api/http'

/**
 * 答案反馈报表（P1.1 G8c）：ADMIN 分页列表 + rating 过滤 + 点行查看关联 trace。
 * 计数 total/size/current 为后端 int；id 一律字符串。
 */
const loading = ref(false)
const error = ref('')
const rating = ref('')
const records = ref<FeedbackView[]>([])
const total = ref(0)
const current = ref(1)
const size = ref(20)

const drawerVisible = ref(false)
const drawerLoading = ref(false)
const trace = ref<TraceRecord | null>(null)

async function load() {
  loading.value = true
  error.value = ''
  try {
    const page = await pageFeedback(current.value, size.value, rating.value || undefined)
    records.value = page.records
    total.value = page.total
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '反馈列表加载失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

function applyFilter() {
  current.value = 1
  void load()
}

function onPageChange(page: number) {
  current.value = page
  void load()
}

function onSizeChange(pageSize: number) {
  size.value = pageSize
  current.value = 1
  void load()
}

async function openTrace(row: FeedbackView) {
  if (!row.traceId) {
    ElMessage.info('该反馈未关联检索 trace（可能提交时会话已失效）')
    return
  }
  drawerVisible.value = true
  drawerLoading.value = true
  trace.value = null
  try {
    trace.value = await getTrace(row.traceId)
  } catch (e) {
    drawerVisible.value = false
    ElMessage.error(e instanceof ApiError ? e.message : 'trace 详情加载失败')
  } finally {
    drawerLoading.value = false
  }
}

function formatTime(value?: string | null): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '-'
}

function fmtScore(value?: number | null): string {
  return value == null ? '-' : value.toFixed(3)
}

function durationMs(row: TraceRecord): number {
  return (row.recallMs || 0) + (row.rerankMs || 0)
}

onMounted(load)
</script>

<template>
  <div class="feedback-page">
    <el-card shadow="never" class="toolbar-card">
      <div class="toolbar-row">
        <span class="filter-label">评价</span>
        <el-select v-model="rating" placeholder="全部" clearable style="width: 140px" @change="applyFilter">
          <el-option label="👍 有帮助 (UP)" value="UP" />
          <el-option label="👎 待改进 (DOWN)" value="DOWN" />
        </el-select>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <span class="hint">点行查看关联的检索 trace；无 trace 的反馈会提示</span>
      </div>
    </el-card>

    <el-alert v-if="error" type="error" :closable="false" show-icon class="page-error">
      <template #title>
        <span>{{ error }}</span>
        <el-button link type="primary" @click="load">重试</el-button>
      </template>
    </el-alert>

    <el-card shadow="never" v-loading="loading">
      <el-table :data="records" border stripe row-key="id" class="clickable-table" @row-click="openTrace">
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="评价" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.rating === 'UP' ? 'success' : 'danger'" size="small">
              {{ row.rating === 'UP' ? '👍 有帮助' : '👎 待改进' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="问题" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">{{ row.question || '（未关联 trace）' }}</template>
        </el-table-column>
        <el-table-column prop="retrievalMode" label="模式" width="95" align="center">
          <template #default="{ row }">{{ row.retrievalMode || '-' }}</template>
        </el-table-column>
        <el-table-column label="命中数" width="85" align="center">
          <template #default="{ row }">{{ row.hitCount ?? '-' }}</template>
        </el-table-column>
        <el-table-column prop="reason" label="原因" width="130">
          <template #default="{ row }">{{ row.reason || '-' }}</template>
        </el-table-column>
        <el-table-column prop="comment" label="备注" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.comment || '-' }}</template>
        </el-table-column>
        <el-table-column prop="userId" label="用户" width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.userId || '-' }}</template>
        </el-table-column>
        <el-table-column prop="traceId" label="traceId" width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.traceId || '-' }}</template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无反馈" />
        </template>
      </el-table>

      <div class="pager">
        <el-pagination
          :current-page="current"
          :page-size="size"
          :total="total"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </div>
    </el-card>

    <el-drawer v-model="drawerVisible" title="关联检索 trace" size="60%" destroy-on-close>
      <div v-loading="drawerLoading">
        <template v-if="trace">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="traceId">{{ trace.id }}</el-descriptions-item>
            <el-descriptions-item label="sessionId">{{ trace.sessionId || '-' }}</el-descriptions-item>
            <el-descriptions-item label="问题">{{ trace.question }}</el-descriptions-item>
            <el-descriptions-item label="effectiveQuery">{{ trace.effectiveQuery }}</el-descriptions-item>
            <el-descriptions-item label="模式">{{ trace.retrievalMode }}</el-descriptions-item>
            <el-descriptions-item label="rerank">
              {{ trace.rerankApplied ? '已生效' : '未生效' }}（{{ trace.rerankMs }}ms）
            </el-descriptions-item>
            <el-descriptions-item label="命中数">{{ trace.hitCount }}</el-descriptions-item>
            <el-descriptions-item label="耗时">{{ durationMs(trace) }}ms</el-descriptions-item>
            <el-descriptions-item label="时间">{{ formatTime(trace.createdAt) }}</el-descriptions-item>
            <el-descriptions-item label="usageId">{{ trace.usageId || '-' }}</el-descriptions-item>
          </el-descriptions>

          <el-table :data="trace.hits ?? []" border size="small" class="hits-table">
            <el-table-column prop="rank" label="#" width="55" align="center" />
            <el-table-column prop="chunkId" label="chunkId" width="170" show-overflow-tooltip />
            <el-table-column prop="docId" label="docId" width="170" show-overflow-tooltip />
            <el-table-column prop="chunkSeq" label="seq" width="70" align="center" />
            <el-table-column label="score" width="90" align="center">
              <template #default="{ row }">{{ fmtScore(row.score) }}</template>
            </el-table-column>
            <el-table-column label="fusion" width="90" align="center">
              <template #default="{ row }">{{ fmtScore(row.fusionScore) }}</template>
            </el-table-column>
            <el-table-column label="rerank" width="90" align="center">
              <template #default="{ row }">{{ fmtScore(row.rerankScore) }}</template>
            </el-table-column>
            <el-table-column prop="source" label="来源" width="100" align="center" />
            <el-table-column prop="filename" label="文件" min-width="140" show-overflow-tooltip />
            <el-table-column prop="content" label="内容" min-width="260" show-overflow-tooltip />
            <template #empty>
              <el-empty description="本次检索无命中" />
            </template>
          </el-table>
        </template>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.toolbar-card {
  margin-bottom: 12px;
}
.toolbar-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.filter-label {
  color: #606266;
  font-size: 14px;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.page-error {
  margin-bottom: 12px;
}
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
.hits-table {
  margin-top: 16px;
}
.clickable-table :deep(.el-table__row) {
  cursor: pointer;
}
</style>