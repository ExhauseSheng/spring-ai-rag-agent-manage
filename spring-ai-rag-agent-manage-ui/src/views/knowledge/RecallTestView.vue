<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getKb, getQaConfig, type KbView } from '@/api/knowledge'
import { recallTest, type RecallResult } from '@/api/recall'
import { ApiError } from '@/api/http'

/**
 * 召回测试页（排期 M3 #4；功能设计 4.4，独立页按库）。
 * - 问题输入 + 临时 TopN（3/5/10）/阈值滑块：仅当次生效，不写库
 * - 页面加载时回落该库问答配置的默认值（离开再进恢复库配置）
 * - 结果卡片：排名/相似度分数/来源文档/分段序号/内容预览（展开看全文）
 * - 无命中空态文案（非报错）；顶部固定"仅用于调试"提示
 */

const route = useRoute()
const router = useRouter()
const kbId = ref(String(route.params.id ?? ''))
const kb = ref<KbView | null>(null)

const question = ref('')
const testing = ref(false)
const result = ref<RecallResult | null>(null)
const searched = ref(false) // 是否已执行过一次测试（区分"未测"与"无命中"）

// 临时参数（仅当次）：默认值挂载时从问答配置带出
const topN = ref(5)
const threshold = ref(0.5)

/** TopN 可选项（功能设计 4.4：默认 5，可选 3/5/10；仅当次生效） */
const TOPN_OPTIONS = [3, 5, 10]

async function loadKb() {
  try {
    kb.value = await getKb(kbId.value)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载知识库失败')
    router.push('/knowledge')
  }
}

/** 带出库问答配置作为临时参数初值（每次进入恢复，测试改动不回写） */
async function loadConfigDefaults() {
  try {
    const cfg = await getQaConfig(kbId.value)
    topN.value = cfg.topN
    threshold.value = cfg.threshold
  } catch {
    // 配置读取失败不阻断页面（用内置默认 5 / 0.5 继续）
  }
}

async function runTest() {
  const q = question.value.trim()
  if (!q) {
    ElMessage.error('请输入问题')
    return
  }
  testing.value = true
  try {
    result.value = await recallTest(kbId.value, {
      question: q,
      topN: topN.value,
      threshold: threshold.value,
    })
    searched.value = true
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '召回测试失败')
  } finally {
    testing.value = false
  }
}

/** 相似度分数展示（保留 4 位，阈值附近差异可辨） */
function fmtScore(s: number): string {
  return s.toFixed(4)
}

onMounted(async () => {
  await Promise.all([loadKb(), loadConfigDefaults()])
})
</script>

<template>
  <div>
    <el-breadcrumb separator="/" class="breadcrumb">
      <el-breadcrumb-item :to="{ path: '/knowledge' }">知识库管理</el-breadcrumb-item>
      <el-breadcrumb-item>
        召回测试{{ kb ? `（${kb.name}）` : '' }}
      </el-breadcrumb-item>
    </el-breadcrumb>

    <!-- 固定提示（功能设计 4.4 说明文案） -->
    <el-alert
      title="测试结果仅用于调试，不产生问答记录"
      type="info"
      :closable="false"
      class="notice"
    />

    <el-card shadow="never">
      <div class="query-row">
        <el-input
          v-model="question"
          placeholder="输入测试问题，例如：换设备需要经过哪些审批流程？"
          clearable
          @keyup.enter="runTest"
        />
        <el-button type="primary" :loading="testing" @click="runTest">测试</el-button>
      </div>

      <!-- 临时参数（仅当次生效；初值来自该库问答配置） -->
      <div class="param-row">
        <span class="param-label">本次 TopN</span>
        <el-select v-model="topN" style="width: 90px">
          <el-option v-for="n in TOPN_OPTIONS" :key="n" :label="`${n} 条`" :value="n" />
        </el-select>
        <span class="param-label param-gap">相似度阈值</span>
        <el-slider v-model="threshold" :min="0" :max="1" :step="0.01" style="width: 220px" />
        <span class="param-value">{{ threshold.toFixed(2) }}</span>
        <span class="param-hint">临时参数仅当次生效，离开页面恢复库配置值</span>
      </div>

      <!-- 结果区 -->
      <template v-if="searched">
        <el-empty
          v-if="!result || result.hits.length === 0"
          description="无命中，当前问题在该知识库中无匹配内容"
        />
        <el-table v-else :data="result.hits" border stripe>
          <el-table-column prop="rank" label="排名" width="70" align="center" />
          <el-table-column label="相似度分数" width="110" align="center">
            <template #default="{ row }">
              <span :title="row.source === 'bm25' ? '纯 BM25 命中：此处为 RRF 融合分，非相似度' : undefined">
                {{ fmtScore(row.score) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="BM25 分" width="100" align="center">
            <template #default="{ row }">
              <span :title="'原始词法分（诊断用，不是相似度）'">
                {{ row.bm25Score == null ? '-' : row.bm25Score.toFixed(2) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="filename" label="来源文档" min-width="160" show-overflow-tooltip />
          <el-table-column label="分段序号" width="90" align="center">
            <template #default="{ row }">#{{ row.chunkSeq }}</template>
          </el-table-column>
          <el-table-column label="分段内容" min-width="320">
            <template #default="{ row }">
              <!-- 预览截断 + 展开看全文（功能设计 4.4 结果区） -->
              <el-collapse>
                <el-collapse-item>
                  <template #title>
                    <span class="preview">{{ row.content.slice(0, 60) }}{{ row.content.length > 60 ? '…' : '' }}</span>
                  </template>
                  <div class="full-content">{{ row.content }}</div>
                </el-collapse-item>
              </el-collapse>
            </template>
          </el-table-column>
        </el-table>
        <div v-if="result && result.hits.length" class="result-foot">
          共 {{ result.hits.length }} 条命中（TopN={{ result.topN }}，阈值={{ result.threshold.toFixed(2) }}）
        </div>
      </template>
    </el-card>
  </div>
</template>

<style scoped>
.breadcrumb {
  margin-bottom: 16px;
}
.notice {
  margin-bottom: 16px;
}
.query-row {
  display: flex;
  gap: 12px;
  margin-bottom: 12px;
}
.param-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}
.param-label {
  color: #606266;
  font-size: 13px;
}
.param-gap {
  margin-left: 16px;
}
.param-value {
  font-variant-numeric: tabular-nums;
  color: #409eff;
  font-size: 13px;
}
.param-hint {
  margin-left: 12px;
  color: #909399;
  font-size: 12px;
}
.preview {
  color: #606266;
  font-size: 13px;
}
.full-content {
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 13px;
  line-height: 1.7;
}
.result-foot {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
  text-align: right;
}
/* collapse 在表格单元格内去掉多余边框感 */
:deep(.el-collapse) {
  border: none;
}
:deep(.el-collapse-item__header) {
  border: none;
  height: 32px;
  line-height: 32px;
}
:deep(.el-collapse-item__wrap) {
  border: none;
}
</style>
