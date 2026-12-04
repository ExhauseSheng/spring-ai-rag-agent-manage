<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'

interface UserItem {
  username: string
  realName: string
  role: 'admin' | 'user'
  status: 'enabled' | 'disabled'
}

const users = ref<UserItem[]>([
  { username: 'admin', realName: '系统管理员', role: 'admin', status: 'enabled' },
  { username: 'zhangsan', realName: '张三', role: 'user', status: 'enabled' },
  { username: 'lisi', realName: '李四', role: 'user', status: 'disabled' },
])

const roleMap: Record<UserItem['role'], { label: string; type: 'danger' | 'info' }> = {
  admin: { label: '管理员', type: 'danger' },
  user: { label: '普通用户', type: 'info' },
}

const statusMap: Record<UserItem['status'], { label: string; type: 'success' | 'info' }> = {
  enabled: { label: '启用', type: 'success' },
  disabled: { label: '停用', type: 'info' },
}

function handleAction(action: string, row: UserItem) {
  ElMessage.info(`演示模式：「${action}」（${row.username}）暂未实现`)
}
</script>

<template>
  <div>
    <el-card shadow="never">
      <el-table :data="users" border stripe>
        <el-table-column prop="username" label="用户名" min-width="140" />
        <el-table-column prop="realName" label="姓名" min-width="120" />
        <el-table-column label="角色" width="120" align="center">
          <template #default="{ row }">
            <el-tag :type="roleMap[row.role as UserItem['role']].type">
              {{ roleMap[row.role as UserItem['role']].label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="statusMap[row.status as UserItem['status']].type">
              {{ statusMap[row.status as UserItem['status']].label }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="240" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="handleAction('查看', row)">查看</el-button>
            <el-button link type="primary" @click="handleAction('编辑', row)">编辑</el-button>
            <el-button link type="danger" @click="handleAction('删除', row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>
