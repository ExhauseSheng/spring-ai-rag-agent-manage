<script setup lang="ts">
import { nextTick, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createUser,
  deleteUser,
  listUsers,
  resetPassword,
  updateUser,
  updateUserStatus,
} from '@/api/users'
import { ApiError } from '@/api/http'
import { useUserStore } from '@/stores/user'
import type { UserView } from '@/types/api'

const userStore = useUserStore()
const users = ref<UserView[]>([])
const loading = ref(false)

const dialogVisible = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')
// 编辑目标 id 为雪花 Long，后端以字符串下发，这里统一 string 透传（M1-001）
const editingId = ref<string | null>(null)
const formRef = ref<FormInstance>()
const submitting = ref(false)

const form = reactive({
  username: '',
  password: '',
  nickname: '',
  role: 'USER' as 'ADMIN' | 'USER',
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, message: '密码至少6位', trigger: 'blur' },
  ],
  role: [{ required: true, message: '请选择角色', trigger: 'change' }],
}

async function load() {
  loading.value = true
  try {
    users.value = await listUsers()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  dialogMode.value = 'create'
  editingId.value = null
  form.username = ''
  form.password = ''
  form.nickname = ''
  form.role = 'USER'
  dialogVisible.value = true
  // 修复缺陷 M1-003：重开弹窗时清除上一次残留的校验错误提示，避免误导用户
  nextTick(() => formRef.value?.clearValidate())
}

function openEdit(row: UserView) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  form.username = row.username
  form.password = ''
  form.nickname = row.nickname || ''
  form.role = row.role
  dialogVisible.value = true
  // 修复缺陷 M1-003：重开弹窗时清除上一次残留的校验错误提示，避免误导用户
  nextTick(() => formRef.value?.clearValidate())
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    if (dialogMode.value === 'create') {
      await createUser({
        username: form.username,
        password: form.password,
        nickname: form.nickname || undefined,
        role: form.role,
      })
      ElMessage.success('创建成功')
    } else if (editingId.value != null) {
      await updateUser(editingId.value, {
        nickname: form.nickname || undefined,
        role: form.role,
      })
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

async function handleReset(row: UserView) {
  try {
    await ElMessageBox.confirm(
      `确认重置「${row.username}」的密码？将生成随机新密码，原密码与在线会话立即失效。`,
      '重置密码',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    const res = await resetPassword(row.id)
    await ElMessageBox.alert(
      `新密码（仅显示一次，请复制并转交用户）：\n${res.password}`,
      '密码已重置',
      { confirmButtonText: '我已保存', type: 'success' },
    )
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '重置失败')
  }
}

async function handleStatus(row: UserView) {
  const disabling = row.status === 1
  try {
    await ElMessageBox.confirm(
      disabling ? `确认停用「${row.username}」？其在线会话将立即失效。` : `确认启用「${row.username}」？`,
      disabling ? '停用用户' : '启用用户',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await updateUserStatus(row.id, disabling ? 0 : 1)
    ElMessage.success(disabling ? '已停用' : '已启用')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '操作失败')
  }
}

async function handleDelete(row: UserView) {
  try {
    await ElMessageBox.confirm(`确认删除用户「${row.username}」？其全部知识库授权将同步清除。`, '删除用户', {
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    await deleteUser(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

onMounted(load)
</script>

<template>
  <div>
    <el-card shadow="never">
      <div class="toolbar">
        <el-button type="primary" @click="openCreate">新建用户</el-button>
      </div>
      <el-table :data="users" border stripe v-loading="loading">
        <el-table-column prop="username" label="用户名" min-width="140" />
        <el-table-column prop="nickname" label="姓名" min-width="120">
          <template #default="{ row }">{{ row.nickname || '-' }}</template>
        </el-table-column>
        <el-table-column label="角色" width="120" align="center">
          <template #default="{ row }">
            <el-tag :type="row.role === 'ADMIN' ? 'danger' : 'info'">
              {{ row.role === 'ADMIN' ? '管理员' : '普通用户' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="320" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="warning" @click="handleReset(row)">重置密码</el-button>
            <el-button
              v-if="row.role !== 'ADMIN'"
              link
              :type="row.status === 1 ? 'danger' : 'success'"
              @click="handleStatus(row)"
            >
              {{ row.status === 1 ? '停用' : '启用' }}
            </el-button>
            <el-button
              v-if="row.role !== 'ADMIN' && row.id !== userStore.user?.id"
              link
              type="danger"
              @click="handleDelete(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="dialogVisible"
      :title="dialogMode === 'create' ? '新建用户' : '编辑用户'"
      width="480px"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="80px">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="form.username" :disabled="dialogMode === 'edit'" placeholder="至少3个字符" />
        </el-form-item>
        <el-form-item v-if="dialogMode === 'create'" label="密码" prop="password">
          <el-input v-model="form.password" type="password" placeholder="至少6位" show-password />
        </el-form-item>
        <el-form-item label="姓名" prop="nickname">
          <el-input v-model="form.nickname" placeholder="选填" />
        </el-form-item>
        <el-form-item label="角色" prop="role">
          <el-radio-group v-model="form.role">
            <el-radio value="USER">普通用户</el-radio>
            <el-radio value="ADMIN">管理员</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 12px;
}
</style>
