<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

interface MenuItem {
  index: string
  title: string
  icon?: string
}

const menuItems = computed<MenuItem[]>(() => {
  const items: MenuItem[] = [
    { index: '/', title: '首页', icon: 'HomeFilled' },
    { index: '/knowledge', title: '知识库管理', icon: 'Collection' },
    { index: '/chat', title: '智能问答', icon: 'ChatDotRound' },
  ]
  if (userStore.isAdmin()) {
    items.push({ index: '/admin/search-traces', title: '检索报表', icon: 'DataAnalysis' })
    items.push({ index: '/admin/eval-runs', title: '评测报表', icon: 'TrendCharts' })
    items.push({ index: '/admin/feedback', title: '反馈列表', icon: 'ChatLineSquare' })
    items.push({ index: '/admin/usage', title: '用量与成本', icon: 'Money' })
    items.push({ index: '/system/users', title: '用户管理', icon: 'User' })
  }
  return items
})

/** 当前激活菜单：文档管理页高亮父级知识库菜单 */
function activeMenu(): string {
  if (route.name === 'knowledge-documents') return '/knowledge'
  return route.path
}

async function handleLogout() {
  await userStore.logout()
  ElMessage.success('已退出登录')
  router.push('/login')
}
</script>

<template>
  <el-container class="main-layout">
    <el-aside width="220px" class="aside">
      <div class="logo">知识库管理平台</div>
      <el-menu
        :default-active="activeMenu()"
        router
        background-color="#001529"
        text-color="rgba(255,255,255,0.7)"
        active-text-color="#409eff"
        class="side-menu"
      >
        <el-menu-item v-for="item in menuItems" :key="item.index" :index="item.index">
          <span>{{ item.title }}</span>
        </el-menu-item>
      </el-menu>
    </el-aside>

    <el-container>
      <el-header class="header" height="56px">
        <div class="header-left">{{ route.meta.title ?? '' }}</div>
        <div class="header-right">
          <span class="user-name">{{ userStore.user?.nickname || userStore.user?.username || '用户' }}</span>
          <el-button type="primary" link @click="handleLogout">退出登录</el-button>
        </div>
      </el-header>
      <el-main class="main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.main-layout {
  height: 100vh;
}
.aside {
  background-color: #001529;
  overflow-y: auto;
}
.logo {
  height: 56px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  font-size: 16px;
  font-weight: 600;
  border-bottom: 1px solid rgba(255, 255, 255, 0.1);
}
.side-menu {
  border-right: none;
}
.header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid #e4e7ed;
  background: #fff;
}
.header-left {
  font-size: 16px;
  font-weight: 600;
}
.header-right {
  display: flex;
  align-items: center;
  gap: 12px;
}
.user-name {
  color: #606266;
  font-size: 14px;
}
.main {
  background: #f5f7fa;
  overflow-y: auto;
}
</style>
