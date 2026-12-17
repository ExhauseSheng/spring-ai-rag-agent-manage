<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { listKbs, type KbView } from '@/api/knowledge'
import { getTrace, pageTraces, type TraceRecord } from '@/api/traces'
import { ApiError } from '@/api/http'

/**
 * 检索 trace 报表（P1.1-S14 A）：列表筛选 + 分页 + 详情抽屉（hits 明细）。
 *
 * - kbId / docId / chunkId / sessionId 全部按字符串展示，禁止 Number 化（雪花 id 精度）
 * - rerankApplied=false 时显式标「未生效」，并展示 rerankMs 便于排查配置未生效
 */

const loading = ref(false)
const error = ref('')
const records = ref<TraceRecord[]>([])
const total = ref(0)
const current = ref(1)
const size = ref(20)
const filter = reactive({ kbId: '', mode: '' })
const kbOptions = ref<KbView[]>([])

const drawerVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<TraceRecord | null>(null)

async function loadTraces() {
  loading.value = true
  error.value = ''
  try {
    const page = await pageTraces({
      page: current.value,
      size: size.value,
      kbId: filter.kbId || undefined,
      mode: filter.mode || undefined,
    })
    records.value = page.records
    total.value = page.total
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '检索 trace 加载失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

async function loadKbs() {
  try {
    kbOptions.value = await listKbs()
  } catch {
    // 知识库下拉失败不阻断列表（仍可按 mode 筛选）
  }
}

function applyFilters() {
  current.value = 1
  void loadTraces()
}

function resetFilters() {
  filter.kbId = ''
  filter.mode = ''
  current.value = 1
  void loadTraces()
}

function onPageChange(page: number) {
  current.value = page
  void loadTraces()
}

function onSizeChange(pageSize: number) {
  size.value = pageSize
  current.value = 1
  void loadTraces()
}

async function openDetail(row: TraceRecord) {
  drawerVisible.value = true
  detailLoading.value = true
  detail.value = null
  try {
    detail.value = await getTrace(row.id)
  } catch (e) {
    drawerVisible.value = false
    ElMessage.error(e instanceof ApiError ? e.message : 'trace 详情加载失败')
  } finally {
    detailLoading.value = false
  }
}

function formatTime(value?: string | null): string {
  if (!value) return '-'
  return value.replace('T', ' ').slice(0, 19)
}

/** 相似度/融合分统一 3 位小数（null 显式展示 -，与 0 区分） */
function fmtScore(value?: number | null): string {
  return value == null ? '-' : value.toFixed(3)
}

function durationMs(row: TraceRecord): number {
  return (row.recallMs || 0) + (row.rerankMs || 0)
}

function modeTagType(mode: string): 'primary' | 'success' | 'warning' {
  if (mode === 'HYBRID') return 'success'
  if (mode === 'VECTOR') return 'primary'
  return 'warning'
}

function isRewritten(row: TraceRecord): boolean {
  return (row.effectiveQuery || '') !== (row.question || '')
}

function rerankText(row: TraceRecord): string {
  return row.rerankApplied ? '已生效' : '未生效'
}

onMounted(() => {
  void loadKbs()
  void loadTraces()
})
</script>

<template>
  <div class="trace-page">
    <el-card shadow="never" class="filter-card">
      <div class="filter-row">
        <span class="filter-label">知识库</span>
        <el-select
          v-model="filter.kbId"
          placeholder="全部知识库"
          clearable
          filterable
          style="width: 220px"
          @change="applyFilters"
        >
          <el-option v-for="kb in kbOptions" :key="kb.id" :label="kb.name" :value="kb.id" />
        </el-select>

        <span class="filter-label">检索模式</span>
        <el-select
          v-model="filter.mode"
          placeholder="全部模式"
          clearable
          style="width: 150px"
          @change="applyFilters"
        >
          <el-option label="vector" value="vector" />
          <el-option label="hybrid" value="hybrid" />
        </el-select>

        <el-button type="primary" :loading="loading" @click="applyFilters">查询</el-button>
        <el-button @click="resetFilters">重置</el-button>
      </div>
    </el-card>

    <el-alert v-if="error" type="error" :closable="false" show-icon class="page-error">
      <template #title>
        <span>{{ error }}</span>
        <el-button link type="primary" @click="loadTraces">重试</el-button>
      </template>
    </el-alert>

    <el-card shadow="never" v-loading="loading">
      <el-table
        :data="records"
        border
        stripe
        row-key="id"
        class="clickable-table"
        @row-click="openDetail"
      >
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="question" label="问题" min-width="200" show-overflow-tooltip />
        <el-table-column label="effectiveQuery" min-width="220">
          <template #default="{ row }">
            <span class="effective-query">{{ row.effectiveQuery }}</span>
            <el-tag v-if="isRewritten(row)" size="small" type="warning" class="rewrite-tag">
              已改写
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="模式" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="modeTagType(row.retrievalMode)" size="small">
              {{ row.retrievalMode }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="rerank" width="150" align="center">
          <template #default="{ row }">
            <el-tag :type="row.rerankApplied ? 'success' : 'info'" size="small">
              {{ rerankText(row) }}
            </el-tag>
            <span v-if="row.rerankMs > 0" class="rerank-ms">{{ row.rerankMs }}ms</span>
          </template>
        </el-table-column>
        <el-table-column prop="hitCount" label="命中数" width="90" align="center" />
        <el-table-column label="top1 分" width="100" align="center">
          <template #default="{ row }">{{ fmtScore(row.top1Score) }}</template>
        </el-table-column>
        <el-table-column label="耗时" width="110" align="center">
          <template #default="{ row }">{{ durationMs(row) }}ms</template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无检索记录" />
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

    <el-drawer v-model="drawerVisible" title="检索详情" size="60%" destroy-on-close>
      <div v-loading="detailLoading">
        <el-descriptions v-if="detail" :column="2" border size="small">
          <el-descriptions-item label="traceId">{{ detail.id }}</el-descriptions-item>
          <el-descriptions-item label="sessionId">{{ detail.sessionId || '-' }}</el-descriptions-item>
          <el-descriptions-item label="知识库">{{ detail.kbId || '-' }}</el-descriptions-item>
          <el-descriptions-item label="用户">{{ detail.userId || '-' }}</el-descriptions-item>
          <el-descriptions-item label="问题">{{ detail.question }}</el-descriptions-item>
          <el-descriptions-item label="effectiveQuery">{{ detail.effectiveQuery }}</el-descriptions-item>
          <el-descriptions-item label="模式">{{ detail.retrievalMode }}</el-descriptions-item>
          <el-descriptions-item label="rerank">
            {{ rerankText(detail) }}（{{ detail.rerankMs }}ms）
          </el-descriptions-item>
          <el-descriptions-item label="命中数">{{ detail.hitCount }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ durationMs(detail) }}ms</el-descriptions-item>
          <el-descriptions-item label="usageId">{{ detail.usageId || '-' }}</el-descriptions-item>
          <el-descriptions-item label="时间">{{ formatTime(detail.createdAt) }}</el-descriptions-item>
        </el-descriptions>

        <el-table :data="detail?.hits ?? []" border size="small" class="hits-table">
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
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.filter-card {
  margin-bottom: 12px;
}
.filter-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.filter-label {
  color: #606266;
  font-size: 14px;
}
.page-error {
  margin-bottom: 12px;
}
.effective-query {
  margin-right: 6px;
}
.rewrite-tag {
  vertical-align: middle;
}
.rerank-ms {
  margin-left: 6px;
  color: #909399;
  font-size: 12px;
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