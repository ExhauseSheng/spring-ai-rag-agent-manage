<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import { listKbs, type KbView } from '@/api/knowledge'
import { listUsers } from '@/api/users'
import {
  getUsageSummary,
  type UsageGranularity,
  type UsageGroup,
  type UsageQuery,
  type UsageSummary,
} from '@/api/usage'
import type { UserView } from '@/types/api'

/**
 * 用量与成本报表（A1，ADMIN）。
 * - 金额只认后端 totals；合计行是后端值，绝不把分组行相加。
 * - 分组上限 200：后端已合并 __other__，前端只提示与渲染，不再截断。
 * - 未知用户（无归属）是数据质量信号，固定末位，不参与排序。
 */

function fmtDate(date: Date): string {
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
}

function defaultRange(): [string, string] {
  const end = new Date()
  const start = new Date()
  start.setDate(end.getDate() - 6)
  return [fmtDate(start), fmtDate(end)]
}

const range = ref<[string, string]>(defaultRange())
const kbId = ref('')
const userId = ref('')
const granularity = ref<UsageGranularity>('day')
const kbs = ref<KbView[]>([])
const users = ref<UserView[]>([])
const summary = ref<UsageSummary | null>(null)
const loading = ref(false)
const error = ref('')
const lastQuery = ref('')

const granularityLabel = computed(() => {
  const labels: Record<UsageGranularity, string> = { day: '按天', kb: '按知识库', user: '按用户' }
  return labels[granularity.value]
})

function userLabel(id: string): string {
  const user = users.value.find((item) => item.id === id)
  return user ? user.nickname || user.username : id
}

function describeFilters(): string {
  const [from, to] = range.value
  const parts = [`时间 ${from} ~ ${to}`, `粒度 ${granularityLabel.value}`]
  if (kbId.value) {
    parts.push(`知识库 ${kbs.value.find((kb) => kb.id === kbId.value)?.name || kbId.value}`)
  }
  if (userId.value) {
    parts.push(`用户 ${userLabel(userId.value)}`)
  }
  let text = `筛选：${parts.join('；')}`
  if (granularity.value === 'kb' && userId.value) {
    text += '（每个库行仅代表该用户在该库的用量）'
  }
  return text
}

async function loadOptions(): Promise<void> {
  try {
    kbs.value = await listKbs()
  } catch {
    kbs.value = []
  }
  try {
    users.value = await listUsers()
  } catch {
    users.value = []
  }
}

async function load(): Promise<void> {
  if (!range.value || range.value.length !== 2 || !range.value[0] || !range.value[1]) {
    ElMessage.error('请选择时间范围')
    return
  }
  loading.value = true
  error.value = ''
  try {
    const query: UsageQuery = {
      from: range.value[0],
      to: range.value[1],
      granularity: granularity.value,
    }
    if (kbId.value) query.kbId = kbId.value
    if (userId.value) query.userId = userId.value
    summary.value = await getUsageSummary(query)
    lastQuery.value = describeFilters()
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '用量报表加载失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

function reset(): void {
  range.value = defaultRange()
  kbId.value = ''
  userId.value = ''
  granularity.value = 'day'
  void load()
}

const tableRows = computed<UsageGroup[]>(() => {
  const data = summary.value
  if (!data) return []
  return [
    {
      key: '__total__',
      label: '合计',
      kbId: null,
      userId: null,
      questionCount: data.questionCount,
      promptTokens: data.promptTokens,
      completionTokens: data.completionTokens,
      cacheHitTokens: data.cacheHitTokens,
      costUsd: data.costUsd,
      avgLatencyMs: data.avgLatencyMs,
      interruptedCount: data.interruptedCount,
    },
    ...data.groups,
  ]
})

const totalCost = computed(() => summary.value?.costUsd ?? 0)
const truncatedHint = computed(() =>
  summary.value?.truncated
    ? `分组过多，仅显示花费前 200 组；共 ${summary.value.groupCount} 组`
    : '',
)

function costPct(value: number): number {
  const total = totalCost.value
  return total > 0 ? Math.min(100, (Number(value) / total) * 100) : 0
}

function fmtUsd(value: number): string {
  return Number(value).toFixed(6)
}

function fmtInt(value: number): string {
  return Number(value).toLocaleString('en-US')
}

function fmtMs(value: number): string {
  return Number(value).toFixed(1)
}

function rowClass({ row }: { row: UsageGroup }): string {
  return row.key === '__total__' ? 'total-row' : ''
}

onMounted(() => {
  void loadOptions()
  void load()
})
</script>

<template>
  <div class="usage-page">
    <el-card shadow="never" class="toolbar-card">
      <div class="toolbar-row">
        <span class="filter-label">时间</span>
        <el-date-picker
          v-model="range"
          type="daterange"
          value-format="YYYY-MM-DD"
          :clearable="false"
          range-separator="至"
          start-placeholder="开始日期"
          end-placeholder="结束日期"
          style="width: 260px"
        />
        <span class="filter-label">知识库</span>
        <el-select v-model="kbId" placeholder="全部" clearable filterable style="width: 180px">
          <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
        </el-select>
        <span class="filter-label">用户</span>
        <el-select v-model="userId" placeholder="全部" clearable filterable style="width: 180px">
          <el-option
            v-for="user in users"
            :key="user.id"
            :label="user.nickname || user.username"
            :value="user.id"
          />
        </el-select>
        <span class="filter-label">粒度</span>
        <el-select v-model="granularity" style="width: 130px">
          <el-option label="按天" value="day" />
          <el-option label="按知识库" value="kb" />
          <el-option label="按用户" value="user" />
        </el-select>
        <el-button type="primary" :loading="loading" @click="load">查询</el-button>
        <el-button @click="reset">重置</el-button>
        <span class="hint">金额单位：美元（USD）</span>
      </div>
    </el-card>

    <el-alert v-if="error" type="error" :closable="false" show-icon class="page-error">
      <template #title>
        <span>{{ error }}</span>
        <el-button link type="primary" @click="load">重试</el-button>
      </template>
    </el-alert>

    <el-card shadow="never" v-loading="loading">
      <div class="filter-line">{{ lastQuery }}</div>
      <div v-if="truncatedHint" class="hint truncate-hint">{{ truncatedHint }}</div>
      <el-table
        v-if="summary && summary.groups.length > 0"
        :data="tableRows"
        border
        stripe
        row-key="key"
        :row-class-name="rowClass"
      >
        <el-table-column label="分组" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.label }}</template>
        </el-table-column>
        <el-table-column label="问答次数" width="110" align="right">
          <template #default="{ row }">{{ fmtInt(row.questionCount) }}</template>
        </el-table-column>
        <el-table-column label="输入 token" width="130" align="right">
          <template #default="{ row }">{{ fmtInt(row.promptTokens) }}</template>
        </el-table-column>
        <el-table-column label="输出 token" width="130" align="right">
          <template #default="{ row }">{{ fmtInt(row.completionTokens) }}</template>
        </el-table-column>
        <el-table-column label="缓存命中 token" width="145" align="right">
          <template #default="{ row }">{{ fmtInt(row.cacheHitTokens) }}</template>
        </el-table-column>
        <el-table-column label="花费 (USD)" width="140" align="right">
          <template #default="{ row }">{{ fmtUsd(row.costUsd) }}</template>
        </el-table-column>
        <el-table-column label="平均耗时" width="110" align="right">
          <template #default="{ row }">{{ fmtMs(row.avgLatencyMs) }}ms</template>
        </el-table-column>
        <el-table-column label="中断数" width="90" align="right">
          <template #default="{ row }">{{ row.interruptedCount }}</template>
        </el-table-column>
        <el-table-column label="花费占比" width="160">
          <template #default="{ row }">
            <div v-if="row.key !== '__total__'" class="bar-wrap">
              <div class="bar" :style="{ width: `${costPct(row.costUsd)}%` }" />
            </div>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="summary && summary.groups.length === 0" description="所选区间暂无用量数据" />
      <div class="money-note">金额为模型调用成本，不含 OCR / embedding 本地算力；合计行只展示后端 totals。</div>
    </el-card>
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
.filter-line {
  color: #606266;
  font-size: 13px;
  margin-bottom: 8px;
}
.truncate-hint {
  margin-bottom: 8px;
  color: #e6a23c;
}
.page-error {
  margin-bottom: 12px;
}
.bar-wrap {
  height: 10px;
  background: #f0f2f5;
  border-radius: 2px;
  overflow: hidden;
}
.bar {
  height: 100%;
  background: #409eff;
}
.money-note {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
}
:deep(.total-row) {
  font-weight: 600;
  background: #f5f7fa;
}
</style>