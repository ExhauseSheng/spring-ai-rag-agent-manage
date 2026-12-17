<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getEvalRun,
  listEvalDatasets,
  pageEvalRuns,
  startEvalRun,
  type EvalCaseView,
  type EvalDatasetView,
  type EvalRunView,
  type EvalMetrics,
} from '@/api/eval'
import { ApiError } from '@/api/http'

/**
 * 评测 run 报表（P1.1-S14 B）：列表 + 指标/逐题详情 + 发起评测。
 *
 * - RUNNING 行只给「刷新」按钮，不做定时轮询（避免无限打库）
 * - 逐题只看 fail 开关；id 一律字符串
 * - 后端未提供数据集列表/名称接口：列表的「数据集」列展示 datasetId，创建时手填 datasetId
 */

const loading = ref(false)
const error = ref('')
const records = ref<EvalRunView[]>([])
const total = ref(0)
const current = ref(1)
const size = ref(20)

const datasets = ref<EvalDatasetView[]>([])
const datasetsLoaded = ref(false)

const drawerVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<EvalRunView | null>(null)
const onlyFailed = ref(false)
const refreshingId = ref('')

const startVisible = ref(false)
const submitting = ref(false)
const form = reactive({
  datasetId: '',
  label: '',
  mode: '' as '' | 'vector' | 'hybrid',
  denseWeight: undefined as number | undefined,
  rerankEnabled: '' as '' | 'true' | 'false',
})

const STATUS_TAG: Record<string, 'warning' | 'success' | 'danger'> = {
  RUNNING: 'warning',
  DONE: 'success',
  FAILED: 'danger',
}

function statusTag(status: string) {
  return STATUS_TAG[status] ?? 'warning'
}

async function loadRuns() {
  loading.value = true
  error.value = ''
  try {
    const page = await pageEvalRuns(current.value, size.value)
    records.value = page.records
    total.value = page.total
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '评测列表加载失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

function onPageChange(page: number) {
  current.value = page
  void loadRuns()
}

function onSizeChange(pageSize: number) {
  size.value = pageSize
  current.value = 1
  void loadRuns()
}

const datasetNames = computed(() => {
  const map = new Map<string, string>()
  for (const dataset of datasets.value) {
    map.set(dataset.id, `${dataset.name}（v${dataset.version}）`)
  }
  return map
})

function datasetLabel(datasetId: string): string {
  return datasetNames.value.get(datasetId) || `#${datasetId}`
}

async function loadDatasets() {
  try {
    datasets.value = await listEvalDatasets()
  } catch {
    datasets.value = []
  } finally {
    datasetsLoaded.value = true
  }
}

function openStartDialog() {
  form.datasetId = ''
  form.label = ''
  form.mode = ''
  form.denseWeight = undefined
  form.rerankEnabled = ''
  startVisible.value = true
  // 每次打开重新拉取：刚导入的数据集无需刷新整页即可选到
  void loadDatasets()
}

async function submitStart() {
  const datasetId = form.datasetId.trim()
  if (!datasetId) {
    ElMessage.error(datasets.value.length ? '请选择数据集' : '还没有数据集，请先导入')
    return
  }
  const config: Record<string, unknown> = {}
  if (form.mode) config.mode = form.mode
  if (form.denseWeight != null) config.dense_weight = Number(form.denseWeight)
  if (form.rerankEnabled) config.rerank_enabled = form.rerankEnabled === 'true'

  submitting.value = true
  try {
    await startEvalRun({
      datasetId,
      label: form.label.trim() || undefined,
      config: Object.keys(config).length ? config : undefined,
    })
    startVisible.value = false
    ElMessage.success('已提交，稍后刷新')
    await loadRuns()
  } catch (e) {
    if (e instanceof ApiError && e.code === 409) {
      ElMessage.warning('已有运行中的评测')
    } else {
      ElMessage.error(e instanceof ApiError ? e.message : '发起评测失败')
    }
  } finally {
    submitting.value = false
  }
}

async function openDetail(row: EvalRunView) {
  drawerVisible.value = true
  detailLoading.value = true
  detail.value = null
  onlyFailed.value = false
  try {
    detail.value = await getEvalRun(row.id)
  } catch (e) {
    drawerVisible.value = false
    ElMessage.error(e instanceof ApiError ? e.message : '评测详情加载失败')
  } finally {
    detailLoading.value = false
  }
}

/** RUNNING 行手动刷新（只更新该行，不轮询） */
async function refreshRow(row: EvalRunView) {
  refreshingId.value = row.id
  try {
    const latest = await getEvalRun(row.id)
    const idx = records.value.findIndex((r) => r.id === row.id)
    if (idx >= 0) {
      records.value[idx] = { ...records.value[idx], ...latest, cases: [] }
    }
    ElMessage.success(`已刷新：${latest.status}`)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '刷新失败')
  } finally {
    refreshingId.value = ''
  }
}

async function refreshDetail() {
  if (!detail.value) return
  detailLoading.value = true
  try {
    detail.value = await getEvalRun(detail.value.id)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '刷新失败')
  } finally {
    detailLoading.value = false
  }
}

const filteredCases = computed<EvalCaseView[]>(() => {
  const cases = detail.value?.cases ?? []
  return onlyFailed.value ? cases.filter((c) => !c.passed) : cases
})

const metrics = computed<EvalMetrics>(() => detail.value?.metrics ?? {})

const metricCards = computed(() => {
  const m = metrics.value
  return [
    { label: 'Recall@5', value: pct(m.recall_at_5), title: metricTitle(m.recall_at_5) },
    { label: 'MRR@5', value: pct(m.mrr_at_5), title: metricTitle(m.mrr_at_5) },
    { label: 'nDCG@5', value: pct(m.ndcg_at_5), title: metricTitle(m.ndcg_at_5) },
    { label: '正确拒答率', value: pct(m.correct_refusal_rate), title: metricTitle(m.correct_refusal_rate) },
    { label: 'P50', value: ms(m.p50_ms), title: undefined },
    { label: 'P95', value: ms(m.p95_ms), title: undefined },
  ]
})

const difficultyRows = computed(() => {
  const by = metrics.value.by_difficulty ?? {}
  return Object.keys(by)
    .sort()
    .map((difficulty) => {
      const row = by[difficulty] ?? {}
      return {
        difficulty,
        count: row.count ?? 0,
        recall: pct(row.recall_at_5),
        mrr: pct(row.mrr_at_5),
        ndcg: pct(row.ndcg_at_5),
        ndcgRaw: row.ndcg_at_5,
        refusal: pct(row.correct_refusal_rate),
      }
    })
})

const detailRunning = computed(() => detail.value?.status === 'RUNNING')

function pct(value?: number | null): string {
  // S19 P1-B：历史 run 的旧口径 nDCG 可能 >1（如 2.9485），展示必须 clamp 到 100%；
  // 原始值保留在 title 里便于诊断（metricTitle）。
  return value == null ? '-' : `${(Math.min(Number(value), 1) * 100).toFixed(1)}%`
}

function metricTitle(value?: number | null): string | undefined {
  return value == null ? undefined : `原始值 ${Number(value).toFixed(3)}`
}

function ms(value?: number | null): string {
  return value == null ? '-' : `${Number(value).toFixed(1)}ms`
}

function metricValue(value?: number | null, digits = 3): string {
  return value == null ? '-' : Number(value).toFixed(digits)
}

function formatTime(value?: string | null): string {
  if (!value) return '-'
  return value.replace('T', ' ').slice(0, 19)
}

function hitSummary(row: EvalCaseView): string {
  const hits = row.hits ?? []
  if (!hits.length) return '-'
  const first = hits[0]
  const id = first.chunkId ?? first.docId ?? '-'
  return hits.length > 1 ? `${id} 等 ${hits.length} 条` : id
}

onMounted(() => {
  void loadDatasets()
  void loadRuns()
})
</script>

<template>
  <div class="eval-page">
    <el-card shadow="never" class="toolbar-card">
      <div class="toolbar-row">
        <el-button type="primary" @click="openStartDialog">发起评测</el-button>
        <el-button :loading="loading" @click="loadRuns">刷新列表</el-button>
        <span class="hint">RUNNING 状态请点行内「刷新」查看结果（不做自动轮询）</span>
      </div>
    </el-card>

    <el-alert v-if="error" type="error" :closable="false" show-icon class="page-error">
      <template #title>
        <span>{{ error }}</span>
        <el-button link type="primary" @click="loadRuns">重试</el-button>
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
        <el-table-column prop="label" label="label" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.label || '-' }}</template>
        </el-table-column>
        <el-table-column label="数据集" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ datasetLabel(row.datasetId) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="statusTag(row.status)" size="small">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="开始" width="170">
          <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
        </el-table-column>
        <el-table-column label="结束" width="170">
          <template #default="{ row }">{{ formatTime(row.finishedAt) }}</template>
        </el-table-column>
        <el-table-column label="Recall@5" width="100" align="center">
          <template #default="{ row }">{{ pct(row.metrics?.recall_at_5) }}</template>
        </el-table-column>
        <el-table-column label="MRR@5" width="95" align="center">
          <template #default="{ row }">{{ pct(row.metrics?.mrr_at_5) }}</template>
        </el-table-column>
        <el-table-column label="nDCG@5" width="95" align="center">
          <template #default="{ row }">
            <span :title="metricTitle(row.metrics?.ndcg_at_5)">{{ pct(row.metrics?.ndcg_at_5) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="P50" width="90" align="center">
          <template #default="{ row }">{{ ms(row.metrics?.p50_ms) }}</template>
        </el-table-column>
        <el-table-column label="P95" width="90" align="center">
          <template #default="{ row }">{{ ms(row.metrics?.p95_ms) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" align="center">
          <template #default="{ row }">
            <el-button
              v-if="row.status === 'RUNNING'"
              link
              type="primary"
              :loading="refreshingId === row.id"
              @click.stop="refreshRow(row)"
            >
              刷新
            </el-button>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无评测记录，可点「发起评测」" />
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

    <!-- 发起评测 -->
    <el-dialog v-model="startVisible" title="发起评测" width="520px">
      <el-form label-width="110px">
        <el-form-item label="数据集" required>
          <el-select
            v-model="form.datasetId"
            placeholder="请选择数据集"
            filterable
            style="width: 100%"
            :no-data-text="'还没有数据集，请先导入'"
          >
            <el-option
              v-for="dataset in datasets"
              :key="dataset.id"
              :label="`${dataset.name}（v${dataset.version}）· ${dataset.caseCount} 题`"
              :value="dataset.id"
            />
          </el-select>
          <div v-if="datasetsLoaded && datasets.length === 0" class="dataset-empty">
            还没有数据集，请先导入
          </div>
        </el-form-item>
        <el-form-item label="label">
          <el-input v-model="form.label" placeholder="可选，便于识别（如 baseline-vector）" />
        </el-form-item>
        <el-form-item label="mode 覆盖">
          <el-select v-model="form.mode" placeholder="不覆盖" clearable style="width: 160px">
            <el-option label="vector" value="vector" />
            <el-option label="hybrid" value="hybrid" />
          </el-select>
        </el-form-item>
        <el-form-item label="dense_weight">
          <el-input-number v-model="form.denseWeight" :min="0" :step="0.1" placeholder="不覆盖" />
        </el-form-item>
        <el-form-item label="rerank_enabled">
          <el-select v-model="form.rerankEnabled" placeholder="不覆盖" clearable style="width: 160px">
            <el-option label="true" value="true" />
            <el-option label="false" value="false" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="startVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" :disabled="!datasets.length" @click="submitStart">
          提交
        </el-button>
      </template>
    </el-dialog>

    <!-- 详情 -->
    <el-drawer v-model="drawerVisible" title="评测详情" size="65%" destroy-on-close>
      <div v-loading="detailLoading">
        <template v-if="detail">
          <div class="detail-header">
            <div class="detail-title">
              {{ detail.label || '未命名' }}
              <el-tag :type="statusTag(detail.status)" size="small">{{ detail.status }}</el-tag>
            </div>
            <div class="detail-meta">
              数据集 {{ datasetLabel(detail.datasetId) }} · 开始 {{ formatTime(detail.startedAt) }} · 结束
              {{ formatTime(detail.finishedAt) }}
            </div>
            <el-button size="small" @click="refreshDetail">刷新</el-button>
          </div>

          <el-alert
            v-if="detailRunning"
            title="评测运行中：暂无指标，稍后点「刷新」"
            type="info"
            :closable="false"
            class="running-alert"
          />

          <template v-else>
            <el-row :gutter="12" class="metric-row">
              <el-col v-for="card in metricCards" :key="card.label" :span="4">
                <el-card shadow="never" class="metric-card">
                  <div class="metric-value" :title="card.title">{{ card.value }}</div>
                  <div class="metric-label">{{ card.label }}</div>
                </el-card>
              </el-col>
            </el-row>

            <el-card shadow="never" class="by-difficulty">
              <template #header>
                <span>by_difficulty</span>
                <span class="counts">
                  共 {{ metrics.question_count ?? 0 }} 题（答案题
                  {{ metrics.answer_question_count ?? 0 }} / 拒答题
                  {{ metrics.no_answer_question_count ?? 0 }}）
                </span>
              </template>
              <el-table :data="difficultyRows" border size="small">
                <el-table-column prop="difficulty" label="难度/类型" width="140" />
                <el-table-column prop="count" label="题数" width="80" align="center" />
                <el-table-column label="Recall@5" align="center">
                  <template #default="{ row }">{{ row.difficulty === 'no_answer' ? '-' : row.recall }}</template>
                </el-table-column>
                <el-table-column label="MRR@5" align="center">
                  <template #default="{ row }">{{ row.difficulty === 'no_answer' ? '-' : row.mrr }}</template>
                </el-table-column>
                <el-table-column label="nDCG@5" align="center">
                  <template #default="{ row }">
                    <span :title="row.difficulty === 'no_answer' ? undefined : metricTitle(row.ndcgRaw)">
                      {{ row.difficulty === 'no_answer' ? '-' : row.ndcg }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column label="正确拒答率" align="center">
                  <template #default="{ row }">{{ row.difficulty === 'no_answer' ? row.refusal : '-' }}</template>
                </el-table-column>
              </el-table>
            </el-card>

            <div class="cases-header">
              <span>逐题结果（{{ filteredCases.length }} / {{ detail.cases?.length ?? 0 }}）</span>
              <el-switch v-model="onlyFailed" active-text="只看 fail" />
            </div>

            <el-table :data="filteredCases" border size="small" max-height="420">
              <el-table-column prop="qid" label="qid" width="100" />
              <el-table-column prop="difficulty" label="difficulty" width="110" align="center" />
              <el-table-column label="结果" width="80" align="center">
                <template #default="{ row }">
                  <el-tag :type="row.passed ? 'success' : 'danger'" size="small">
                    {{ row.passed ? 'PASS' : 'FAIL' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="rank" label="命中名次" width="95" align="center">
                <template #default="{ row }">{{ row.rank || '-' }}</template>
              </el-table-column>
              <el-table-column prop="latencyMs" label="耗时" width="90" align="center">
                <template #default="{ row }">{{ row.latencyMs }}ms</template>
              </el-table-column>
              <el-table-column label="命中 chunk" min-width="220" show-overflow-tooltip>
                <template #default="{ row }">{{ hitSummary(row) }}</template>
              </el-table-column>
              <el-table-column prop="question" label="问题" min-width="220" show-overflow-tooltip />
              <template #empty>
                <el-empty :description="onlyFailed ? '没有失败题' : '暂无逐题结果'" />
              </template>
            </el-table>
            <div class="metric-note">指标数值：{{ metricValue(metrics.recall_at_5) }} / MRR {{ metricValue(metrics.mrr_at_5) }}</div>
          </template>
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
  gap: 12px;
  flex-wrap: wrap;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.page-error {
  margin-bottom: 12px;
}
.dataset-empty {
  margin-top: 6px;
  color: #e6a23c;
  font-size: 12px;
}
.muted {
  color: #c0c4cc;
}
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
.detail-header {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.detail-title {
  font-size: 16px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 8px;
}
.detail-meta {
  color: #909399;
  font-size: 13px;
}
.running-alert {
  margin-bottom: 12px;
}
.metric-row {
  margin-bottom: 12px;
}
.metric-card {
  text-align: center;
}
.metric-value {
  font-size: 20px;
  font-weight: 600;
  color: #303133;
}
.metric-label {
  color: #909399;
  font-size: 12px;
  margin-top: 4px;
}
.by-difficulty {
  margin-bottom: 12px;
}
.counts {
  margin-left: 12px;
  color: #909399;
  font-size: 12px;
}
.cases-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 4px 0 8px;
}
.metric-note {
  margin-top: 8px;
  color: #c0c4cc;
  font-size: 12px;
}
.clickable-table :deep(.el-table__row) {
  cursor: pointer;
}
</style>