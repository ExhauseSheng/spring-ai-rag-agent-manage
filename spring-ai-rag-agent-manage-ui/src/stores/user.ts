import { ref } from 'vue'
import { defineStore } from 'pinia'
import { login as apiLogin, logout as apiLogout } from '@/api/auth'
import { clearToken, getToken, setToken } from '@/api/http'
import type { UserView } from '@/types/api'

const USER_KEY = 'user'

export const useUserStore = defineStore('user', () => {
  const token = ref<string>(getToken())
  const user = ref<UserView | null>(loadStoredUser())

  function loadStoredUser(): UserView | null {
    try {
      const raw = localStorage.getItem(USER_KEY)
      if (!raw) return null
      const user = JSON.parse(raw) as UserView
      // 兼容旧版本缓存：历史上 id 曾以 number 存储（已失真），统一转为字符串，
      // 保证与后端新格式（字符串 id）及列表数据做相等比较时类型一致（M1-001）
      if (typeof user.id === 'number') {
        user.id = String(user.id)
      }
      return user
    } catch {
      return null
    }
  }

  async function login(name: string, password: string, captchaId: string, captchaCode: string) {
    const data = await apiLogin(name, password, captchaId, captchaCode)
    token.value = data.token
    user.value = data.user
    setToken(data.token)
    localStorage.setItem(USER_KEY, JSON.stringify(data.user))
  }

  async function logout() {
    try {
      await apiLogout()
    } catch {
      // 登出接口失败也本地清理
    }
    token.value = ''
    user.value = null
    clearToken()
    localStorage.removeItem(USER_KEY)
  }

  const isLoggedIn = () => token.value.length > 0
  const isAdmin = () => user.value?.role === 'ADMIN'

  return { token, user, login, logout, isLoggedIn, isAdmin }
})
