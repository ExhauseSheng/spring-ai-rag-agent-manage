<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { ApiError } from '@/api/http'
import { getCaptcha } from '@/api/auth'
import type { CaptchaView } from '@/types/api'

const router = useRouter()
const route = useRoute()
const userStore = useUserStore()

const formRef = ref<FormInstance>()
const loading = ref(false)
const captcha = ref<CaptchaView | null>(null)
const captchaLoading = ref(false)
const captchaError = ref('')

const form = reactive({
  username: '',
  password: '',
  captchaCode: '',
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
  captchaCode: [
    { required: true, message: '请输入验证码', trigger: 'blur' },
    {
      validator: (_rule, _value, callback) => {
        if (!captcha.value) {
          callback(new Error('请先获取验证码'))
        } else {
          callback()
        }
      },
      trigger: ['blur', 'change'],
    },
  ],
}

async function loadCaptcha() {
  if (captchaLoading.value) return
  captchaLoading.value = true
  captchaError.value = ''
  try {
    captcha.value = await getCaptcha()
    form.captchaCode = ''
  } catch {
    captcha.value = null
    captchaError.value = '验证码加载失败，点击重试'
  } finally {
    captchaLoading.value = false
  }
}

function onCaptchaInput(value: string) {
  const maxLength = captcha.value?.length ?? 4
  form.captchaCode = value.replace(/\s+/g, '').toUpperCase().slice(0, maxLength)
}

async function handleLogin() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  if (!captcha.value) {
    ElMessage.error('请先获取验证码')
    return
  }
  loading.value = true
  try {
    await userStore.login(
      form.username,
      form.password,
      captcha.value.captchaId,
      form.captchaCode.trim().toUpperCase(),
    )
    ElMessage.success('登录成功')
    const redirect = (route.query.redirect as string) || '/'
    router.push(redirect)
  } catch (e) {
    if (e instanceof ApiError) {
      ElMessage.error(e.message)
      // 400/401：验证码已被消费或过期/凭据错误 → 清空并自动换图
      // 429：限流提示且不自动刷新，避免继续打接口；用户可手动换一张
      if (e.code === 400 || e.code === 401) {
        form.captchaCode = ''
        await loadCaptcha()
      }
    } else {
      ElMessage.error('登录失败')
    }
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void loadCaptcha()
})
</script>

<template>
  <div class="login-page">
    <el-card class="login-card">
      <template #header>
        <div class="login-title">知识库管理平台</div>
      </template>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        @submit.prevent="handleLogin"
      >
        <el-form-item label="用户名" prop="username">
          <el-input v-model="form.username" placeholder="请输入用户名" size="large" autocomplete="username" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="请输入密码"
            size="large"
            show-password
            autocomplete="current-password"
            @keyup.enter="handleLogin"
          />
        </el-form-item>
        <el-form-item label="验证码" prop="captchaCode">
          <div class="captcha-row">
            <el-input
              v-model="form.captchaCode"
              :maxlength="captcha?.length ?? 4"
              placeholder="请输入验证码"
              size="large"
              autocomplete="off"
              @input="onCaptchaInput"
              @keyup.enter="handleLogin"
            />
            <button
              type="button"
              class="captcha-img-btn"
              :disabled="captchaLoading || loading"
              aria-label="刷新验证码"
              @click="loadCaptcha"
            >
              <img
                v-if="captcha"
                :src="captcha.image"
                alt="验证码，点击刷新"
                class="captcha-img"
                :class="{ 'is-loading': captchaLoading }"
              />
              <span v-else class="captcha-placeholder">
                {{ captchaLoading ? '加载中...' : captchaError || '验证码加载失败，点击重试' }}
              </span>
            </button>
          </div>
          <div class="captcha-actions">
            <el-button
              link
              type="primary"
              size="small"
              :loading="captchaLoading"
              :disabled="captchaLoading || loading"
              @click="loadCaptcha"
            >
              换一张
            </el-button>
          </div>
        </el-form-item>
        <el-button
          type="primary"
          size="large"
          class="login-btn"
          :loading="loading"
          :disabled="captchaLoading"
          @click="handleLogin"
        >
          登 录
        </el-button>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.login-page {
  height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #1f2d3d 0%, #2c3e50 100%);
}
.login-card {
  width: 400px;
}
.login-title {
  text-align: center;
  font-size: 18px;
  font-weight: 600;
}
.captcha-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
}
.captcha-row .el-input {
  flex: 1;
}
.captcha-img-btn {
  width: 130px;
  height: 48px;
  padding: 0;
  border: 1px solid var(--el-border-color);
  border-radius: 4px;
  background: #fff;
  cursor: pointer;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.captcha-img-btn:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 2px;
}
.captcha-img-btn:disabled {
  cursor: not-allowed;
}
.captcha-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}
.captcha-img.is-loading {
  opacity: 0.5;
}
.captcha-placeholder {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.4;
  padding: 0 6px;
  text-align: center;
}
.captcha-actions {
  width: 100%;
  display: flex;
  justify-content: flex-end;
  line-height: 1.2;
  margin-top: 2px;
}
.login-btn {
  width: 100%;
  margin-top: 8px;
}
</style>
