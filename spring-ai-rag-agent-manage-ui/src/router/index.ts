import { createRouter, createWebHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'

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
        path: 'chat-test',
        name: 'chat-test',
        component: () => import('@/views/ChatTestView.vue'),
        meta: { title: '问答测试' },
      },
      {
        path: 'system/users',
        name: 'system-users',
        component: () => import('@/views/system/UsersView.vue'),
        meta: { title: '用户管理' },
      },
    ],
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

  // 简单守卫：除登录页外，未登录（无 mock token）跳登录页。
  // 为演示方便，首次访问时若无 store 状态，允许直接进入（仅登录页表单会写入 token）。
  // 这里只拦截显式的 logout 之后场景由调用方处理，不做硬跳转，避免刷新丢状态。
  return true
})

export default router
