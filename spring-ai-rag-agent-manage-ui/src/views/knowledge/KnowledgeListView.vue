<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'

interface KnowledgeItem {
  id: number
  name: string
  description: string
  docCount: number
  createTime: string
}

const router = useRouter()

const tableData = ref<KnowledgeItem[]>([
  {
    id: 1,
    name: '产品手册知识库',
    description: '产品使用手册与常见问题汇总',
    docCount: 18,
    createTime: '2026-11-01 10:20:00',
  },
  {
    id: 2,
    name: 'API 文档知识库',
    description: '后端接口文档与示例代码说明',
    docCount: 15,
    createTime: '2026-11-15 14:05:32',
  },
  {
    id: 3,
    name: '内部制度知识库',
    description: '公司内部规章制度与流程文档',
    docCount: 9,
    createTime: '2026-12-01 09:12:47',
  },
])

// ---- 新建知识库 dialog ----
const dialogVisible = ref(false)
const formRef = ref<FormInstance>()
const form = reactive({ name: '', description: '' })
const rules: FormRules = {
  name: [{ required: true, message: '请输入知识库名称', trigger: 'blur' }],
}

function openCreateDialog() {
  form.name = ''
  form.description = ''
  dialogVisible.value = true
}

function handleSave() {
  formRef.value?.validate((valid) => {
    if (!valid) return
    // 仅前端演示：塞入本地列表 + 成功提示，不调接口
    tableData.value.unshift({
      id: Date.now(),
      name: form.name,
      description: form.description || '（无描述）',
      docCount: 0,
      createTime: new Date().toLocaleString('zh-CN', { hour12: false }),
    })
    dialogVisible.value = false
    ElMessage.success('演示模式：知识库创建成功（仅保存在本地）')
  })
}

function handleAction(action: string) {
  ElMessage.info(`演示模式：「${action}」按钮暂未实现`)
}

function gotoDocuments(row: KnowledgeItem) {
  router.push(`/knowledge/${row.id}/documents`)
}
</script>

<template>
  <div>
    <div class="toolbar">
      <el-button type="primary" @click="openCreateDialog">新建知识库</el-button>
    </div>

    <el-card shadow="never">
      <el-table :data="tableData" border stripe>
        <el-table-column prop="name" label="知识库名称" min-width="160" />
        <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip />
        <el-table-column prop="docCount" label="文档数" width="90" align="center" />
        <el-table-column prop="createTime" label="创建时间" width="180" />
        <el-table-column label="操作" width="240" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="gotoDocuments(row)">查看</el-button>
            <el-button link type="primary" @click="handleAction('编辑')">编辑</el-button>
            <el-button link type="danger" @click="handleAction('删除')">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="dialogVisible" title="新建知识库" width="480px">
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
            maxlength="200"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="handleSave">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 16px;
}
</style>
