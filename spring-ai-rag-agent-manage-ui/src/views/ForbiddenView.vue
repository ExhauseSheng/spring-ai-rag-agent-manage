<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()

/** 仅接受站内路径，防开放重定向 */
const from = computed(() => {
  const raw = route.query.from
  const value = Array.isArray(raw) ? raw[0] : raw
  return typeof value === 'string' && value.startsWith('/') && !value.startsWith('//')
    ? value
    : '/'
})
</script>

<template>
  <div class="forbidden">
    <div class="code">403</div>
    <div class="text">无权限访问该资源</div>
    <div v-if="from !== '/'" class="blocked-path">你无权访问该地址：{{ from }}</div>
    <div class="actions">
      <el-button type="primary" @click="router.push('/')">返回首页</el-button>
    </div>
  </div>
</template>

<style scoped>
.forbidden {
  height: 100vh;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 16px;
}
.code {
  font-size: 96px;
  font-weight: 700;
  color: #f56c6c;
}
.text {
  color: #909399;
  font-size: 16px;
}
.blocked-path {
  max-width: 560px;
  padding: 0 16px;
  color: #606266;
  font-size: 14px;
  line-height: 1.6;
  text-align: center;
  word-break: break-all;
}
.actions {
  display: flex;
  gap: 12px;
}
</style>