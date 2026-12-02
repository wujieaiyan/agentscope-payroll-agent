<script setup>
import { computed, onMounted, ref } from 'vue';
import { api } from '../../api/http';
import { toast } from '../../stores/toast';

const loading = ref(false);
const detailLoading = ref(false);
const saving = ref(false);
const meta = ref({ enabled: false, rollout: 'off', instanceId: '', tunableKeys: [], prompts: [] });
const selectedKey = ref('');
const filter = ref('');
const detail = ref(null);
const versions = ref([]);
const editing = ref(false);
const body = ref('');
const changeNote = ref('');
const showBaseline = ref(false);
const expandedVersion = ref(0);

const items = computed(() => {
  const keyword = filter.value.trim().toLowerCase();
  const rows = meta.value.prompts || [];
  if (!keyword) return rows;
  return rows.filter(
    (row) => row.key.toLowerCase().includes(keyword) || (row.baselinePath || '').toLowerCase().includes(keyword)
  );
});

const writable = computed(() => Boolean(meta.value.enabled && detail.value && detail.value.tunable));
const hasOverride = computed(() => Boolean(detail.value && detail.value.currentVersionNo));
const rolloutLabel = computed(() => {
  if (!meta.value.enabled) return '未启用';
  return meta.value.rollout || 'off';
});

function formatTime(value) {
  if (!value) return '—';
  return String(value).replace('T', ' ').slice(0, 16);
}

function stateBadges(row) {
  const overridden = row.overridden ?? Boolean(row.currentVersionNo);
  const badges = [];
  if (!row.tunable) badges.push({ text: '不可覆盖', cls: 'orange' });
  if (overridden) badges.push({ text: '已覆盖', cls: 'blue' });
  if (row.effective) badges.push({ text: '本实例生效', cls: 'green' });
  if (row.drifted) badges.push({ text: '基线已漂移', cls: 'red' });
  return badges;
}

async function load() {
  loading.value = true;
  try {
    meta.value = (await api('/api/prompts')) || meta.value;
    const rows = meta.value.prompts || [];
    if (!rows.some((row) => row.key === selectedKey.value)) {
      const preferred = rows.find((row) => row.tunable) || rows[0];
      selectedKey.value = preferred ? preferred.key : '';
    }
    if (selectedKey.value) {
      await loadDetail();
    }
  } catch (error) {
    toast(error.message, 'error');
  } finally {
    loading.value = false;
  }
}

async function loadDetail() {
  if (!selectedKey.value) return;
  detailLoading.value = true;
  try {
    const key = encodeURIComponent(selectedKey.value);
    detail.value = await api(`/api/prompts/${key}`);
    versions.value = ((await api(`/api/prompts/${key}/versions`)) || {}).versions || [];
    expandedVersion.value = 0;
  } catch (error) {
    detail.value = null;
    versions.value = [];
    toast(error.message, 'error');
  } finally {
    detailLoading.value = false;
  }
}

function select(row) {
  if (row.key === selectedKey.value) return;
  selectedKey.value = row.key;
  editing.value = false;
  showBaseline.value = false;
  loadDetail();
}

function startEdit() {
  editing.value = true;
  body.value = detail.value.body || detail.value.baseline;
  changeNote.value = '';
  showBaseline.value = false;
}

function cancelEdit() {
  editing.value = false;
  body.value = '';
  changeNote.value = '';
}

function onConflictOrError(error) {
  const conflict = error.status === 409;
  toast(conflict ? '配置已被他人修改，已刷新为最新版本' : error.message, 'error');
  if (conflict) {
    editing.value = false;
    load();
  }
}

async function save() {
  if (saving.value || !detail.value) return;
  if (!body.value.trim()) {
    toast('提示词正文不能为空', 'error');
    return;
  }
  saving.value = true;
  try {
    await api(
      `/api/prompts/${encodeURIComponent(detail.value.key)}?revision=${detail.value.revision}`,
      { method: 'PUT', body: { body: body.value, changeNote: changeNote.value } }
    );
    editing.value = false;
    toast('新版本已保存', 'success');
    await load();
  } catch (error) {
    onConflictOrError(error);
  } finally {
    saving.value = false;
  }
}

async function restoreBaseline() {
  if (!detail.value || !hasOverride.value) return;
  if (!window.confirm(`清除「${detail.value.key}」的全部覆盖，恢复为 classpath 基线？`)) return;
  try {
    await api(
      `/api/prompts/${encodeURIComponent(detail.value.key)}?revision=${detail.value.revision}`,
      { method: 'DELETE' }
    );
    editing.value = false;
    toast('已清除覆盖，恢复基线', 'success');
    await load();
  } catch (error) {
    onConflictOrError(error);
  }
}

async function rollback(version) {
  if (!detail.value) return;
  if (!window.confirm(`将「${detail.value.key}」回滚到 v${version.versionNo}？当前覆盖正文会被替换。`)) return;
  try {
    await api(
      `/api/prompts/${encodeURIComponent(detail.value.key)}/rollback?versionNo=${version.versionNo}&revision=${detail.value.revision}`,
      { method: 'POST' }
    );
    toast(`已回滚到 v${version.versionNo}`, 'success');
    await load();
  } catch (error) {
    onConflictOrError(error);
  }
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h2>提示词</h2>
        <p>覆盖正文按版本保存，可回滚到历史版本；正文必须保留基线的安全锚点段落。</p>
      </div>
      <div class="toolbar">
        <span class="badge" :class="meta.enabled ? 'green' : 'orange'">
          {{ meta.enabled ? '覆盖已启用' : '覆盖未启用（纯基线）' }}
        </span>
        <span class="badge blue">灰度：{{ rolloutLabel }}</span>
        <span v-if="meta.instanceId" class="badge">实例：{{ meta.instanceId }}</span>
      </div>
    </div>

    <div v-if="!meta.enabled" class="card notice">
      <strong>提示词覆盖当前关闭。</strong>
      <p class="hint">
        运行时全部使用 classpath 基线。设置 <span class="mono">payroll.prompt.override.enabled=true</span>
        并在 <span class="mono">tunable-keys</span> 中列出可改键后，本页才允许保存与回滚。
      </p>
    </div>
    <div v-else-if="!meta.tunableKeys.length" class="card notice">
      <strong>白名单为空。</strong>
      <p class="hint">当前没有可覆盖的提示词，请在 <span class="mono">payroll.prompt.override.tunable-keys</span> 中配置。</p>
    </div>

    <div class="prompt-layout">
      <aside class="prompt-list card">
        <div class="list-head">
          <strong>目录</strong>
          <span class="badge">{{ items.length }}</span>
        </div>
        <input v-model="filter" class="list-filter" placeholder="搜索 key 或路径" />
        <button
          v-for="row in items"
          :key="row.key"
          type="button"
          class="prompt-item"
          :class="{ active: row.key === selectedKey }"
          @click="select(row)"
        >
          <span class="prompt-key mono">{{ row.key }}</span>
          <span class="prompt-badges">
            <span v-for="badge in stateBadges(row)" :key="badge.text" class="badge" :class="badge.cls">
              {{ badge.text }}
            </span>
          </span>
          <span class="prompt-meta">
            <template v-if="row.overridden">v{{ row.currentVersionNo }} · {{ formatTime(row.updatedAt) }}</template>
            <template v-else>使用基线</template>
          </span>
        </button>
        <p v-if="!items.length" class="empty">{{ loading ? '加载中…' : '没有匹配的提示词' }}</p>
      </aside>

      <section class="prompt-detail">
        <div v-if="!detail" class="card">
          <p class="empty">{{ detailLoading ? '加载中…' : '请选择左侧提示词' }}</p>
        </div>
        <template v-else>
          <div class="card">
            <div class="card-title">
              <h3 class="mono">{{ detail.key }}</h3>
              <div class="toolbar">
                <span v-for="badge in stateBadges(detail)" :key="badge.text" class="badge" :class="badge.cls">
                  {{ badge.text }}
                </span>
                <button class="subtle sm" @click="showBaseline = !showBaseline">
                  {{ showBaseline ? '隐藏基线' : '查看基线' }}
                </button>
              </div>
            </div>
            <div class="detail-meta">
              <span>基线文件：<span class="mono">{{ detail.baselinePath }}</span></span>
              <span>当前版本：{{ hasOverride ? `v${detail.currentVersionNo}` : '基线' }}</span>
              <span>revision：{{ detail.revision }}</span>
              <span v-if="detail.updatedBy">更新人：{{ detail.updatedBy }} · {{ formatTime(detail.updatedAt) }}</span>
            </div>
            <p v-if="detail.drifted" class="error-text">
              基线正文随代码发版已变化，当前覆盖创建时记录的哈希与现状不一致；建议复核正文后重新保存或清除覆盖。
            </p>
            <p v-if="detail.anchors && detail.anchors.length" class="hint">
              必须保留的安全锚点：{{ detail.anchors.join('、') }}
            </p>

            <pre v-if="showBaseline" class="prompt-baseline">{{ detail.baseline }}</pre>

            <template v-if="editing">
              <label class="field">
                覆盖正文（Markdown 纯文本）
                <textarea v-model="body" rows="24" class="prompt-body"></textarea>
              </label>
              <label class="field">
                变更说明（可选，≤200 字）
                <input v-model="changeNote" maxlength="200" placeholder="例如：收紧金额口径，补充脱敏要求" />
              </label>
              <div class="toolbar">
                <span class="spacer"></span>
                <button class="ghost" :disabled="saving" @click="cancelEdit">取消</button>
                <button class="primary" :disabled="saving" @click="save">
                  {{ saving ? '保存中…' : '保存为新版本' }}
                </button>
              </div>
            </template>
            <template v-else>
              <div class="current-body">
                <div class="current-title">
                  <strong>当前生效正文</strong>
                  <button v-if="writable" class="subtle sm" @click="startEdit">编辑</button>
                </div>
                <pre class="prompt-body readonly">{{ detail.body || detail.baseline }}</pre>
                <p v-if="!detail.body" class="hint">尚无覆盖，展示的是 classpath 基线（只读）。</p>
                <p v-else-if="!detail.effective" class="hint">
                  覆盖已保存，但本实例按灰度规则（{{ rolloutLabel }}）暂时不加载它，实际仍使用基线。
                </p>
              </div>
              <div v-if="writable" class="toolbar">
                <span class="spacer"></span>
                <button v-if="hasOverride" class="ghost" @click="restoreBaseline">清除覆盖（恢复基线）</button>
              </div>
              <p v-else class="hint">
                该提示词不在可覆盖白名单，或覆盖总开关未启用，正文只读。
              </p>
            </template>
          </div>

          <div class="card">
            <div class="card-title">
              <h3>版本历史</h3>
              <span class="badge">{{ versions.length }}</span>
            </div>
            <div class="table-wrap">
              <table class="table">
                <thead>
                  <tr>
                    <th>版本</th>
                    <th>变更说明</th>
                    <th>长度</th>
                    <th>创建人</th>
                    <th>时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <template v-for="version in versions" :key="version.versionNo">
                    <tr>
                      <td>
                        <strong class="mono">v{{ version.versionNo }}</strong>
                        <span v-if="version.current" class="badge green">当前</span>
                      </td>
                      <td>{{ version.changeNote || '—' }}</td>
                      <td class="mono">{{ version.contentLength }}</td>
                      <td>{{ version.createdBy || '—' }}</td>
                      <td>{{ formatTime(version.createdAt) }}</td>
                      <td>
                        <div class="cell-actions">
                          <button class="subtle sm" @click="expandedVersion = expandedVersion === version.versionNo ? 0 : version.versionNo">
                            {{ expandedVersion === version.versionNo ? '收起' : '查看' }}
                          </button>
                          <button
                            v-if="!version.current"
                            class="subtle sm"
                            :disabled="!writable"
                            @click="rollback(version)"
                          >
                            回滚到此版本
                          </button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="expandedVersion === version.versionNo">
                      <td colspan="6">
                        <pre class="prompt-body readonly">{{ version.body }}</pre>
                      </td>
                    </tr>
                  </template>
                  <tr v-if="!versions.length">
                    <td colspan="6" class="empty">尚未保存过覆盖版本</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </template>
      </section>
    </div>
  </div>
</template>

<style scoped>
.notice p { margin: 6px 0 0; }
.prompt-layout {
  display: grid;
  grid-template-columns: minmax(240px, 300px) 1fr;
  gap: 16px;
  align-items: start;
}
.prompt-list { padding: 12px; display: flex; flex-direction: column; gap: 6px; }
.list-head { display: flex; align-items: center; justify-content: space-between; }
.list-filter { width: 100%; margin: 4px 0 2px; }
.prompt-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  padding: 8px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  text-align: left;
  cursor: pointer;
}
.prompt-item:hover { background: var(--surface-hover, rgba(45, 140, 240, 0.06)); }
.prompt-item.active { border-color: var(--primary); background: rgba(45, 140, 240, 0.08); }
.prompt-key { font-size: 13px; font-weight: 600; }
.prompt-badges { display: flex; flex-wrap: wrap; gap: 4px; }
.prompt-meta { font-size: 12px; color: var(--muted, #7a869a); }
.prompt-detail { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 18px;
  font-size: 12px;
  color: var(--muted, #7a869a);
  margin-bottom: 10px;
}
.current-title { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.prompt-body {
  width: 100%;
  font-family: var(--mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--surface-muted, #f6f8fa);
  border: 1px solid var(--border, #e3e8ef);
  border-radius: 8px;
  padding: 10px 12px;
}
.prompt-body.readonly { max-height: 360px; overflow: auto; margin: 0; }
.prompt-baseline {
  max-height: 260px;
  overflow: auto;
  font-family: var(--mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
  border: 1px dashed var(--border, #e3e8ef);
  border-radius: 8px;
  padding: 10px 12px;
  margin: 8px 0;
}
@media (max-width: 960px) {
  .prompt-layout { grid-template-columns: 1fr; }
}
</style>
