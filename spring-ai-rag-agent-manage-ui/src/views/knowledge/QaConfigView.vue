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
