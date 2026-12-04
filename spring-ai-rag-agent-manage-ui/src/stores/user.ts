import { ref } from 'vue'
import { defineStore } from 'pinia'

/** 用户 mock store：不调用任何后端接口，仅在前端维护登录态 */
export const useUserStore = defineStore('user', () => {
  const token = ref<string>('')
  const username = ref<string>('')
  const nickname = ref<string>('')

  function login(name: string) {
    // 演示模式：本地生成一个假 token
    token.value = `mock-token-${Date.now()}`
    username.value = name
    nickname.value = name || '演示用户'
  }

  function logout() {
    token.value = ''
    username.value = ''
    nickname.value = ''
  }

  const isLoggedIn = () => token.value.length > 0

  return { token, username, nickname, login, logout, isLoggedIn }
})
