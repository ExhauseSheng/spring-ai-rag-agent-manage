<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getKb, getQaConfig, updateQaConfig, type KbView, type QaConfigView } from '@/api/knowledge'
import { ApiError } from '@/api/http'
import { useUserStore } from '@/stores/user'

/**
 * 问答配置页（排期 M3 #5；功能设计 4.5，按库）。
 * - 管理员可编辑 5 项（拒答开关置灰强制开）；普通用户只读
 * - 越界参数前端提示优先（与 M2-011 同口径：控件不钳制范围，越界进校验弹范围提示）
 * - "恢复默认"用后端下发的 defaultSystemPrompt（前端不硬编码防漂移）
 * - 保存即时生效（后端直查库无缓存）
 */

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin())

const kbId = ref(String(route.params.id ?? ''))
const kb = ref<KbView | null>(null)
const loading = ref(false)
const saving = ref(false)

const systemPrompt = ref('')
const topN = ref(5)
const threshold = ref(0.5)
const citationEnabled = ref(true)
const defaultPrompt = ref('')
// S45 检索策略
const preset = ref<'inherit' | 'doc' | 'table' | 'custom'>('inherit')
const retrievalMode = ref<'vector' | 'hybrid'>('vector')
const rerankEnabled = ref(false)
const effectiveMode = ref('vector')
const effectiveRerank = ref(false)
// B1 查询改写三态（inherit=跟随全局 / on / off）
const queryRewriteMode = ref<'inherit' | 'on' | 'off'>('inherit')
const effectiveQueryRewrite = ref(false)
const chunkCount = ref(0)
const hybridMinChunks = ref(50)
const hybridWarnChunks = ref(200)
const retrievalWarning = ref<string | null>(null)

const PRESETS = [
  { value: 'inherit', label: '跟随全局', desc: '不单独设置，使用 application.yml 的全局检索配置（升级/回滚最省事）' },
  { value: 'doc', label: '文档型', desc: '向量检索 + 精排开。依赖本地 rerank sidecar（tools/rerank，8010）；sidecar 不在时按现有熔断退化为纯向量，不影响可答性，只是分数略降' },
  { value: 'table', label: '表格型', desc: '混合检索（BM25 + 向量）+ 精排关。表格/答案速查表类内容召回更好；需要该库至少有 50 个片段（空库需先上传文档）' },
  { value: 'custom', label: '自定义', desc: '分别选择检索方式与精排开关' },
] as const

const tableDisabled = computed(() => chunkCount.value < hybridMinChunks.value)

async function load() {
  loading.value = true
  try {
    const [k, cfg] = await Promise.all([getKb(kbId.value), getQaConfig(kbId.value)])
    kb.value = k
    applyConfig(cfg)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载问答配置失败')
    router.push('/knowledge')
  } finally {
    loading.value = false
  }
}

function applyConfig(cfg: QaConfigView) {
  systemPrompt.value = cfg.systemPrompt
  topN.value = cfg.topN
  threshold.value = cfg.threshold
  citationEnabled.value = cfg.citationEnabled
  defaultPrompt.value = cfg.defaultSystemPrompt
  preset.value = (cfg.preset as typeof preset.value) || 'inherit'
  retrievalMode.value = (cfg.retrievalMode as 'vector' | 'hybrid')
    || (cfg.effectiveRetrievalMode as 'vector' | 'hybrid') || 'vector'
  rerankEnabled.value = cfg.rerankEnabled ?? cfg.effectiveRerankEnabled
  effectiveMode.value = cfg.effectiveRetrievalMode
  effectiveRerank.value = cfg.effectiveRerankEnabled
  queryRewriteMode.value = cfg.queryRewriteEnabled === null
    ? 'inherit'
    : (cfg.queryRewriteEnabled ? 'on' : 'off')
  effectiveQueryRewrite.value = cfg.effectiveQueryRewriteEnabled
  chunkCount.value = cfg.chunkCount
  hybridMinChunks.value = cfg.hybridMinChunks
  hybridWarnChunks.value = cfg.hybridWarnChunks
  retrievalWarning.value = cfg.retrievalWarning
}

/** 自定义细项一旦手动改，卡片自动切到“自定义”（纯 UI 行为，后端不存预设名） */
function onCustomEdited() {
  if (preset.value !== 'custom') preset.value = 'custom'
}

/** 选择预设卡片；表格型在小库上不可选 */
function selectPreset(value: 'inherit' | 'doc' | 'table' | 'custom') {
  if (value === 'table' && tableDisabled.value) return
  preset.value = value
  if (value === 'custom') {
    retrievalMode.value = (effectiveMode.value as 'vector' | 'hybrid') || 'vector'
    rerankEnabled.value = effectiveRerank.value
  }
  if (value === 'inherit') {
    queryRewriteMode.value = 'inherit'
  }
}

function restoreDefault() {
  systemPrompt.value = defaultPrompt.value
  ElMessage.info('已填入默认提示词，点击保存后生效')
}

/** 范围校验（与后端同源口径；不钳制控件让提示可达——M2-011 教训） */
function validate(): boolean {
  if (!systemPrompt.value.trim()) {
    ElMessage.error('系统提示词不能为空')
    return false
  }
  if (!Number.isInteger(topN.value) || topN.value < 1 || topN.value > 20) {
    ElMessage.error('TopN 需在 1~20 之间')
    return false
  }
  if (typeof threshold.value !== 'number' || threshold.value < 0 || threshold.value > 1) {
    ElMessage.error('相似度阈值需在 0~1 之间')
    return false
  }
  // 两位小数（功能设计 4.5 类型约定）
  const s = String(threshold.value)
  const dot = s.indexOf('.')
  if (dot >= 0 && s.length - dot - 1 > 2) {
    ElMessage.error('相似度阈值最多保留两位小数')
    return false
  }
  return true
}

async function save() {
  if (!validate()) return
  saving.value = true
  try {
    const cfg = await updateQaConfig(kbId.value, {
      systemPrompt: systemPrompt.value,
      topN: topN.value,
      threshold: threshold.value,
      citationEnabled: citationEnabled.value,
      preset: preset.value,
      retrievalMode: preset.value === 'custom' ? retrievalMode.value : null,
      rerankEnabled: preset.value === 'custom' ? rerankEnabled.value : null,
      queryRewriteMode: preset.value === 'custom'
        ? queryRewriteMode.value
        : (preset.value === 'inherit' ? 'inherit' : null),
    })
    applyConfig(cfg)
    ElMessage.success('保存成功，已即时生效')
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <el-breadcrumb separator="/" class="breadcrumb">
      <el-breadcrumb-item :to="{ path: '/knowledge' }">知识库管理</el-breadcrumb-item>
      <el-breadcrumb-item>
        问答配置{{ kb ? `（${kb.name}）` : '' }}
      </el-breadcrumb-item>
    </el-breadcrumb>

    <el-card shadow="never" v-loading="loading">
      <el-form label-width="120px" :disabled="!isAdmin" style="max-width: 720px">
        <el-form-item label="系统提示词">
          <el-input
            v-model="systemPrompt"
            type="textarea"
            :rows="7"
            placeholder="约束回答风格与引用方式"
          />
          <div class="hint">
            默认模板预填，可修改
            <el-button
              v-if="isAdmin"
              link
              type="primary"
              @click="restoreDefault"
            >恢复默认</el-button>
          </div>
        </el-form-item>

        <el-form-item label="召回条数 TopN">
          <!-- 不设 min/max 钳制：越界值进入校验并弹范围提示（M2-011 同口径） -->
          <el-input-number v-model="topN" :precision="0" />
          <span class="hint-inline">1~20，送入模型的分段数量</span>
        </el-form-item>

        <el-form-item label="相似度阈值">
          <el-input-number v-model="threshold" :precision="2" :step="0.01" />
          <span class="hint-inline">0~1，两位小数；低于此分数不参与回答，召回测试同源使用</span>
        </el-form-item>

        <el-form-item label="检索方式">
          <div class="preset-grid">
            <div
              v-for="p in PRESETS"
              :key="p.value"
              class="preset-card"
              :class="{
                active: preset === p.value,
                disabled: p.value === 'table' && tableDisabled,
              }"
              @click="selectPreset(p.value)"
            >
              <div class="preset-title">{{ p.label }}</div>
              <div class="preset-desc">{{ p.desc }}</div>
            </div>
          </div>
          <div class="hint">
            当前生效：{{ effectiveMode }}{{ effectiveRerank ? ' + 精排开' : ' + 精排关' }} ·
            查询改写{{ effectiveQueryRewrite ? '开' : '关' }}
            · 本库片段数 {{ chunkCount }}（混合检索最低 {{ hybridMinChunks }}，少于
            {{ hybridWarnChunks }} 会提示效果可能不稳定）
          </div>
          <el-alert
            v-if="tableDisabled"
            type="warning"
            :closable="false"
            show-icon
            class="preset-alert"
            :title="`该库仅 ${chunkCount} 个片段，混合检索需要至少 ${hybridMinChunks} 个，表格型不可选，建议用文档型`"
          />
          <el-alert
            v-if="retrievalWarning"
            type="warning"
            :closable="false"
            show-icon
            class="preset-alert"
            :title="retrievalWarning"
          />
          <div v-if="preset === 'custom'" class="custom-row">
            <span class="param-label">检索方式</span>
            <el-select v-model="retrievalMode" style="width: 130px" @change="onCustomEdited">
              <el-option label="vector（纯向量）" value="vector" />
              <el-option label="hybrid（混合检索）" value="hybrid" />
            </el-select>
            <span class="param-label param-gap">精排</span>
            <el-switch v-model="rerankEnabled" @change="onCustomEdited" />
            <span class="hint-inline">精排依赖本地 sidecar（8010）；不可用时自动原序降级</span>
            <span class="param-label param-gap">查询改写</span>
            <el-select v-model="queryRewriteMode" style="width: 130px" @change="onCustomEdited">
              <el-option label="跟随全局" value="inherit" />
              <el-option label="开" value="on" />
              <el-option label="关" value="off" />
            </el-select>
            <span class="hint-inline">仅改写检索 query；失败/超时自动回退原问题</span>
          </div>
        </el-form-item>

        <el-form-item label="引用溯源开关">
          <el-switch v-model="citationEnabled" />
          <span class="hint-inline">关闭后答案不附引用列表</span>
        </el-form-item>

        <el-form-item label="无依据拒答开关">
          <!-- 已拍板决策 2：P0 强制开，界面置灰不可操作（后端同样拒收 false） -->
          <el-switch :model-value="true" disabled />
          <span class="hint-inline">强制开启：无分段过阈值时直接返回拒答话术，不调用模型</span>
        </el-form-item>
      </el-form>

      <template v-if="isAdmin">
        <div class="actions">
          <el-button type="primary" :loading="saving" @click="save">保存</el-button>
        </div>
      </template>
      <div v-else class="readonly-tip">普通用户只读，如需修改请联系管理员</div>
    </el-card>
  </div>
</template>

<style scoped>
.breadcrumb {
  margin-bottom: 16px;
}
.hint {
  width: 100%;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.hint-inline {
  margin-left: 10px;
  color: #909399;
  font-size: 12px;
}
.preset-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(220px, 1fr));
  gap: 10px;
  width: 100%;
}
.preset-card {
  border: 1px solid #dcdfe6;
  border-radius: 8px;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
}
.preset-card:hover {
  border-color: #409eff;
}
.preset-card.active {
  border-color: #409eff;
  background: #ecf5ff;
}
.preset-card.disabled {
  cursor: not-allowed;
  opacity: 0.5;
}
.preset-title {
  font-weight: 600;
  color: #303133;
  margin-bottom: 4px;
}
.preset-desc {
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.preset-alert {
  margin-top: 8px;
}
.custom-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
  flex-wrap: wrap;
}
.param-label {
  color: #606266;
  font-size: 13px;
}
.param-gap {
  margin-left: 14px;
}
.actions {
  margin-top: 8px;
  padding-left: 120px;
}
.readonly-tip {
  padding-left: 120px;
  color: #909399;
  font-size: 13px;
}
</style>
