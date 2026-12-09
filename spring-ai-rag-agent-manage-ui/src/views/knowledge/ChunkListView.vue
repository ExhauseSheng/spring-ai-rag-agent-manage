<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createChunk,
  deleteChunk,
  listChunks,
  updateChunk,
  type ChunkView,
} from '@/api/chunks'
import { getDocument, type DocView } from '@/api/documents'
import { ApiError } from '@/api/http'
import { useUserStore } from '@/stores/user'

/**
 * 分段管理页（文档详情，功能设计 4.3；排期 M2 #8）。
 * - 列：序号、内容（截断预览 + 展开全文）、字数、来源位置、操作
 * - 分页 20/页；编辑 ≤2000 字；新增可指定位置（末尾或某序号后），序号自动重排
 * - 普通用户（被授权）只读，管理按钮不渲染
 * - 空态：解析成功但 0 分段 → "未解析出有效内容"（P0 无 OCR，属预期）
 */

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const isAdmin = computed(() => userStore.isAdmin())

const kbId = computed(() => String(route.params.id ?? ''))
const docId = computed(() => String(route.params.docId ?? ''))

const doc = ref<DocView | null>(null)
const chunks = ref<ChunkView[]>([])
const total = ref(0)
const page = ref(1)
const loading = ref(false)

const PAGE_SIZE = 20 // 功能设计 4.3：每页 20 条

// ===== 展开全文（预览截断，点击展开——功能设计 4.3）=====
const expandedIds = ref<Set<string>>(new Set())
function toggleExpand(id: string) {
  if (expandedIds.value.has(id)) expandedIds.value.delete(id)
  else expandedIds.value.add(id)
}
const PREVIEW_LEN = 80
function preview(content: string): string {
  return content.length > PREVIEW_LEN ? content.slice(0, PREVIEW_LEN) + '…' : content
}

async function loadDoc() {
  try {
    doc.value = await getDocument(docId.value)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载文档失败')
    router.push(`/knowledge/${kbId.value}/documents`)
  }
}

async function loadChunks() {
  loading.value = true
  try {
    let pageData = await listChunks(docId.value, page.value)
    // 防御性数值化：后端 total 曾因全局 long→String 序列化为字符串（M2-007/008 根因），
    // Number() 保证 total+1 等算术为数值语义而非字符串拼接
    total.value = Number(pageData.total) || 0
    chunks.value = pageData.list
    // 越界钳制：请求页超出实际范围（URL 手输越界 / 并发删段 / 陈旧跳转）
    // → 自动回退到实际末页重载，杜绝"有数据却整页空白"（M2-007/008 通用防线）
    if (chunks.value.length === 0 && total.value > 0 && page.value > 1) {
      page.value = Math.max(1, Math.ceil(total.value / PAGE_SIZE))
      pageData = await listChunks(docId.value, page.value)
      total.value = Number(pageData.total) || 0
      chunks.value = pageData.list
    }
    expandedIds.value = new Set()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '加载分段失败')
  } finally {
    loading.value = false
  }
}

function gotoPage(p: number) {
  page.value = p
  loadChunks()
}

// ===== 编辑分段（≤2000 字，保存即生效）=====
const editVisible = ref(false)
const editSaving = ref(false)
const editing = ref<ChunkView | null>(null)
const editForm = reactive({ content: '' })
const editRef = ref<FormInstance>()
const editRules: FormRules = {
  content: [{ required: true, message: '请输入分段内容', trigger: 'blur' }],
}

function openEdit(row: ChunkView) {
  editing.value = row
  editForm.content = row.content
  editVisible.value = true
}

async function submitEdit() {
  const valid = await editRef.value?.validate().catch(() => false)
  if (!valid) return
  if (editForm.content.length > 2000) {
    ElMessage.error('分段内容最长2000字')
    return
  }
  editSaving.value = true
  try {
    await updateChunk(editing.value!.id, editForm.content)
    ElMessage.success('保存成功')
    editVisible.value = false
    await loadChunks()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    editSaving.value = false
  }
}

// ===== 新增分段（指定位置：末尾或某序号后）=====
const addVisible = ref(false)
const adding = ref(false)
const addForm = reactive({ content: '', position: 'end' as 'end' | 'after', afterSeq: 1 })
const addRef = ref<FormInstance>()
const addRules: FormRules = {
  content: [{ required: true, message: '请输入分段内容', trigger: 'blur' }],
}

function openAdd() {
  addForm.content = ''
  addForm.position = 'end'
  addForm.afterSeq = chunks.value.length > 0 ? chunks.value[chunks.value.length - 1].seq : 1
  addVisible.value = true
}

async function submitAdd() {
  const valid = await addRef.value?.validate().catch(() => false)
  if (!valid) return
  if (addForm.content.length > 2000) {
    ElMessage.error('分段内容最长2000字')
    return
  }
  adding.value = true
  try {
    await createChunk(
      docId.value,
      addForm.content,
      addForm.position === 'after' ? addForm.afterSeq : undefined,
    )
    ElMessage.success('新增成功')
    addVisible.value = false
    // 跳到新段所在页（M2-008）：按插入位置精确定位——
    // 指定序号后 → 新段 seq = afterSeq+1；末尾 → 旧 total+1（Number 防字符串拼接）
    const insertedSeq =
      addForm.position === 'after' ? addForm.afterSeq + 1 : Number(total.value) + 1
    page.value = Math.max(1, Math.ceil(insertedSeq / PAGE_SIZE))
    await loadChunks() // 越界时由 loadChunks 内钳制回末页（防线）
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '新增失败')
  } finally {
    adding.value = false
  }
}

// ===== 删除分段（二次确认）=====
async function handleDelete(row: ChunkView) {
  try {
    await ElMessageBox.confirm(
      `确认删除第 ${row.seq} 号分段？删除后序号自动重排，该段不再参与召回。`,
      '删除分段',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteChunk(row.id)
    ElMessage.success('已删除')
    // 删除后若当前页变空且非首页，回退一页
    if (chunks.value.length === 1 && page.value > 1) {
      page.value -= 1
    }
    await loadChunks()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

// ===== 空态判定（功能设计 4.3）=====
const emptyText = computed(() => {
  if (!doc.value) return '暂无分段'
  if (doc.value.status === 'PARSING') return '文档解析中，请稍候…'
  if (doc.value.status === 'FAILED') {
    return `解析失败${doc.value.failReason ? '：' + doc.value.failReason : ''}，可返回列表重新解析`
  }
  return '未解析出有效内容，建议更换文件或重新解析'
})

onMounted(async () => {
  // 支持 URL 直达指定页（?page=N，M2-007 反馈的翻页方式）：非法值回落第 1 页，
  // 越界值由 loadChunks 内钳制回末页
  const q = Number(route.query.page)
  page.value = Number.isFinite(q) && q >= 1 ? Math.floor(q) : 1
  await Promise.all([loadDoc(), loadChunks()])
})
</script>

<template>
  <div>
    <el-breadcrumb separator="/" class="breadcrumb">
      <el-breadcrumb-item :to="{ path: '/knowledge' }">知识库管理</el-breadcrumb-item>
      <el-breadcrumb-item :to="{ path: `/knowledge/${kbId}/documents` }">
        文档管理{{ doc ? `（${doc.filename}）` : '' }}
      </el-breadcrumb-item>
      <el-breadcrumb-item>分段管理</el-breadcrumb-item>
    </el-breadcrumb>

    <div class="toolbar">
      <!-- 解析中/失败时隐藏新增入口（无有效分段可言）；管理员才渲染 -->
      <el-button
        v-if="isAdmin && doc?.status === 'SUCCESS'"
        type="primary"
        @click="openAdd"
      >
        新增分段
      </el-button>
      <span class="hint">
        共 {{ total }} 段
        <template v-if="doc"> · 策略 {{ doc.splitStrategy }}</template>
      </span>
    </div>

    <el-card shadow="never">
      <el-table :data="chunks" border stripe v-loading="loading">
        <el-table-column prop="seq" label="序号" width="70" align="center" />
        <el-table-column label="分段内容" min-width="360">
          <template #default="{ row }">
            <div class="chunk-content" :class="{ expanded: expandedIds.has(row.id) }">
              {{ expandedIds.has(row.id) ? row.content : preview(row.content) }}
            </div>
            <el-button
              v-if="row.content.length > PREVIEW_LEN"
              link
              type="primary"
              size="small"
              @click="toggleExpand(row.id)"
            >
              {{ expandedIds.has(row.id) ? '收起' : '展开全文' }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column prop="charCount" label="字数" width="80" align="center" />
        <el-table-column label="来源位置" width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.sourceRef || '-' }}</template>
        </el-table-column>
        <el-table-column v-if="isAdmin" label="操作" width="140" align="center">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span>{{ emptyText }}</span>
        </template>
      </el-table>

      <div v-if="total > PAGE_SIZE" class="pager">
        <el-pagination
          layout="prev, pager, next, total"
          :total="total"
          :page-size="PAGE_SIZE"
          :current-page="page"
          @current-change="gotoPage"
        />
      </div>
    </el-card>

    <!-- 编辑分段：textarea 全文，≤2000 字（功能设计 4.3） -->
    <el-dialog v-model="editVisible" title="编辑分段" width="640px" :close-on-click-modal="false">
      <el-form ref="editRef" :model="editForm" :rules="editRules" label-width="60px">
        <el-form-item label="内容" prop="content">
          <el-input
            v-model="editForm.content"
            type="textarea"
            :rows="12"
            maxlength="2000"
            show-word-limit
            placeholder="分段内容（最多 2000 字）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 新增分段：指定位置（末尾或某序号后），保存后序号自动重排 -->
    <el-dialog v-model="addVisible" title="新增分段" width="640px" :close-on-click-modal="false">
      <el-form ref="addRef" :model="addForm" :rules="addRules" label-width="80px">
        <el-form-item label="插入位置">
          <el-radio-group v-model="addForm.position">
            <el-radio value="end">末尾</el-radio>
            <el-radio value="after">指定序号后</el-radio>
          </el-radio-group>
          <el-input-number
            v-if="addForm.position === 'after'"
            v-model="addForm.afterSeq"
            :min="1"
            :max="Math.max(total, 1)"
            size="small"
            class="after-seq"
          />
        </el-form-item>
        <el-form-item label="内容" prop="content">
          <el-input
            v-model="addForm.content"
            type="textarea"
            :rows="10"
            maxlength="2000"
            show-word-limit
            placeholder="分段内容（最多 2000 字）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="addVisible = false">取消</el-button>
        <el-button type="primary" :loading="adding" @click="submitAdd">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.breadcrumb {
  margin-bottom: 16px;
}
.toolbar {
  margin-bottom: 16px;
  display: flex;
  gap: 12px;
  align-items: center;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.chunk-content {
  white-space: pre-wrap;
  word-break: break-all;
  line-height: 1.5;
}
.chunk-content:not(.expanded) {
  max-height: 3.2em;
  overflow: hidden;
}
.pager {
  margin-top: 12px;
  display: flex;
  justify-content: flex-end;
}
.after-seq {
  margin-left: 12px;
}
</style>
