<script setup lang="ts">
const stats = [
  { label: '知识库数', value: 3, color: '#409eff' },
  { label: '文档数', value: 42, color: '#67c23a' },
  { label: '今日问答数', value: 128, color: '#e6a23c' },
]
</script>

<template>
  <div class="home">
    <el-row :gutter="16">
      <el-col v-for="s in stats" :key="s.label" :span="8">
        <el-card shadow="hover" class="stat-card">
          <div class="stat-value" :style="{ color: s.color }">{{ s.value }}</div>
          <div class="stat-label">{{ s.label }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="intro-card">
      <template #header>
        <span>系统介绍</span>
      </template>
      <p>
        本平台是基于 Spring AI 的 RAG（检索增强生成）知识库问答管理后台前端脚手架，
        提供知识库管理、文档管理、问答测试与系统管理等基础功能页面。
      </p>
      <p>
        当前为<strong>演示模式</strong>：所有数据均为前端写死的 mock 数据，
        未与任何后端服务联调。后续对接
        <code>spring-ai-rag-agent-manage-admin</code>（端口 8088）接口后即可切换为真实数据。
      </p>
      <p>技术栈：Vue 3（组合式 API）+ Vite + TypeScript + Element Plus + Vue Router + Pinia。</p>
    </el-card>
  </div>
</template>

<style scoped>
.stat-card {
  text-align: center;
}
.stat-value {
  font-size: 32px;
  font-weight: 700;
}
.stat-label {
  margin-top: 8px;
  color: #909399;
  font-size: 14px;
}
.intro-card {
  margin-top: 16px;
}
.intro-card p {
  line-height: 1.8;
  color: #606266;
  margin: 8px 0;
}
</style>
