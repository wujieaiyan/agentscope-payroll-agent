<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { api, ApiError } from '../../../../api/http';
import { useModalFocus } from '../../../../composables/useModalFocus';
import { toast } from '../../../../stores/toast';
import { auth, can } from '../../../../stores/auth';
import { formatTimestamp } from '../../../../utils/format';
import ConfirmDialog from '../../../../components/ui/ConfirmDialog.vue';
import EmptyState from '../../../../components/ui/EmptyState.vue';
import PanelCard from '../../../../components/ui/PanelCard.vue';
import { displayUser, formatRelative } from '../rules';

const props = defineProps({
  skillId: { type: String, required: true },
  source: { type: String, default: '' },
  users: { type: Object, default: () => ({}) },
  currentVersionNo: { type: Number, default: 0 },
  currentDescription: { type: String, default: '' },
  currentExecutionEnabled: { type: Boolean, default: false },
});
const emit = defineEmits(['changed']);

const requests = ref([]);
const loading = ref(false);
const error = ref('');
const busy = ref(false);
const approveTarget = ref(null);
const rejectTarget = ref(null);
const rejectNote = ref('');
const rejectPanel = ref(null);
const viewTarget = ref(null);
const viewPanel = ref(null);
const viewLoading = ref(false);
const viewError = ref('');
const viewBodies = ref({ current: '', target: '' });

const isDb = computed(() => props.source === 'db');
const canApprove = computed(() => can('skill:approve'));
const myName = computed(() => String(auth.user?.username || ''));

useModalFocus(viewPanel, {
  active: () => Boolean(viewTarget.value),
  onEscape: closeView,
  enabled: () => !approveTarget.value && !rejectTarget.value,
});
useModalFocus(rejectPanel, {
  active: () => Boolean(rejectTarget.value),
  onEscape: () => {
    if (!busy.value) closeReject();
  },
  enabled: () => true,
});

async function load() {
  if (!isDb.value) return;
  loading.value = true;
  error.value = '';
  try {
    const payload = await api('/api/admin/skills/publish-requests');
    requests.value = (payload?.requests || []).filter(
      (item) => String(item.skillId) === props.skillId
    );
  } catch (caught) {
    error.value = caught.message;
  } finally {
    loading.value = false;
  }
}

function isMine(request) {
  return Boolean(myName.value) && request.submittedBy === myName.value;
}

function metadataDiff(request) {
  const parts = [];
  if (request.targetDescription !== props.currentDescription) {
    parts.push('描述已修改');
  }
  if (Boolean(request.targetExecutionEnabled) !== props.currentExecutionEnabled) {
    parts.push(request.targetExecutionEnabled ? '开启脚本执行' : '关闭脚本执行');
  }
  return parts;
}

async function openView(request) {
  viewTarget.value = request;
  viewError.value = '';
  viewBodies.value = { current: '', target: '' };
  viewLoading.value = true;
  try {
    const [current, target] = await Promise.all([
      api(
        `/api/admin/skills/${encodeURIComponent(props.skillId)}/versions/${request.currentVersionNo}`
      ),
      request.targetVersionNo === request.currentVersionNo
        ? null
        : api(
            `/api/admin/skills/${encodeURIComponent(props.skillId)}/versions/${request.targetVersionNo}`
          ),
    ]);
    if (viewTarget.value?.requestId !== request.requestId) return;
    viewBodies.value = {
      current: current?.content || '',
      target: target ? target?.content || '' : current?.content || '',
    };
  } catch (caught) {
    viewError.value = caught.message;
  } finally {
    viewLoading.value = false;
  }
}

function closeView() {
  viewTarget.value = null;
  viewError.value = '';
}

function askApprove(request) {
  if (!canApprove.value) return;
  approveTarget.value = request;
}

async function confirmApprove() {
  if (!approveTarget.value || busy.value) return;
  const request = approveTarget.value;
  busy.value = true;
  try {
    const revision = request.revision;
    const query = revision ? `?revision=${encodeURIComponent(revision)}` : '';
    await api(
      `/api/admin/skills/publish-requests/${request.requestId}/approve${query}`,
      { method: 'POST' }
    );
    toast(`已通过并发布 v${request.targetVersionNo}`, 'success');
    approveTarget.value = null;
    closeView();
    await load();
    emit('changed');
  } catch (caught) {
    if (caught instanceof ApiError && caught.status === 409) {
      toast('技能已被他人修改，已刷新，请重新复核', 'error');
      approveTarget.value = null;
      await load();
      emit('changed');
    } else {
      toast(caught.message, 'error');
    }
  } finally {
    busy.value = false;
  }
}

function askReject(request) {
  if (!canApprove.value) return;
  rejectTarget.value = request;
  rejectNote.value = '';
}

function closeReject() {
  rejectTarget.value = null;
  rejectNote.value = '';
}

async function confirmReject() {
  if (!rejectTarget.value || busy.value) return;
  const note = rejectNote.value.trim();
  if (!note) {
    toast('驳回必须填写原因', 'error');
    return;
  }
  busy.value = true;
  try {
    await api(`/api/admin/skills/publish-requests/${rejectTarget.value.requestId}/reject`, {
      method: 'POST',
      body: { note },
    });
    toast('已驳回该发布请求', 'success');
    closeReject();
    closeView();
    await load();
    emit('changed');
  } catch (caught) {
    toast(caught.message, 'error');
  } finally {
    busy.value = false;
  }
}

async function withdraw(request) {
  if (busy.value) return;
  busy.value = true;
  try {
    await api(`/api/admin/skills/publish-requests/${request.requestId}`, { method: 'DELETE' });
    toast('已撤回发布请求', 'success');
    closeView();
    await load();
    emit('changed');
  } catch (caught) {
    toast(caught.message, 'error');
  } finally {
    busy.value = false;
  }
}

function authorName(username) {
  return displayUser(username, props.users) || '未知操作者';
}

watch(
  () => props.skillId,
  () => {
    requests.value = [];
    closeView();
    closeReject();
    load();
  }
);

onMounted(load);
</script>

<template>
  <PanelCard title="待审发布">
    <template #hint>
      <span class="hint">{{ isDb ? `${requests.length} 条待复核` : '当前来源不提供发布复核' }}</span>
    </template>
    <template #actions>
      <button class="ghost sm" type="button" :disabled="loading || !isDb" @click="load">
        刷新
      </button>
    </template>

    <template v-if="isDb">
      <div v-if="error" class="inline-banner" role="alert">
        <span>{{ error }}</span>
        <button class="subtle sm" @click="load">重试</button>
      </div>
      <p class="approval-tip">
        提交只暂存新版本，不移动线上指针；复核通过后才切换并递增 revision。提交人不能复核自己的请求。
      </p>
      <ul v-if="requests.length" class="approval-list">
        <li
          v-for="request in requests"
          :key="request.requestId"
          class="approval-row"
          :class="{ mine: isMine(request) }"
        >
          <span class="version-no mono">v{{ request.targetVersionNo }}</span>
          <div class="approval-main">
            <div class="approval-note">{{ request.changeNote || '未填写变更说明' }}</div>
            <div class="approval-meta">
              {{ authorName(request.submittedBy) }} · {{ formatRelative(request.submittedAt) }} ·
              当前 v{{ request.currentVersionNo }}
              <span v-for="line in metadataDiff(request)" :key="line" class="approval-flag">
                · {{ line }}
              </span>
            </div>
          </div>
          <span v-if="isMine(request)" class="tag">我提交的</span>
          <div class="approval-actions">
            <button class="ghost sm" type="button" @click="openView(request)">查看差异</button>
            <button
              v-if="canApprove"
              class="primary sm"
              type="button"
              :disabled="busy || isMine(request)"
              :title="isMine(request) ? '不能复核自己提交的请求' : ''"
              @click="askApprove(request)"
            >
              通过
            </button>
            <button
              v-if="canApprove"
              class="ghost sm danger"
              type="button"
              :disabled="busy || isMine(request)"
              :title="isMine(request) ? '不能复核自己提交的请求' : ''"
              @click="askReject(request)"
            >
              驳回
            </button>
            <button
              v-if="isMine(request)"
              class="ghost sm"
              type="button"
              :disabled="busy"
              @click="withdraw(request)"
            >
              撤回
            </button>
          </div>
        </li>
      </ul>
      <div v-else-if="loading" class="muted approval-loading">加载中…</div>
      <EmptyState
        v-else
        title="没有待审的发布请求"
        description="开启发布复核后，管理台保存正文会先暂存为待审版本。"
      />
    </template>
    <EmptyState
      v-else
      title="当前来源不提供发布复核"
      description="Nacos 与内置来源没有版本行，发布复核只对 db 源技能生效。"
    />
  </PanelCard>

  <Teleport to="body">
    <div v-if="viewTarget" class="modal-mask" @click.self="closeView">
      <div
        ref="viewPanel"
        class="modal approval-modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="approval-modal-title"
        tabindex="-1"
      >
        <div class="modal-head">
          <h3 id="approval-modal-title">
            v{{ viewTarget.targetVersionNo }} 待审 · 当前 v{{ viewTarget.currentVersionNo }}
          </h3>
          <button class="subtle sm" type="button" @click="closeView">关闭</button>
        </div>
        <div class="modal-body">
          <p class="approval-modal-meta">
            {{ viewTarget.changeNote || '未填写变更说明' }} · {{ authorName(viewTarget.submittedBy) }} ·
            {{ formatTimestamp(viewTarget.submittedAt) }}
            <span v-for="line in metadataDiff(viewTarget)" :key="line" class="approval-flag">
              · {{ line }}
            </span>
          </p>
          <div v-if="viewLoading" class="muted">加载中…</div>
          <div v-else-if="viewError" class="inline-banner" role="alert">
            <span>{{ viewError }}</span>
            <button class="subtle sm" @click="openView(viewTarget)">重试</button>
          </div>
          <div v-else class="diff-grid">
            <div class="diff-col">
              <h4>当前 v{{ viewTarget.currentVersionNo }}</h4>
              <pre class="trace-pre">{{ viewBodies.current || '（空）' }}</pre>
            </div>
            <div class="diff-col">
              <h4>待审 v{{ viewTarget.targetVersionNo }}</h4>
              <pre class="trace-pre">{{ viewBodies.target || '（空）' }}</pre>
            </div>
          </div>
        </div>
        <div class="modal-foot">
          <button class="ghost" type="button" @click="closeView">关闭</button>
          <template v-if="isMine(viewTarget)">
            <button class="ghost" type="button" :disabled="busy" @click="withdraw(viewTarget)">
              撤回请求
            </button>
          </template>
          <template v-else-if="canApprove">
            <button class="ghost danger" type="button" :disabled="busy" @click="askReject(viewTarget)">
              驳回
            </button>
            <button class="primary" type="button" :disabled="busy" @click="askApprove(viewTarget)">
              通过并发布
            </button>
          </template>
        </div>
      </div>
    </div>
  </Teleport>

  <Teleport to="body">
    <div v-if="rejectTarget" class="modal-mask" @click.self="closeReject">
      <div
        ref="rejectPanel"
        class="modal reject-modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="reject-modal-title"
        tabindex="-1"
      >
        <div class="modal-head">
          <h3 id="reject-modal-title">驳回 v{{ rejectTarget.targetVersionNo }}</h3>
          <button class="subtle sm" type="button" @click="closeReject">关闭</button>
        </div>
        <div class="modal-body">
          <label class="reject-label" for="reject-note">驳回原因（必填）</label>
          <textarea
            id="reject-note"
            v-model="rejectNote"
            class="reject-input"
            rows="3"
            maxlength="500"
            placeholder="说明不通过的原因，提交人据此修改后再提交"
          ></textarea>
        </div>
        <div class="modal-foot">
          <button class="ghost" type="button" :disabled="busy" @click="closeReject">取消</button>
          <button
            class="primary danger"
            type="button"
            :disabled="busy || !rejectNote.trim()"
            @click="confirmReject"
          >
            确认驳回
          </button>
        </div>
      </div>
    </div>
  </Teleport>

  <ConfirmDialog
    :open="Boolean(approveTarget)"
    :title="approveTarget ? `通过并发布 v${approveTarget.targetVersionNo}` : '通过发布'"
    :confirm-text="approveTarget ? `发布 v${approveTarget.targetVersionNo}` : '通过'"
    :busy="busy"
    @update:open="approveTarget = null"
    @confirm="confirmApprove"
  >
    <p>
      通过后会把线上指针切到 v{{ approveTarget?.targetVersionNo }}，并递增 revision，
      运行期实例随即重新加载该技能。
    </p>
    <p>该操作即时生效，不可撤销。</p>
  </ConfirmDialog>
</template>

<style scoped>
.approval-tip {
  margin: 0 0 10px;
  font-size: 12px;
  color: var(--muted);
}
.approval-list {
  list-style: none;
  margin: 0;
  padding: 0;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
}
.approval-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--surface);
}
.approval-row:last-child {
  border-bottom: 0;
}
.approval-row.mine {
  background: var(--surface-2);
}
.version-no {
  flex: none;
  width: 44px;
  color: var(--text-soft);
  font-size: 12.5px;
}
.approval-main {
  flex: 1;
  min-width: 0;
}
.approval-note {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}
.approval-meta {
  margin-top: 2px;
  font-size: 11.5px;
  color: var(--muted);
}
.approval-flag {
  color: var(--primary);
}
.approval-actions {
  display: inline-flex;
  gap: 6px;
  flex: none;
}
.approval-loading {
  padding: 16px;
  font-size: 12.5px;
}
.approval-modal {
  width: min(1040px, 96vw);
}
.approval-modal-meta {
  margin: 0 0 10px;
  font-size: 12px;
  color: var(--muted);
}
.diff-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.diff-col h4 {
  margin: 0 0 6px;
  font-size: 12.5px;
  color: var(--text-soft);
}
.diff-col pre {
  margin: 0;
  max-height: 60vh;
  overflow: auto;
}
.reject-modal {
  width: min(560px, 96vw);
}
.reject-label {
  display: block;
  margin-bottom: 6px;
  font-size: 12.5px;
  color: var(--text-soft);
}
.reject-input {
  width: 100%;
  resize: vertical;
}
.inline-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
  padding: 10px 12px;
  border: 1px solid #f3d3d3;
  border-radius: 8px;
  background: var(--st-bad-soft, #fdecec);
  color: var(--st-bad, #c92a2a);
  font-size: 12.5px;
}
@media (max-width: 720px) {
  .diff-grid {
    grid-template-columns: 1fr;
  }
}
</style>
