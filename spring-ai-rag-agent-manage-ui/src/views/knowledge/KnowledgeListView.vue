<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createKb,
  deleteKb,
  getAuthorizations,
  listKbs,
  saveAuthorizations,
  updateKb,
  type KbView,
} from '@/api/knowledge'
import { listUsers } from '@/api/users'
import { ApiError } from '@/api/http'
import { useUserStore } from '@/stores/user'
import type { UserView } from '@/types/api'

const router = useRouter()
const userStore = useUserStore()

const tableData = ref<KbView[]>([])
const loading = ref(false)
const search = ref('')

// ---- 新建/编辑 dialog ----
const dialogVisible = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')
// 编辑目标 id 为雪花 Long，后端以字符串下发，这里统一 string 透传（M1-001）
const editingId = ref<string | null>(null)
const formRef = ref<FormInstance>()
const submitting = ref(false)
// M2：库级默认分段策略（上传弹窗带出，仅影响新上传文档——功能设计 4.1 表单"分段策略"列）
const form = reactive({
  name: '',
  description: '',
  defaultStrategy: 'RECURSIVE_SEPARATOR',
  defaultTargetLength: 500,
  defaultOverlap: 50,
  defaultHeadingLevel: 2,
})
const rules: FormRules = {
  name: [
    { required: true, message: '请输入知识库名称', trigger: 'blur' },
    { max: 50, message: '名称最长50字符', trigger: 'blur' },
  ],
  description: [{ max: 500, message: '描述最长500字符', trigger: 'blur' }],
}

// 策略选项与参数联动（与上传弹窗同源的 4 种策略，功能设计 4.2 参数表）
const STRATEGY_OPTIONS: { value: string; label: string }[] = [
  { value: 'RECURSIVE_SEPARATOR', label: '递归分隔符（默认）' },
  { value: 'FIXED_LENGTH', label: '固定长度' },
  { value: 'PARAGRAPH', label: '按段落' },
  { value: 'HEADING', label: '按标题层级' },
]
const showLengthParams = computed(
  () => form.defaultStrategy === 'RECURSIVE_SEPARATOR' || form.defaultStrategy === 'FIXED_LENGTH',
)

// ---- 授权 dialog ----
const authVisible = ref(false)
const authKb = ref<KbView | null>(null)
const authLoading = ref(false)
const authSaving = ref(false)
const allUsers = ref<UserView[]>([])
// 授权勾选的 userId 同为雪花 Long，统一 string，避免圆整后保存到错误用户（M1-001）
const checkedUserIds = ref<string[]>([])

async function load() {
  loading.value = true
  try {
    tableData.value = await listKbs(search.value)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载失败')
  } finally {
    loading.value = false
  }
}

function handleSearch() {
  load()
}

function openCreate() {
  dialogMode.value = 'create'
  editingId.value = null
  form.name = ''
  form.description = ''
  // 新建默认：递归分隔符 500/50/2 级（功能设计 4.2 默认值）
  form.defaultStrategy = 'RECURSIVE_SEPARATOR'
  form.defaultTargetLength = 500
  form.defaultOverlap = 50
  form.defaultHeadingLevel = 2
  dialogVisible.value = true
  // 修复缺陷 M1-003：重开弹窗时清除上一次残留的校验错误提示，避免误导用户
  nextTick(() => formRef.value?.clearValidate())
}

function openEdit(row: KbView) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  form.name = row.name
  form.description = row.description || ''
  // 带出库当前默认策略（M2）
  form.defaultStrategy = row.defaultStrategy || 'RECURSIVE_SEPARATOR'
  form.defaultTargetLength = row.defaultTargetLength
  form.defaultOverlap = row.defaultOverlap
  form.defaultHeadingLevel = row.defaultHeadingLevel
  dialogVisible.value = true
  // 修复缺陷 M1-003：重开弹窗时清除上一次残留的校验错误提示，避免误导用户
  nextTick(() => formRef.value?.clearValidate())
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    // 策略参数随表单一并提交（字段名与后端 KbUpsertRequest 对齐；后端断言范围，越界给 400 文案）
    const payload = {
      name: form.name,
      description: form.description || undefined,
      defaultStrategy: form.defaultStrategy,
      defaultTargetLength: form.defaultTargetLength,
      defaultOverlap: form.defaultOverlap,
      defaultHeadingLevel: form.defaultHeadingLevel,
    }
    if (dialogMode.value === 'create') {
      await createKb(payload)
      ElMessage.success('创建成功')
    } else if (editingId.value != null) {
      await updateKb(editingId.value, payload)
      ElMessage.success('保存成功')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '操作失败')
  } finally {
    submitting.value = false
  }
}

async function handleDelete(row: KbView) {
  try {
    await ElMessageBox.confirm(
      `确认删除知识库「${row.name}」？将同时删除其下全部授权，以及其下全部文档与分段。`,
      '删除知识库',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteKb(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

async function openAuth(row: KbView) {
  authKb.value = row
  authVisible.value = true
  authLoading.value = true
  try {
    const [granted, users] = await Promise.all([getAuthorizations(row.id), listUsers()])
    checkedUserIds.value = granted.map((g) => g.userId)
    allUsers.value = users
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载授权失败')
    authVisible.value = false
  } finally {
    authLoading.value = false
  }
}

async function saveAuth() {
  if (!authKb.value) return
  authSaving.value = true
  try {
    await saveAuthorizations(authKb.value.id, checkedUserIds.value)
    ElMessage.success('授权已保存')
    authVisible.value = false
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    authSaving.value = false
  }
}

function gotoDocuments(row: KbView) {
  router.push(`/knowledge/${row.id}/documents`)
}

// M3 入口：召回测试（按授权可用）与问答配置（管理员编辑/普通用户只读）
function gotoRecall(row: KbView) {
  router.push(`/knowledge/${row.id}/recall-test`)
}

function gotoChatConfig(row: KbView) {
  router.push(`/knowledge/${row.id}/chat-config`)
}

onMounted(load)
</script>

<template>
  <div>
    <div class="toolbar">
      <el-input
        v-model="search"
        placeholder="搜索知识库名称"
        clearable
        style="width: 260px"
        @keyup.enter="handleSearch"
        @clear="handleSearch"
      >
        <template #append>
          <el-button @click="handleSearch">搜索</el-button>
        </template>
      </el-input>
      <el-button v-if="userStore.isAdmin()" type="primary" @click="openCreate">新建知识库</el-button>
    </div>

    <el-card shadow="never">
      <el-table :data="tableData" border stripe v-loading="loading">
        <el-table-column prop="name" label="知识库名称" min-width="160" />
        <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">{{ row.description || '-' }}</template>
        </el-table-column>
        <el-table-column prop="docCount" label="文档数" width="90" align="center" />
        <el-table-column prop="chunkCount" label="分段数" width="90" align="center" />
        <el-table-column label="创建时间" width="180">
          <template #default="{ row }">{{ (row.createdAt || '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="操作" :width="userStore.isAdmin() ? 420 : 220" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="gotoDocuments(row)">查看</el-button>
            <!-- M3：召回测试按授权可用；问答配置普通用户只读页 -->
            <el-button link type="success" @click="gotoRecall(row)">召回测试</el-button>
            <el-button link type="info" @click="gotoChatConfig(row)">问答配置</el-button>
            <template v-if="userStore.isAdmin()">
              <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
              <el-button link type="warning" @click="openAuth(row)">授权</el-button>
              <el-button link type="danger" @click="handleDelete(row)">删除</el-button>
            </template>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="dialogVisible"
      :title="dialogMode === 'create' ? '新建知识库' : '编辑知识库'"
      width="480px"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="90px">
        <el-form-item label="名称" prop="name">
          <el-input v-model="form.name" placeholder="请输入知识库名称" maxlength="50" />
        </el-form-item>
        <el-form-item label="描述" prop="description">
          <el-input
            v-model="form.description"
            type="textarea"
            :rows="3"
            placeholder="请输入描述（可选）"
            maxlength="500"
          />
        </el-form-item>
        <!-- M2：库级默认分段策略（上传弹窗带出；改此默认只影响新上传文档） -->
        <el-form-item label="默认分段策略">
          <el-select v-model="form.defaultStrategy" class="strategy-select">
            <el-option
              v-for="opt in STRATEGY_OPTIONS"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="showLengthParams" label="目标长度">
          <el-input-number v-model="form.defaultTargetLength" :min="100" :max="2000" />
          <span class="param-range">100~2000 字</span>
        </el-form-item>
        <el-form-item v-if="showLengthParams" label="重叠长度">
          <el-input-number v-model="form.defaultOverlap" :min="0" :max="500" />
          <span class="param-range">0~500 字，且小于目标长度</span>
        </el-form-item>
        <el-form-item
          v-if="form.defaultStrategy === 'PARAGRAPH'"
          label="最大段长"
        >
          <el-input-number v-model="form.defaultTargetLength" :min="100" :max="2000" />
          <span class="param-range">100~2000 字</span>
        </el-form-item>
        <el-form-item
          v-if="form.defaultStrategy === 'HEADING'"
          label="切分层级"
        >
          <el-input-number v-model="form.defaultHeadingLevel" :min="1" :max="6" />
          <span class="param-range">1~6 级（默认到二级标题）</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="authVisible" :title="`授权 - ${authKb?.name || ''}`" width="480px">
      <!-- v-loading 挂在内容包裹层而非 el-dialog 根：dialog 根为非元素节点，
           直接挂指令会触发 Vue "Runtime directive used on component with
           non-element root node" 警告（M2测试报告 观察项 1） -->
      <div v-loading="authLoading">
        <el-checkbox-group v-model="checkedUserIds">
          <div v-for="u in allUsers" :key="u.id" class="auth-item">
            <el-checkbox :value="u.id">
              {{ u.username }}{{ u.nickname ? `（${u.nickname}）` : '' }}
              <el-tag v-if="u.role === 'ADMIN'" size="small" type="danger">管理员</el-tag>
            </el-checkbox>
          </div>
        </el-checkbox-group>
      </div>
      <template #footer>
        <el-button @click="authVisible = false">取消</el-button>
        <el-button type="primary" :loading="authSaving" @click="saveAuth">保存授权</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 16px;
  display: flex;
  gap: 12px;
}
.auth-item {
  padding: 4px 0;
}
.strategy-select {
  width: 100%;
}
.param-range {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
}
</style>
