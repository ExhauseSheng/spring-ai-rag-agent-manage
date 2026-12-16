<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  getDashboardOverview,
  type DashboardDocStatus,
  type DashboardFailedDocument,
  type DashboardRecentDocument,
} from '@/api/dashboard'
import { useRequest } from '@/composables/useRequest'
import { useUserStore } from '@/stores/user'

const router = useRouter()
const userStore = useUserStore()

const { data: overview, loading, error, run, retry } = useRequest(getDashboardOverview)

const failedCount = computed(() => overview.value?.docFailedCount ?? 0)
/** 失败卡片：仅管理员且确实有失败时可点；普通用户不出现可点视觉暗示 */
const canOpenFailed = computed(() => userStore.isAdmin() && failedCount.value > 0)
const failedVisible = ref(false)

/** 诚实性口径：超过返回上限时标题说明只展示最近 100 条 */
const failedTitle = computed(() => {
  const total = failedCount.value
  const shown = overview.value?.failedDocuments.length ?? 0
  return total > shown ? `共 ${total} 条，展示最近 100 条` : '解析失败文档'
})

function openFailed() {
  if (!canOpenFailed.value) return
  failedVisible.value = true
}

function formatTime(value?: string | null) {
  if (!value) return '-'
  // 后端 LocalDateTime 为 ISO 字符串；同时兼容空格格式，不依赖 new Date() 的浏览器差异
  return value.replace('T', ' ').slice(0, 19)
}

const STATUS_LABEL: Record<DashboardDocStatus, string> = {
  PARSING: '解析中',
  SUCCESS: '解析成功',
  FAILED: '解析失败',
}
const STATUS_TAG: Record<DashboardDocStatus, 'primary' | 'success' | 'danger'> = {
  PARSING: 'primary',
  SUCCESS: 'success',
  FAILED: 'danger',
}

function statusLabel(status: DashboardDocStatus) {
  return STATUS_LABEL[status] ?? status
}
function statusTag(status: DashboardDocStatus) {
  return STATUS_TAG[status] ?? 'primary'
}

function goKbDocuments(row: DashboardRecentDocument | DashboardFailedDocument) {
  // kbId 是雪花 id 的字符串形式，原样作为路由参数，禁止 Number 化
  router.push(`/knowledge/${row.kbId}/documents`)
}

onMounted(run)
</script>

<template>
  <div class="home" v-loading="loading">
    <el-alert v-if="error" type="error" :closable="false" show-icon class="overview-error">
      <template #title>
        <span>概览加载失败：{{ error }}</span>
        <el-button link type="primary" @click="retry">重试</el-button>
      </template>
    </el-alert>

    <el-row :gutter="16">
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-value">{{ overview?.kbCount ?? 0 }}</div>
          <div class="stat-label">知识库总数</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-value">{{ overview?.docCount ?? 0 }}</div>
          <div class="stat-label">文档总数</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card
          shadow="hover"
          class="stat-card"
          :class="{ clickable: canOpenFailed }"
          @click="canOpenFailed && openFailed()"
        >
          <div class="stat-value" :class="{ danger: failedCount > 0 }">{{ failedCount }}</div>
          <div class="stat-label">解析失败数</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-value">{{ overview?.todayQaCount ?? 0 }}</div>
          <div class="stat-label">今日问答次数</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="recent-card">
      <template #header>
        <span>最近上传</span>
      </template>
      <el-table
        :data="overview?.recentDocuments ?? []"
        border
        stripe
        row-key="id"
        @row-click="goKbDocuments"
      >
        <el-table-column prop="filename" label="文件名" min-width="220" show-overflow-tooltip />
        <el-table-column prop="kbName" label="所属库" min-width="160" show-overflow-tooltip />
        <el-table-column label="上传时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="statusTag(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无文档" />
        </template>
      </el-table>
    </el-card>

    <el-dialog v-model="failedVisible" :title="failedTitle" width="760px">
      <el-table
        :data="overview?.failedDocuments ?? []"
        border
        class="clickable-table"
        row-key="id"
        @row-click="goKbDocuments"
      >
        <el-table-column prop="filename" label="文件名" min-width="220" show-overflow-tooltip />
        <el-table-column prop="kbName" label="所属库" min-width="150" show-overflow-tooltip />
        <el-table-column label="失败原因" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.failReason || '原因未记录' }}</template>
        </el-table-column>
        <el-table-column label="上传时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无失败文档" />
        </template>
      </el-table>
      <template #footer>
        <el-button @click="failedVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.overview-error {
  margin-bottom: 16px;
}
.stat-card {
  text-align: center;
}
.stat-card.clickable {
  cursor: pointer;
}
.stat-value {
  font-size: 32px;
  font-weight: 700;
  color: #409eff;
}
.stat-value.danger {
  color: #f56c6c;
}
.stat-label {
  margin-top: 8px;
  color: #909399;
  font-size: 14px;
}
.recent-card {
  margin-top: 16px;
}
:deep(.clickable-table .el-table__row) {
  cursor: pointer;
}
</style>