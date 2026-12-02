<script setup>
import { computed, onMounted, reactive, ref } from 'vue';
import { api } from '../../api/http';
import { auth } from '../../stores/auth';
import { toast } from '../../stores/toast';

const rows = ref([]);
const revision = ref('');
const settingsRevision = ref('');
const meta = ref({ writable: false, location: '-', tools: [], ownerGuard: 'off', viewerAdmin: false });
const mcpServers = ref([]);
const mcpScope = ref('global');
const skillOptions = ref([]);
const skillKeyword = ref('');
const SKILL_CHIP_LIMIT = 60;
const modelOptions = ref([]);
const modelMeta = ref({ secretKeyAvailable: false, envCodingLocked: false });
const active = ref({ agentId: '', name: '', configured: '', available: true });
const actionConfirm = ref({ enabled: false, source: 'ENV' });
const stats = ref({ window_days: 0, record_count: 0, feedback_count: 0, agents: [] });
const keyword = ref('');
const statusFilter = ref('');
const visibilityFilter = ref('');
const loading = ref(false);
const showForm = ref(false);
const editing = ref(false);
const formReadOnly = ref(false);
const saving = ref(false);
const form = reactive(blank());

const filtered = computed(() => {
  const needle = keyword.value.trim().toLowerCase();
  return rows.value.filter((row) => {
    if (statusFilter.value && row.status !== statusFilter.value) return false;
    if (visibilityFilter.value && row.visibility !== visibilityFilter.value) return false;
    if (!needle) return true;
    return [row.id, row.name, row.description, ...(row.tags || [])]
      .filter(Boolean)
      .some((value) => String(value).toLowerCase().includes(needle));
  });
});

function blank() {
  return {
    id: '',
    name: '',
    avatar: '',
    description: '',
    tagsText: '',
    skillIds: [],
    tools: [],
    mcpServers: [],
    visibility: 'PUBLIC',
    status: 'ONLINE',
    inheritModel: true,
    modelConnectionId: '',
    modelName: '',
    modelNumCtx: '',
    modelNumPredict: '',
    modelTemperature: '',
    modelTimeoutSeconds: '',
  };
}

// 技能规模化后不再一次渲染全部条目：已选技能置顶，其余按关键字过滤后限量展示。
const visibleSkillOptions = computed(() => {
  const needle = skillKeyword.value.trim().toLowerCase();
  const selected = new Set(form.skillIds || []);
  const matched = skillOptions.value.filter((skill) => {
    if (!needle) return true;
    return [skill.id, skill.description]
      .filter(Boolean)
      .some((value) => String(value).toLowerCase().includes(needle));
  });
  const pinned = matched.filter((skill) => selected.has(skill.id));
  const rest = matched.filter((skill) => !selected.has(skill.id));
  return [...pinned, ...rest].slice(0, SKILL_CHIP_LIMIT);
});

const hiddenSkillCount = computed(() => {
  const shown = new Set(visibleSkillOptions.value.map((skill) => skill.id));
  return skillOptions.value.filter((skill) => !shown.has(skill.id)).length;
});

async function load() {
  loading.value = true;
  try {
    const [agents, metaValue, skills, activeValue, statsValue, confirmValue, models, mcp] =
      await Promise.all([
        api('/api/admin/agents'),
        api('/api/admin/agents/meta'),
        api('/api/admin/agents/skills'),
        api('/api/admin/agents/active'),
        api('/api/admin/agent-stats'),
        api('/api/admin/agents/action-confirm').catch(() => null),
        api('/api/admin/model-connections').catch(() => null),
        api('/api/admin/agents/mcp-servers').catch(() => null),
      ]);
    rows.value = (agents && agents.agents) || [];
    revision.value = (agents && agents.revision) || (metaValue && metaValue.revision) || '';
    settingsRevision.value =
      (agents && agents.settingsRevision) ||
      (metaValue && metaValue.settingsRevision) ||
      '';
    meta.value = metaValue || meta.value;
    skillOptions.value = skills || [];
    if (mcp) {
      mcpServers.value = mcp.servers || [];
      mcpScope.value = mcp.scope === 'declared' ? 'declared' : 'global';
    }
    active.value = activeValue || active.value;
    stats.value = statsValue || stats.value;
    if (confirmValue) actionConfirm.value = confirmValue;
    if (models) {
      modelOptions.value = (models.connections || []).filter((item) => item.enabled);
      modelMeta.value = {
        secretKeyAvailable: Boolean(models.secretKeyAvailable),
        envCodingLocked: Boolean(models.envCodingLocked),
      };
    }
  } catch (error) {
    toast(error.message, 'error');
  } finally {
    loading.value = false;
  }
}

function createAgent() {
  editing.value = false;
  formReadOnly.value = false;
  skillKeyword.value = '';
  Object.assign(form, blank());
  showForm.value = true;
}

// 与后端 AgentOwnerGuard 对齐：仅 enforce 模式下非属主的私有智能体只读，管理员由后端出具。
function canWrite(row) {
  if (!row || meta.value.ownerGuard !== 'enforce') return true;
  if (row.visibility !== 'PRIVATE') return true;
  if (meta.value.viewerAdmin) return true;
  return Boolean(auth.user && row.createdBy === auth.user.username);
}

function editAgent(row) {
  const model = row.model || {};
  editing.value = true;
  formReadOnly.value = !canWrite(row);
  skillKeyword.value = '';
  Object.assign(form, {
    ...blank(),
    ...row,
    tagsText: (row.tags || []).join(', '),
    skillIds: [...(row.skill_ids || row.skillIds || [])],
    tools: [...(row.tools || [])],
    mcpServers: [...(row.mcp_servers || row.mcpServers || [])],
    inheritModel: !model.connectionId,
    modelConnectionId: model.connectionId || '',
    modelName: model.model || '',
    modelNumCtx: model.numCtx ?? '',
    modelNumPredict: model.numPredict ?? '',
    modelTemperature: model.temperature ?? '',
    modelTimeoutSeconds: model.timeoutSeconds ?? '',
  });
  showForm.value = true;
}

function modelSummary(row) {
  const model = row.model || {};
  if (!model.connectionId) return '继承控制面默认';
  const hit = modelOptions.value.find((item) => item.id === model.connectionId);
  const name = hit ? hit.name : model.connectionId;
  return model.model ? `${name} · ${model.model}` : name;
}

function toggleSkill(id) {
  const index = form.skillIds.indexOf(id);
  if (index >= 0) form.skillIds.splice(index, 1);
  else form.skillIds.push(id);
}

const toolOptions = computed(() => meta.value.tools || []);
const mcpDeclaredMode = computed(() => mcpScope.value === 'declared');

const publishBlocked = computed(
  () => form.status === 'ONLINE' && form.skillIds.length === 0
);

function toggleTool(name) {
  const index = form.tools.indexOf(name);
  if (index >= 0) form.tools.splice(index, 1);
  else form.tools.push(name);
}

function toggleMcp(name) {
  const index = form.mcpServers.indexOf(name);
  if (index >= 0) form.mcpServers.splice(index, 1);
  else form.mcpServers.push(name);
}

function toolCount(row) {
  return (row.tools || []).length;
}

function withRevision(path, value) {
  if (!value) return path;
  const joiner = path.includes('?') ? '&' : '?';
  return `${path}${joiner}revision=${encodeURIComponent(value)}`;
}

async function handleWriteError(error) {
  if (error.status === 409) {
    toast('配置已被他人修改，已同步最新数据，请确认后重新提交', 'error');
    await load();
    return;
  }
  toast(error.message, 'error');
}

async function save() {
  if (saving.value || formReadOnly.value) return;
  if (publishBlocked.value) {
    toast('上线智能体必须绑定至少一个技能', 'error');
    return;
  }
  saving.value = true;
  try {
    const body = {
      id: form.id.trim(),
      name: form.name.trim(),
      avatar: form.avatar.trim(),
      description: form.description.trim(),
      tags: form.tagsText
        .split(/[,，]/)
        .map((item) => item.trim())
        .filter(Boolean),
      skillIds: form.skillIds,
      tools: form.tools,
      mcpServers: form.mcpServers,
      visibility: form.visibility,
      status: form.status,
      model: form.inheritModel
        ? null
        : {
            connectionId: form.modelConnectionId,
            model: form.modelName.trim(),
            numCtx: numberOrNull(form.modelNumCtx),
            numPredict: numberOrNull(form.modelNumPredict),
            temperature: numberOrNull(form.modelTemperature),
            timeoutSeconds: numberOrNull(form.modelTimeoutSeconds),
          },
    };
    if (editing.value) {
      // 表单始终携带完整 tools 状态，显式 clearTools 让「清空全部工具」真实生效。
      await api(
        withRevision(
          `/api/admin/agents/${encodeURIComponent(body.id)}?clearModel=${form.inheritModel}&clearTools=true`,
          revision.value
        ),
        { method: 'PUT', body }
      );
    } else {
      await api(withRevision('/api/admin/agents', revision.value), { method: 'POST', body });
    }
    toast('智能体已保存', 'success');
    showForm.value = false;
    await load();
  } catch (error) {
    await handleWriteError(error);
  } finally {
    saving.value = false;
  }
}

function numberOrNull(value) {
  const text = String(value ?? '').trim();
  if (!text) return null;
  const numeric = Number(text);
  return Number.isFinite(numeric) ? numeric : null;
}

async function remove(row) {
  if (!window.confirm(`删除智能体「${row.name}」？正在被流程引用时请先解除引用。`)) return;
  try {
    await api(withRevision(`/api/admin/agents/${encodeURIComponent(row.id)}`, revision.value), {
      method: 'DELETE',
    });
    toast('智能体已删除', 'success');
    await load();
  } catch (error) {
    await handleWriteError(error);
  }
}

const history = reactive({ open: false, agent: null, rows: [], loading: false });

async function openHistory(row) {
  history.open = true;
  history.agent = row;
  history.rows = [];
  history.loading = true;
  try {
    const data = await api(`/api/admin/agents/${encodeURIComponent(row.id)}/versions`);
    history.rows = Array.isArray(data) ? data : [];
  } catch (error) {
    toast(error.message, 'error');
  } finally {
    history.loading = false;
  }
}

function closeHistory() {
  history.open = false;
  history.agent = null;
  history.rows = [];
}

async function rollbackTo(version) {
  const agent = history.agent;
  if (!agent || version.current) return;
  if (
    !window.confirm(
      `把「${agent.name}」回滚到 v${version.versionNo}？会新增一条版本记录，历史不会删除。`
    )
  ) {
    return;
  }
  try {
    await api(
      withRevision(
        `/api/admin/agents/${encodeURIComponent(agent.id)}/rollback?versionNo=${version.versionNo}`,
        revision.value
      ),
      { method: 'POST' }
    );
    toast(`已回滚到 v${version.versionNo}`, 'success');
    closeHistory();
    await load();
  } catch (error) {
    await handleWriteError(error);
  }
}

function timeText(value) {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? String(value)
    : date.toLocaleString('zh-CN', { hour12: false });
}

async function activate(row) {
  if (!window.confirm(`将「${row.name}」设为全局核算智能体？会同时取消全局默认流程。`)) return;
  try {
    await api(
      withRevision(`/api/admin/agents/${encodeURIComponent(row.id)}/active`, settingsRevision.value),
      { method: 'PUT' }
    );
    toast('已设为全局智能体', 'success');
    await load();
  } catch (error) {
    await handleWriteError(error);
  }
}

async function clearActive() {
  try {
    await api(withRevision('/api/admin/agents/active', settingsRevision.value), {
      method: 'DELETE',
    });
    toast('已取消全局智能体，对话回到内置流水线', 'success');
    await load();
  } catch (error) {
    await handleWriteError(error);
  }
}

async function toggleActionConfirm() {
  if (!meta.value.writable) return;
  const next = !actionConfirm.value.enabled;
  try {
    const updated = await api(
      withRevision('/api/admin/agents/action-confirm', settingsRevision.value),
      { method: 'PUT', body: { enabled: next } }
    );
    actionConfirm.value = { ...actionConfirm.value, ...(updated || {}), enabled: next };
    await load();
    toast(next ? '写操作确认已开启' : '写操作确认已关闭', 'success');
  } catch (error) {
    await handleWriteError(error);
  }
}

function skillCount(row) {
  return (row.skill_ids || row.skillIds || []).length;
}

function visibilityLabel(value) {
  return { PUBLIC: '公开', PRIVATE: '私有' }[value] || value;
}

function statRows() {
  return stats.value.agents || [];
}

function numberText(value, digits) {
  const numeric = Number(value);
  return Number.isFinite(numeric) ? numeric.toFixed(digits) : '—';
}

function percentText(value) {
  const numeric = Number(value);
  return Number.isFinite(numeric) ? `${(numeric * 100).toFixed(1)}%` : '—';
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h2>智能体</h2>
        <p>
          专家智能体存于 {{ meta.location || 'Nacos' }}；全局智能体与全局流程互斥，动态路由会优先在在线智能体中挑选。
        </p>
      </div>
      <div class="toolbar">
        <span class="badge" :class="meta.writable ? 'green' : 'orange'">
          {{ meta.writable ? '可写' : '只读（Nacos 未启用）' }}
        </span>
        <input v-model="keyword" placeholder="搜索名称 / 描述 / 标签" style="width: 220px" />
        <select v-model="statusFilter" style="width: 120px">
          <option value="">全部状态</option>
          <option value="ONLINE">在线</option>
          <option value="OFFLINE">离线</option>
        </select>
        <select v-model="visibilityFilter" style="width: 120px">
          <option value="">全部可见性</option>
          <option value="PUBLIC">公开</option>
          <option value="PRIVATE">私有</option>
        </select>
        <button class="primary" :disabled="!meta.writable" @click="createAgent">新增智能体</button>
      </div>
    </div>

    <div class="card">
      <div class="card-title">
        <h3>全局核算智能体</h3>
        <small>当前：{{ active.name || '内置三段流水线' }}</small>
      </div>
      <div class="toolbar">
        <span class="badge" :class="active.available ? 'blue' : 'red'">
          {{ active.agentId || 'pipeline' }}
        </span>
        <span class="hint">配置值：{{ active.configured || '未配置' }}</span>
        <span v-if="!active.available" class="error-text">配置的智能体不可用，已阻断回退流水线</span>
        <span class="spacer"></span>
        <button class="ghost sm" :disabled="!active.configured" @click="clearActive">取消全局智能体</button>
      </div>
    </div>

    <div class="card">
      <div class="card-title">
        <h3>写操作确认</h3>
        <small>开启后所有写工具在对话中先生成确认卡片，点击确认才执行</small>
      </div>
      <div class="toolbar">
        <span class="badge" :class="actionConfirm.enabled ? 'green' : 'orange'">
          {{ actionConfirm.enabled ? '已开启' : '已关闭' }}
        </span>
        <span class="hint">
          生效来源：{{ actionConfirm.source === 'NACOS' ? '管理台（Nacos）' : '环境变量' }}
        </span>
        <span class="spacer"></span>
        <button
          class="ghost sm"
          :disabled="!meta.writable"
          @click="toggleActionConfirm"
        >
          {{ actionConfirm.enabled ? '关闭确认' : '开启确认' }}
        </button>
      </div>
    </div>

    <p v-if="loading && !rows.length" class="hint">加载中…</p>
    <p v-else-if="!filtered.length" class="empty">没有符合条件的智能体</p>
    <div v-else class="agent-grid">
      <article v-for="row in filtered" :key="row.id" class="agent-card">
        <div class="agent-card-head">
          <span class="agent-avatar">{{ row.avatar || '🤖' }}</span>
          <div class="agent-title">
            <strong>{{ row.name }}</strong>
            <span class="hint mono">{{ row.id }}</span>
          </div>
          <span v-if="active.agentId === row.id" class="badge blue">当前核算</span>
        </div>
        <div class="agent-tags">
          <span v-for="tag in row.tags || []" :key="tag" class="tag">{{ tag }}</span>
          <span class="tag">技能 {{ skillCount(row) }}</span>
          <span v-if="toolCount(row)" class="tag">工具 {{ toolCount(row) }}</span>
          <span class="tag">模型 {{ modelSummary(row) }}</span>
        </div>
        <p class="agent-desc">{{ row.description || '（无描述）' }}</p>
        <div class="agent-card-foot">
          <span class="badge" :class="row.status === 'ONLINE' ? 'green' : 'red'">
            {{ row.status === 'ONLINE' ? '在线' : '离线' }}
          </span>
          <span class="badge">{{ visibilityLabel(row.visibility) }}</span>
          <span v-if="row.visibility === 'PRIVATE'" class="badge orange">仅属主可改</span>
          <span class="spacer"></span>
          <div class="cell-actions">
            <button
              class="subtle sm"
              :disabled="
                !meta.writable || !canWrite(row) || row.status !== 'ONLINE' || active.agentId === row.id
              "
              @click="activate(row)"
            >
              设为全局
            </button>
            <button class="subtle sm" @click="openHistory(row)">历史</button>
            <button
              class="subtle sm"
              :disabled="!meta.writable || !canWrite(row)"
              @click="editAgent(row)"
            >
              {{ canWrite(row) ? '编辑' : '只读' }}
            </button>
            <button
              class="subtle sm"
              :disabled="!meta.writable || !canWrite(row)"
              @click="remove(row)"
            >
              删除
            </button>
          </div>
        </div>
      </article>
    </div>

    <div class="card">
      <div class="card-title">
        <h3>运行评分榜</h3>
        <small>
          近 {{ stats.window_days || 0 }} 天 · 轨迹 {{ stats.record_count || 0 }} · 反馈
          {{ stats.feedback_count || 0 }}
        </small>
      </div>
      <p class="hint">
        综合分 = 客观轨迹 60% + 用户反馈 40%，再按样本量向角色先验收缩；样本少于 5 条标记冷启动。
      </p>
      <div v-if="!statRows().length" class="empty">还没有运行样本</div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr>
              <th>智能体</th>
              <th>样本</th>
              <th>综合分</th>
              <th>客观分 O</th>
              <th>反馈分 F</th>
              <th>成功率</th>
              <th>P50 时延</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in statRows()" :key="row.agent_id">
              <td>
                {{ row.name }}
                <span v-if="row.cold_start" class="badge orange">冷启动</span>
                <span v-if="row.name !== row.agent_id" class="hint mono">{{ row.agent_id }}</span>
              </td>
              <td>{{ row.samples }}</td>
              <td>{{ numberText(row.final_score, 3) }}</td>
              <td>{{ numberText(row.objective_score, 3) }}</td>
              <td>{{ numberText(row.feedback_score, 3) }}</td>
              <td>{{ row.samples ? percentText(row.success_rate) : '—' }}</td>
              <td>{{ row.p50_latency_ms ? `${row.p50_latency_ms} ms` : '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <div v-if="history.open" class="modal-mask" @click.self="closeHistory">
      <div class="modal">
        <div class="modal-head">
          <h3>版本历史 · {{ history.agent?.name }}</h3>
          <button class="subtle sm" @click="closeHistory">关闭</button>
        </div>
        <div class="modal-body">
          <p class="hint">
            每次保存都会追加一条版本；回滚是「新增一条旧内容的版本」，历史行不会删除。
          </p>
          <div v-if="history.loading" class="empty">加载中…</div>
          <div v-else-if="!history.rows.length" class="empty">暂无版本记录</div>
          <div v-else class="table-wrap">
            <table class="table">
              <thead>
                <tr>
                  <th>版本</th>
                  <th>变更说明</th>
                  <th>操作人</th>
                  <th>时间</th>
                  <th></th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="version in history.rows" :key="version.versionNo">
                  <td class="mono">v{{ version.versionNo }}</td>
                  <td>{{ version.changeNote || '—' }}</td>
                  <td>{{ version.createdBy || '—' }}</td>
                  <td>{{ timeText(version.createdAt) }}</td>
                  <td>
                    <span v-if="version.current" class="badge green">当前</span>
                    <button
                      v-else
                      class="subtle sm"
                      :disabled="!meta.writable || !canWrite(history.agent)"
                      @click="rollbackTo(version)"
                    >
                      回滚到此版本
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <div class="modal-foot">
          <button class="ghost" @click="closeHistory">关闭</button>
        </div>
      </div>
    </div>

    <div v-if="showForm" class="modal-mask" @click.self="showForm = false">
      <div class="modal">
        <div class="modal-head">
          <h3>{{ editing ? `编辑智能体 ${form.id}` : '新增智能体' }}</h3>
          <button class="subtle sm" @click="showForm = false">关闭</button>
        </div>
        <div class="modal-body">
          <p v-if="formReadOnly" class="error-text" style="margin-bottom: 8px">
            私有智能体仅属主或管理员可修改，当前以只读方式打开。
          </p>
          <div class="form-grid">
            <label class="field">
              ID
              <input v-model="form.id" :disabled="editing" placeholder="payroll-expert" />
            </label>
            <label class="field">
              名称
              <input v-model="form.name" :disabled="formReadOnly" placeholder="薪酬专家" />
            </label>
            <label class="field">
              头像（emoji 或文字）
              <input v-model="form.avatar" :disabled="formReadOnly" placeholder="🧮" />
            </label>
            <label class="field">
              可见性
              <select v-model="form.visibility" :disabled="formReadOnly">
                <option value="PUBLIC">公开</option>
                <option value="PRIVATE">私有</option>
              </select>
            </label>
            <label class="field">
              状态
              <select v-model="form.status" :disabled="formReadOnly">
                <option value="ONLINE">在线</option>
                <option value="OFFLINE">离线</option>
              </select>
            </label>
            <label class="field span-2">
              描述
              <textarea v-model="form.description" :disabled="formReadOnly" rows="3" placeholder="擅长薪酬核算、社保公积金与个税解释"></textarea>
            </label>
            <label class="field span-2">
              标签（逗号分隔）
              <input v-model="form.tagsText" :disabled="formReadOnly" placeholder="薪酬, 核算" />
            </label>
          </div>
          <p v-if="publishBlocked" class="error-text" style="margin-top: 6px">
            上线智能体必须绑定至少一个技能：请先选择技能，或把状态改为离线。
          </p>
          <div>
            <div class="muted" style="margin-bottom: 6px">绑定技能（已选 {{ form.skillIds.length }}）</div>
            <input
              v-model="skillKeyword"
              :disabled="formReadOnly"
              placeholder="搜索技能 ID / 说明"
              style="width: 260px; margin-bottom: 6px"
            />
            <div class="toolbar">
              <button
                v-for="skill in visibleSkillOptions"
                :key="skill.id"
                class="chip"
                :class="{ 'badge blue': form.skillIds.includes(skill.id) }"
                :disabled="formReadOnly"
                @click="toggleSkill(skill.id)"
              >
                {{ skill.id }}
              </button>
              <span v-if="!skillOptions.length" class="muted">暂无可绑定技能</span>
              <span v-else-if="hiddenSkillCount" class="muted">
                还有 {{ hiddenSkillCount }} 个未展示，请输入关键字继续过滤
              </span>
            </div>
          </div>
          <div>
            <div class="muted" style="margin-bottom: 6px">
              业务工具（已选 {{ form.tools.length }}）
            </div>
            <div class="toolbar">
              <button
                v-for="name in toolOptions"
                :key="name"
                class="chip"
                :class="{ 'badge blue': form.tools.includes(name) }"
                :disabled="formReadOnly"
                @click="toggleTool(name)"
              >
                {{ name }}
              </button>
              <span v-if="!toolOptions.length" class="muted">工具目录未加载</span>
            </div>
            <p class="hint" style="margin-top: 6px">
              声明后只有这些业务工具对该智能体可见；不声明时沿用技能映射。工具由技能激活，因此声明工具必须绑定技能。
            </p>
          </div>
          <div>
            <div class="muted" style="margin-bottom: 6px">
              MCP 服务（已选 {{ form.mcpServers.length }}）
            </div>
            <div class="toolbar">
              <button
                v-for="server in mcpServers"
                :key="server.name"
                class="chip"
                :class="{ 'badge blue': form.mcpServers.includes(server.name) }"
                :disabled="formReadOnly || !mcpDeclaredMode"
                @click="toggleMcp(server.name)"
              >
                {{ server.name }}
              </button>
              <span v-if="!mcpServers.length" class="muted">未配置外部 MCP 服务</span>
            </div>
            <p class="hint" style="margin-top: 6px">
              <template v-if="mcpDeclaredMode">
                按声明生效：只有此处勾选的 MCP 服务对该智能体可见，未声明的智能体不加载任何 MCP 工具。
              </template>
              <template v-else>
                当前为全局模式（payroll.mcp.scope=global），所有 MCP 服务对所有智能体可见，此处声明暂不生效；切换为 declared 后按勾选过滤。
              </template>
            </p>
          </div>
          <div>
            <div class="muted" style="margin-bottom: 6px">模型</div>
            <div class="form-grid">
              <label class="field span-2">
                绑定方式
                <select v-model="form.inheritModel" :disabled="formReadOnly">
                  <option :value="true">继承控制面默认（全局默认 / 流程设置）</option>
                  <option :value="false">指定模型连接</option>
                </select>
              </label>
              <label v-if="!form.inheritModel" class="field span-2">
                模型连接
                <select v-model="form.modelConnectionId" :disabled="formReadOnly">
                  <option value="">（沿用默认连接）</option>
                  <option v-for="item in modelOptions" :key="item.id" :value="item.id">
                    {{ item.name }}（{{ item.provider }} · {{ item.model }}）
                  </option>
                </select>
              </label>
              <template v-if="!form.inheritModel">
                <label class="field">
                  模型名覆盖
                  <input v-model="form.modelName" :disabled="formReadOnly" placeholder="留空则沿用连接" />
                </label>
                <label class="field">
                  上下文 numCtx
                  <input v-model="form.modelNumCtx" :disabled="formReadOnly" type="number" min="1" placeholder="沿用连接" />
                </label>
                <label class="field">
                  最大输出 numPredict
                  <input
                    v-model="form.modelNumPredict"
                    :disabled="formReadOnly"
                    type="number"
                    min="1"
                    placeholder="沿用连接"
                  />
                </label>
                <label class="field">
                  温度
                  <input
                    v-model="form.modelTemperature"
                    :disabled="formReadOnly"
                    type="number"
                    step="0.1"
                    min="0"
                    max="2"
                    placeholder="沿用连接"
                  />
                </label>
                <label class="field">
                  超时（秒）
                  <input
                    v-model="form.modelTimeoutSeconds"
                    :disabled="formReadOnly"
                    type="number"
                    min="1"
                    placeholder="沿用连接"
                  />
                </label>
              </template>
            </div>
            <p class="hint" style="margin-top: 6px">
              仅作用于对话 / 团队 / 流程（控制面）；编码面由环境变量锁定，不在此配置。留空的覆盖项继承连接默认值。
            </p>
            <p v-if="!modelOptions.length" class="hint">
              还没有可用的模型连接，请先在「模型配置」中新增。
            </p>
          </div>
        </div>
        <div class="modal-foot">
          <button class="ghost" @click="showForm = false">取消</button>
          <button
            v-if="!formReadOnly"
            class="primary"
            :disabled="saving || publishBlocked"
            @click="save"
          >
            {{ saving ? '保存中…' : '保存' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
