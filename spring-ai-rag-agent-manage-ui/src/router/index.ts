import { createRouter, createWebHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'
import { getToken } from '@/api/http'
import { useUserStore } from '@/stores/user'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { title: '登录' },
  },
  {
    path: '/',
    component: () => import('@/layout/MainLayout.vue'),
    children: [
      {
        path: '',
        name: 'home',
        component: () => import('@/views/HomeView.vue'),
        meta: { title: '首页' },
      },
      {
        path: 'knowledge',
        name: 'knowledge-list',
        component: () => import('@/views/knowledge/KnowledgeListView.vue'),
        meta: { title: '知识库管理' },
      },
      {
        path: 'knowledge/:id/documents',
        name: 'knowledge-documents',
        component: () => import('@/views/knowledge/DocumentListView.vue'),
        meta: { title: '文档管理' },
      },
      {
        // 文档详情-分段管理（功能设计 3.1 路由约定）
        path: 'knowledge/:id/documents/:docId/chunks',
        name: 'document-chunks',
        component: () => import('@/views/knowledge/ChunkListView.vue'),
        meta: { title: '分段管理' },
      },
      {
        // 召回测试（M3，功能设计 4.4 路由约定，按授权）
        path: 'knowledge/:id/recall-test',
        name: 'recall-test',
        component: () => import('@/views/knowledge/RecallTestView.vue'),
        meta: { title: '召回测试' },
      },
      {
        // 问答配置（M3，功能设计 4.5 路由约定：仅管理员可编辑，普通用户只读）
        path: 'knowledge/:id/chat-config',
        name: 'chat-config',
        component: () => import('@/views/knowledge/QaConfigView.vue'),
        meta: { title: '问答配置' },
      },
      {
        // M4：对话页（功能设计 3.1 路由约定 /chat；按授权，库下拉只列可见库）
        path: 'chat',
        name: 'chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { title: '智能问答' },
      },
      {
        path: 'system/users',
        name: 'system-users',
        component: () => import('@/views/system/UsersView.vue'),
        meta: { title: '用户管理', requiresAdmin: true },
      },
      {
        // P1.1-S14 G4 报表：检索 trace 列表/详情（仅 ADMIN，接口同为 hasRole('ADMIN')）
        path: 'admin/search-traces',
        name: 'search-traces',
        component: () => import('@/views/report/SearchTraceListView.vue'),
        meta: { title: '检索报表', requiresAdmin: true },
      },
      {
        // P1.1-S14 G4 报表：评测 run 列表/详情/发起（仅 ADMIN）
        path: 'admin/eval-runs',
        name: 'eval-runs',
        component: () => import('@/views/report/EvalRunListView.vue'),
        meta: { title: '评测报表', requiresAdmin: true },
      },
      {
        // P1.1 G8c：答案反馈列表（ADMIN；rating 过滤 + 关联 trace 详情）
        path: 'admin/feedback',
        name: 'feedback-list',
        component: () => import('@/views/report/FeedbackListView.vue'),
        meta: { title: '反馈列表', requiresAdmin: true },
      },
      {
        // A1：用量与成本报表（ADMIN；按天/按库/按用户聚合 qa_usage）
        path: 'admin/usage',
        name: 'usage-report',
        component: () => import('@/views/report/UsageReportView.vue'),
        meta: { title: '用量与成本', requiresAdmin: true },
      },
    ],
  },
  {
    // 403 页：需要登录（上方 token 守卫），但不要求 admin，避免死循环
    path: '/403',
    name: 'forbidden',
    component: () => import('@/views/ForbiddenView.vue'),
    meta: { title: '403' },
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/views/NotFoundView.vue'),
    meta: { title: '404' },
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
})

router.beforeEach((to) => {
  const title = to.meta.title as string | undefined
  document.title = title ? `${title} - 知识库管理平台` : '知识库管理平台'

  const hasToken = !!getToken()
  if (to.name !== 'login' && !hasToken) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.name === 'login' && hasToken) {
    return { name: 'home' }
  }
  // 路由级权限：仅管理员页；普通用户跳 403（接口级 403 由 http.ts 兜底）
  if (to.meta.requiresAdmin && !useUserStore().isAdmin()) {
    return { name: 'forbidden', query: { from: to.fullPath } }
  }
  return true
})

export default router
