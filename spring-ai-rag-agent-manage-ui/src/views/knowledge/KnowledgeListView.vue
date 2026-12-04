<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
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
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const submitting = ref(false)
const form = reactive({ name: '', description: '' })
const rules: FormRules = {
  name: [
    { required: true, message: '请输入知识库名称', trigger: 'blur' },
    { max: 50, message: '名称最长50字符', trigger: 'blur' },
  ],
  description: [{ max: 500, message: '描述最长500字符', trigger: 'blur' }],
}

// ---- 授权 dialog ----
const authVisible = ref(false)
const authKb = ref<KbView | null>(null)
const authLoading = ref(false)
const authSaving = ref(false)
const allUsers = ref<UserView[]>([])
const checkedUserIds = ref<number[]>([])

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
  dialogVisible.value = true
}

function openEdit(row: KbView) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  form.name = row.name
  form.description = row.description || ''
  dialogVisible.value = true
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    if (dialogMode.value === 'create') {
      await createKb({ name: form.name, description: form.description || undefined })
      ElMessage.success('创建成功')
    } else if (editingId.value != null) {
      await updateKb(editingId.value, { name: form.name, description: form.description || undefined })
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
      `确认删除知识库「${row.name}」？将同时删除其下全部授权（文档与分段删除在 M2 接入）。`,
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
        <el-table-column label="创建时间" width="180">
          <template #default="{ row }">{{ (row.createdAt || '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="操作" :width="userStore.isAdmin() ? 300 : 100" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="gotoDocuments(row)">查看</el-button>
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
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="authVisible" :title="`授权 - ${authKb?.name || ''}`" width="480px" v-loading="authLoading">
      <el-checkbox-group v-model="checkedUserIds">
        <div v-for="u in allUsers" :key="u.id" class="auth-item">
          <el-checkbox :value="u.id">
            {{ u.username }}{{ u.nickname ? `（${u.nickname}）` : '' }}
            <el-tag v-if="u.role === 'ADMIN'" size="small" type="danger">管理员</el-tag>
          </el-checkbox>
        </div>
      </el-checkbox-group>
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
</style>
