<template>
  <div class="faq-tab">
    <div class="faq-toolbar">
      <div>
        <h3 class="section-title">FAQ 标准答案</h3>
        <p class="section-subtitle">用户问题高置信命中时直接返回标准答案并附引用，未命中仍走文档检索。</p>
      </div>
      <div class="toolbar-actions">
        <el-button :icon="Refresh" circle plain :loading="loading" @click="loadFaqs" />
        <el-button v-if="canMaintain" type="primary" :icon="Plus" @click="openCreate">新建 FAQ</el-button>
      </div>
    </div>

    <div class="faq-filters">
      <el-input
        v-model="filters.keyword"
        clearable
        placeholder="搜索问题或答案关键词"
        class="filter-keyword"
        @keyup.enter="applyFilters"
        @clear="applyFilters"
      />
      <el-select
        v-model="filters.status"
        clearable
        placeholder="全部状态"
        class="filter-status"
        @change="applyFilters"
      >
        <el-option label="启用" value="ACTIVE" />
        <el-option label="停用" value="DISABLED" />
      </el-select>
      <el-button @click="applyFilters">查询</el-button>
    </div>

    <div v-loading="loading" class="faq-table-wrap">
      <el-table :data="faqs" empty-text="尚未创建 FAQ">
        <el-table-column label="问题" min-width="220">
          <template #default="{ row }">
            <div class="faq-question">{{ row.question }}</div>
            <div v-if="row.aliases.length" class="faq-aliases">
              别名：{{ row.aliases.join(' / ') }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="标准答案" min-width="260">
          <template #default="{ row }">
            <div class="faq-answer">{{ row.answer }}</div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'" effect="plain">
              {{ row.status === 'ACTIVE' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="生效期" width="190">
          <template #default="{ row }">
            <span class="faq-effectivity">{{ effectivityText(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="canMaintain" label="操作" width="190" fixed="right">
          <template #default="{ row }">
            <el-button text size="small" @click="openEdit(row)">编辑</el-button>
            <el-button
              text
              size="small"
              :loading="togglingId === row.id"
              @click="toggleStatus(row)"
            >
              {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
            </el-button>
            <el-button text type="danger" size="small" @click="removeFaq(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="total > filters.size" class="faq-pager">
        <el-pagination
          v-model:current-page="filters.page"
          :page-size="filters.size"
          :total="total"
          layout="prev, pager, next, total"
          @current-change="loadFaqs"
        />
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editing ? '编辑 FAQ' : '新建 FAQ'" width="620px">
      <el-form label-position="top">
        <el-form-item label="问题" required>
          <el-input
            v-model="form.question"
            maxlength="500"
            show-word-limit
            placeholder="例如：年假如何申请？"
          />
        </el-form-item>
        <el-form-item label="标准答案" required>
          <el-input
            v-model="form.answer"
            type="textarea"
            :rows="5"
            maxlength="2000"
            show-word-limit
            placeholder="命中时直接返回的标准答案，最多 2000 字"
          />
        </el-form-item>
        <el-form-item label="别名">
          <el-select
            v-model="form.aliases"
            multiple
            filterable
            allow-create
            default-first-option
            :multiple-limit="10"
            placeholder="输入别名后回车，最多 10 个"
            class="alias-select"
          />
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="form.status">
            <el-radio value="ACTIVE">启用</el-radio>
            <el-radio value="DISABLED">停用</el-radio>
          </el-radio-group>
        </el-form-item>
        <div class="date-row">
          <el-form-item label="生效开始">
            <el-date-picker
              v-model="form.effectiveFrom"
              type="date"
              value-format="YYYY-MM-DD"
              clearable
              placeholder="不限"
            />
          </el-form-item>
          <el-form-item label="生效结束">
            <el-date-picker
              v-model="form.effectiveTo"
              type="date"
              value-format="YYYY-MM-DD"
              clearable
              placeholder="不限"
            />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { faqApi } from '../../api'

const props = defineProps({
  series: { type: Object, required: true },
  role: { type: String, default: 'READER' }
})

const canMaintain = computed(() => ['EDITOR', 'ADMIN', 'OWNER'].includes(props.role))

const loading = ref(false)
const saving = ref(false)
const togglingId = ref(null)
const faqs = ref([])
const total = ref(0)
const filters = reactive({ page: 1, size: 10, keyword: '', status: '' })
const dialogVisible = ref(false)
const editing = ref(null)
const form = reactive({
  question: '',
  answer: '',
  status: 'ACTIVE',
  effectiveFrom: null,
  effectiveTo: null,
  aliases: []
})

function resetForm() {
  form.question = ''
  form.answer = ''
  form.status = 'ACTIVE'
  form.effectiveFrom = null
  form.effectiveTo = null
  form.aliases = []
}

function effectivityText(row) {
  if (!row.effectiveFrom && !row.effectiveTo) return '长期有效'
  return `${row.effectiveFrom || '不限'} ~ ${row.effectiveTo || '不限'}`
}

async function loadFaqs() {
  loading.value = true
  try {
    const result = await faqApi.list(props.series.id, {
      page: filters.page,
      size: filters.size,
      keyword: filters.keyword.trim() || undefined,
      status: filters.status || undefined
    })
    faqs.value = result.items
    total.value = result.total
  } finally {
    loading.value = false
  }
}

function applyFilters() {
  filters.page = 1
  loadFaqs()
}

function openCreate() {
  editing.value = null
  resetForm()
  dialogVisible.value = true
}

function openEdit(row) {
  editing.value = row
  form.question = row.question
  form.answer = row.answer
  form.status = row.status || 'ACTIVE'
  form.effectiveFrom = row.effectiveFrom || null
  form.effectiveTo = row.effectiveTo || null
  form.aliases = [...(row.aliases || [])]
  dialogVisible.value = true
}

function validateForm(question, answer, aliases) {
  if (!question) return '请输入问题'
  if (question.length > 500) return '问题长度需在 1 到 500 个字符之间'
  if (!answer) return '请输入标准答案'
  if (answer.length > 2000) return '答案长度需在 1 到 2000 个字符之间'
  if (aliases.length > 10) return '别名不能超过 10 个'
  if (aliases.some((alias) => !alias || alias.length > 500)) {
    return '别名长度需在 1 到 500 个字符之间'
  }
  if (form.effectiveFrom && form.effectiveTo && form.effectiveFrom > form.effectiveTo) {
    return '生效开始日期不能晚于结束日期'
  }
  return ''
}

function normalizeAliases() {
  const aliases = []
  for (const raw of form.aliases || []) {
    const alias = String(raw || '').trim()
    if (alias && !aliases.includes(alias)) aliases.push(alias)
  }
  return aliases
}

async function handleWriteError(error, fallback) {
  const currentRevision = error?.data?.currentRevision
  if (error?.status === 409 && currentRevision != null) {
    ElMessage.warning(`FAQ 已被其他用户修改（当前版本 v${currentRevision}），列表已刷新`)
    dialogVisible.value = false
    await loadFaqs()
    return
  }
  ElMessage.error(error?.message || fallback)
}

async function submit() {
  const question = form.question.trim()
  const answer = form.answer.trim()
  const aliases = normalizeAliases()
  const invalid = validateForm(question, answer, aliases)
  if (invalid) {
    ElMessage.warning(invalid)
    return
  }
  const payload = {
    question,
    answer,
    status: form.status,
    effectiveFrom: form.effectiveFrom || null,
    effectiveTo: form.effectiveTo || null,
    aliases
  }
  saving.value = true
  try {
    if (editing.value) {
      await faqApi.update(props.series.id, editing.value.id, editing.value.revision, payload, {
        silent: true
      })
      ElMessage.success('FAQ 已更新')
    } else {
      await faqApi.create(props.series.id, payload, { silent: true })
      ElMessage.success('FAQ 已创建')
    }
    dialogVisible.value = false
    await loadFaqs()
  } catch (error) {
    await handleWriteError(error, editing.value ? '更新 FAQ 失败' : '创建 FAQ 失败')
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row) {
  const nextStatus = row.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  togglingId.value = row.id
  try {
    await faqApi.update(
      props.series.id,
      row.id,
      row.revision,
      {
        question: row.question,
        answer: row.answer,
        status: nextStatus,
        effectiveFrom: row.effectiveFrom || null,
        effectiveTo: row.effectiveTo || null,
        aliases: row.aliases || []
      },
      { silent: true }
    )
    ElMessage.success(nextStatus === 'ACTIVE' ? 'FAQ 已启用' : 'FAQ 已停用')
    await loadFaqs()
  } catch (error) {
    await handleWriteError(error, '更新 FAQ 状态失败')
  } finally {
    togglingId.value = null
  }
}

async function removeFaq(row) {
  try {
    await ElMessageBox.confirm(`确认删除 FAQ「${row.question}」？删除后不再参与标准答案直出。`, '删除 FAQ', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning'
    })
  } catch (error) {
    return
  }
  try {
    await faqApi.remove(props.series.id, row.id, row.revision, { silent: true })
    ElMessage.success('FAQ 已删除')
    if (faqs.value.length === 1 && filters.page > 1) {
      filters.page -= 1
    }
    await loadFaqs()
  } catch (error) {
    const currentRevision = error?.data?.currentRevision
    if (error?.status === 409 && currentRevision != null) {
      ElMessage.warning(`FAQ 已被其他用户修改（当前版本 v${currentRevision}），列表已刷新`)
      await loadFaqs()
      return
    }
    ElMessage.error(error?.message || '删除 FAQ 失败')
  }
}

watch(() => props.series.id, () => {
  filters.page = 1
  loadFaqs()
})
onMounted(loadFaqs)
</script>

<style scoped>
.faq-tab {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.faq-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
}

.toolbar-actions {
  display: flex;
  gap: 8px;
}

.faq-filters {
  display: flex;
  gap: 8px;
  align-items: center;
}

.filter-keyword {
  width: 240px;
}

.filter-status {
  width: 130px;
}

.faq-table-wrap {
  min-height: 140px;
}

.faq-question {
  font-size: 13px;
  font-weight: 600;
  color: var(--kb-ink);
}

.faq-aliases {
  margin-top: 3px;
  font-size: 11px;
  color: var(--kb-muted);
}

.faq-answer {
  font-size: 12px;
  line-height: 1.6;
  color: var(--kb-ink-soft);
  white-space: pre-wrap;
  word-break: break-word;
}

.faq-effectivity {
  font-size: 12px;
  color: var(--kb-ink-soft);
}

.faq-pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.alias-select {
  width: 100%;
}

.date-row {
  display: flex;
  gap: 16px;
}

.date-row :deep(.el-form-item) {
  flex: 1;
}

.date-row :deep(.el-date-editor) {
  width: 100%;
}
</style>
