<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'

const route = useRoute()

const knowledgeId = computed(() => String(route.params.id ?? ''))

interface DocItem {
  name: string
  size: string
  status: 'success' | 'failed' | 'processing'
  uploadTime: string
}

const docs = ref<DocItem[]>([
  { name: '产品使用手册v2.pdf', size: '3.2 MB', status: 'success', uploadTime: '2026-11-02 10:00:11' },
  { name: '常见问题FAQ.docx', size: '860 KB', status: 'success', uploadTime: '2026-11-08 15:42:30' },
  { name: '旧版架构说明.txt', size: '45 KB', status: 'failed', uploadTime: '2026-11-20 09:11:05' },
  { name: '2026年度规划.pptx', size: '8.7 MB', status: 'processing', uploadTime: '2026-12-03 17:26:44' },
])

const statusMap: Record<DocItem['status'], { label: string; type: 'success' | 'danger' | 'warning' }> = {
  success: { label: '解析成功', type: 'success' },
  failed: { label: '解析失败', type: 'danger' },
  processing: { label: '解析中', type: 'warning' },
}

function handleUpload() {
  ElMessage.info('演示模式：上传文档暂未实现，未连接后端')
}

function handleAction(action: string, row: DocItem) {
  ElMessage.info(`演示模式：「${action}」（${row.name}）暂未实现`)
}
</script>

<template>
  <div>
    <el-breadcrumb separator="/" class="breadcrumb">
      <el-breadcrumb-item :to="{ path: '/knowledge' }">知识库管理</el-breadcrumb-item>
      <el-breadcrumb-item>文档管理（ID: {{ knowledgeId }}）</el-breadcrumb-item>
    </el-breadcrumb>

    <div class="toolbar">
      <el-button type="primary" @click="handleUpload">上传文档</el-button>
    </div>

    <el-card shadow="never">
      <el-table :data="docs" border stripe>
        <el-table-column prop="name" label="文件名" min-width="220" show-overflow-tooltip />
        <el-table-column prop="size" label="大小" width="100" align="center" />
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="statusMap[row.status as DocItem['status']].type">
              {{ statusMap[row.status as DocItem['status']].label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="uploadTime" label="上传时间" width="180" />
        <el-table-column label="操作" width="240" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="handleAction('查看', row)">查看</el-button>
            <el-button link type="primary" @click="handleAction('重新解析', row)">重新解析</el-button>
            <el-button link type="danger" @click="handleAction('删除', row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.breadcrumb {
  margin-bottom: 16px;
}
.toolbar {
  margin-bottom: 16px;
}
</style>
