<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { ElTabPane, ElTabs } from 'element-plus';
import { api } from '../../api/http';
import { toast } from '../../stores/toast';
import OpsMetricCard from '../../components/OpsMetricCard.vue';
import OpsTimeSeriesChart from '../../components/OpsTimeSeriesChart.vue';
import OpsInstanceTable from '../../components/OpsInstanceTable.vue';

const RANGE_LABELS = {
  '15m': '15 分钟',
  '1h': '1 小时',
  '6h': '6 小时',
  '24h': '24 小时',
  '7d': '7 天',
};
const REFRESH_OPTIONS = [
  { value: 30, label: '30 秒' },
  { value: 60, label: '1 分钟' },
  { value: 300, label: '5 分钟' },
  { value: 0, label: '关闭' },
];
const MAX_BACKOFF_MS = 300_000;

const catalog = ref(null);
const catalogLoading = ref(true);
const catalogError = ref(null);
const disabled = ref(false);

const activeGroup = ref('overview');
const filters = reactive({ range: '1h', instance: '' });
const refreshSeconds = ref(60);

const groupData = reactive({});
const instances = ref([]);
const loading = ref(false);
const error = ref(null);
const staleMessage = ref('');
const loadFailed = ref(false);

let timer = null;
let requestSeq = 0;
let controller = null;
let failCount = 0;
let destroyed = false;

const ranges = computed(() =>
  Array.isArray(catalog.value?.ranges) && catalog.value.ranges.length
    ? catalog.value.ranges
    : Object.keys(RANGE_LABELS)
);
const tabs = computed(() => {
  const groups = (catalog.value?.groups || []).map((group) => ({ key: group.key, title: group.title }));
  return [...groups, { key: 'instances', title: '实例' }];
});

const current = computed(() => groupData[activeGroup.value] || null);
const panels = computed(() => current.value?.data?.panels || []);
const statPanels = computed(() => panels.value.filter((panel) => panel.kind === 'stat'));
const seriesPanels = computed(() => panels.value.filter((panel) => panel.kind !== 'stat'));
const updatedAt = computed(() => current.value?.updatedAt || '');
const showPanelLoading = computed(
  () => activeGroup.value !== 'instances' && loading.value && !current.value && !error.value
);
const errorTitle = computed(() => {
  if (error.value?.status === 403) return '没有查看监控数据的权限';
  if (error.value?.status === 503) return '监控数据源不可用';
  return '监控数据加载失败';
});

async function loadCatalog() {
  catalogError.value = null;
  catalogLoading.value = true;
  disabled.value = false;
  try {
    const data = await api('/api/ops/metrics/catalog');
    catalog.value = data;
    instances.value = Array.isArray(data?.instances) ? data.instances : [];
    if (data?.enabled === false) {
      disabled.value = true;
      return;
    }
    if (Array.isArray(data?.ranges) && data.ranges.length && !data.ranges.includes(filters.range)) {
      filters.range = data.ranges.includes('1h') ? '1h' : data.ranges[0];
    }
    if (!tabs.value.some((tab) => tab.key === activeGroup.value)) activeGroup.value = 'overview';
    loadPanels(false);
  } catch (err) {
    if (err.status === 503) {
      disabled.value = true;
    } else {
      catalogError.value = {
        title: err.status === 403 ? '没有查看监控数据的权限' : '监控目录加载失败',
        message: failureMessage(err),
      };
    }
  } finally {
    catalogLoading.value = false;
  }
}

function panelsUrl(group) {
  const params = new URLSearchParams({ group, range: filters.range });
  if (filters.instance) params.set('instance', filters.instance);
  return `/api/ops/metrics/panels?${params.toString()}`;
}

async function loadPanels(silent = false) {
  if (disabled.value || activeGroup.value === 'instances') return;
  if (controller) controller.abort();
  const local = new AbortController();
  controller = local;
  const seq = ++requestSeq;
  const group = activeGroup.value;
  loading.value = true;
  try {
    const data = await api(panelsUrl(group), { signal: local.signal });
    if (seq !== requestSeq) return;
    groupData[group] = { data, updatedAt: timeLabel(data?.generated_at) };
    error.value = null;
    staleMessage.value = '';
    loadFailed.value = false;
    failCount = 0;
    refreshInstances();
  } catch (err) {
    if (local.signal.aborted || seq !== requestSeq) return;
    const message = failureMessage(err);
    loadFailed.value = true;
    failCount += 1;
    const cached = groupData[group];
    if (cached) {
      staleMessage.value =
        err.status === 503
          ? `监控数据源暂不可用，展示上次成功数据（${cached.updatedAt || '未知时间'}）。`
          : `${message} 以下为上次成功加载的数据（${cached.updatedAt || '未知时间'}）。`;
    } else {
      error.value = {
        status: err.status,
        title: err.status === 403 ? '没有查看监控数据的权限' : '监控数据加载失败',
        message,
      };
    }
    if (!silent) toast(message, 'error');
  } finally {
    if (seq === requestSeq) {
      loading.value = false;
      schedule();
    }
  }
}

async function refreshInstances() {
  try {
    const data = await api('/api/ops/metrics/instances');
    if (!Array.isArray(data)) return;
    instances.value = data;
    if (filters.instance && !data.some((item) => item.instance === filters.instance)) {
      filters.instance = '';
    }
  } catch (err) {
    // 实例列表是辅助信息，面板成功时静默忽略刷新失败，保留上次列表。
  }
}

function failureMessage(err) {
  if (err?.status === 403) return '没有查看监控数据的权限（ops:read），请联系管理员开通。';
  if (err?.status === 503) return '监控数据源暂不可用，请稍后重试。';
  if (err?.status) return err.message || `监控数据加载失败（HTTP ${err.status}）。`;
  return '网络异常，请稍后重试。';
}

function timeLabel(value) {
  if (!value) return '';
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? ''
    : date.toLocaleTimeString('zh-CN', { hour12: false });
}

function switchRange(value) {
  if (filters.range === value) return;
  filters.range = value;
  reload();
}

function reload() {
  if (activeGroup.value === 'instances') {
    refreshInstances();
    return;
  }
  loadPanels(false);
}

function handleTabChange(name) {
  const group = name || activeGroup.value;
  activeGroup.value = group;
  error.value = null;
  staleMessage.value = '';
  loadFailed.value = false;
  failCount = 0;
  if (group === 'instances') {
    if (controller) controller.abort();
    requestSeq += 1;
    loading.value = false;
    clearTimer();
    refreshInstances();
    return;
  }
  loadPanels(Boolean(groupData[group]));
}

function selectInstance(instance) {
  filters.instance = filters.instance === instance ? '' : instance;
  reload();
}

function schedule() {
  clearTimer();
  if (destroyed || activeGroup.value === 'instances') return;
  if (!refreshSeconds.value || document.visibilityState === 'hidden') return;
  if (loading.value) return;
  const base = refreshSeconds.value * 1000;
  const delay = loadFailed.value ? Math.min(base * 2 ** failCount, MAX_BACKOFF_MS) : base;
  timer = window.setTimeout(() => loadPanels(true), delay);
}

function clearTimer() {
  if (timer) {
    window.clearTimeout(timer);
    timer = null;
  }
}

function onVisibilityChange() {
  if (document.visibilityState === 'hidden') {
    clearTimer();
    return;
  }
  if (!refreshSeconds.value || disabled.value || catalogError.value || !catalog.value) return;
  if (activeGroup.value === 'instances') {
    refreshInstances();
  } else {
    loadPanels(true);
  }
}

onMounted(() => {
  loadCatalog();
  document.addEventListener('visibilitychange', onVisibilityChange);
});

onBeforeUnmount(() => {
  destroyed = true;
  clearTimer();
  if (controller) controller.abort();
  document.removeEventListener('visibilitychange', onVisibilityChange);
});
</script>

<template>
  <div class="page ops-page">
    <div class="page-head">
      <div>
        <h2>运行监控</h2>
        <p>
          汇聚对话轮次、SSE、模型、队列、存储与治理指标；数据由服务端按固定目录查询 Prometheus，页面按所选间隔自动刷新。
        </p>
      </div>
      <div class="toolbar ops-toolbar">
        <div class="segmented">
          <button
            v-for="range in ranges"
            :key="range"
            class="seg-btn"
            :class="{ active: filters.range === range }"
            @click="switchRange(range)"
          >
            {{ RANGE_LABELS[range] || range }}
          </button>
        </div>
        <label class="tool-field">
          <span>自动刷新</span>
          <select v-model.number="refreshSeconds" @change="schedule">
            <option v-for="option in REFRESH_OPTIONS" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
        </label>
        <label class="tool-field">
          <span>实例</span>
          <select v-model="filters.instance" @change="reload">
            <option value="">全部实例</option>
            <option v-for="item in instances" :key="item.instance" :value="item.instance">
              {{ item.instance }}
            </option>
          </select>
        </label>
        <button class="primary" :disabled="loading || disabled" @click="reload()">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <span v-if="updatedAt" class="updated-at">数据时间 {{ updatedAt }}</span>
      </div>
    </div>

    <div v-if="catalogLoading" class="card loading-state">正在加载监控目录…</div>

    <div v-else-if="disabled" class="card error-state">
      <h3>运行监控未启用</h3>
      <p>
        未配置 Prometheus 地址或运行监控总开关未开启（PAYROLL_PROMETHEUS_URL /
        PAYROLL_OPS_METRICS_ENABLED），请联系管理员。
      </p>
    </div>

    <div v-else-if="catalogError" class="card error-state" role="alert">
      <h3>{{ catalogError.title }}</h3>
      <p>{{ catalogError.message }}</p>
      <button class="primary sm" @click="loadCatalog">重新加载</button>
    </div>

    <template v-else>
      <ElTabs v-model="activeGroup" class="ops-tabs" @tab-change="handleTabChange">
        <ElTabPane v-for="tab in tabs" :key="tab.key" :name="tab.key" :label="tab.title" />
      </ElTabs>

      <div v-if="staleMessage" class="stale-banner" role="alert">
        <span>{{ staleMessage }}</span>
        <button class="ghost sm" @click="reload()">重试</button>
      </div>

      <template v-if="activeGroup === 'instances'">
        <div class="card">
          <div class="card-title">
            <h3>实例列表</h3>
            <small>点击实例行可按该实例筛选其他页签</small>
          </div>
          <OpsInstanceTable :instances="instances" :selected="filters.instance" @select="selectInstance" />
        </div>
      </template>

      <div v-else-if="error" class="card error-state" role="alert">
        <h3>{{ errorTitle }}</h3>
        <p>{{ error.message }}</p>
        <button class="primary sm" :disabled="loading" @click="reload()">
          {{ loading ? '加载中…' : '重新加载' }}
        </button>
      </div>

      <div v-else-if="showPanelLoading" class="card loading-state">正在加载监控数据…</div>

      <template v-else>
        <div v-if="statPanels.length" class="kpi-grid">
          <OpsMetricCard
            v-for="panel in statPanels"
            :key="panel.id"
            :panel="panel"
            :loading="loading && !current"
          />
        </div>

        <div v-if="seriesPanels.length" class="chart-grid">
          <div v-for="panel in seriesPanels" :key="panel.id" class="card chart-card">
            <OpsTimeSeriesChart
              :panel="panel"
              :height="activeGroup === 'overview' ? 260 : 240"
            />
          </div>
        </div>

        <div v-if="!statPanels.length && !seriesPanels.length" class="card empty-state">
          当前分组没有面板。
        </div>

        <div v-if="activeGroup === 'overview'" class="card instance-card">
          <div class="card-title">
            <h3>实例健康</h3>
            <small>采集状态按 Prometheus 最近一次成功抓取推算</small>
          </div>
          <OpsInstanceTable :instances="instances" :selected="filters.instance" @select="selectInstance" />
        </div>

        <p class="ops-footnote">
          图表按 Prometheus 已有数据绘制；保留期不足所选窗口时只显示已有区间，缺口不代表业务中断。
        </p>
      </template>
    </template>
  </div>
</template>

<style scoped>
.ops-page { max-width: 1500px; }
.ops-toolbar { flex-wrap: wrap; row-gap: 8px; }
.tool-field { display: inline-flex; align-items: center; gap: 6px; color: var(--text-soft); font-size: 12.5px; }
.tool-field select { min-width: 96px; }
.updated-at { color: var(--text-soft); font-size: 12px; }

.segmented {
  display: inline-flex;
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--surface);
}
.seg-btn {
  border: none;
  border-radius: 0;
  background: transparent;
  color: var(--text-soft);
  padding: 6px 12px;
  font-size: 12.5px;
  cursor: pointer;
}
.seg-btn + .seg-btn { border-left: 1px solid var(--border); }
.seg-btn.active { background: var(--primary-soft); color: var(--primary-dark); font-weight: 600; }

.ops-tabs { margin-bottom: 12px; }
.ops-tabs :deep(.el-tabs__header) { margin-bottom: 14px; }

.stale-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  margin-bottom: 16px;
  border: 1px solid #f0c36d;
  border-radius: var(--radius-sm);
  background: #fff8e6;
  color: #7a5b00;
  font-size: 12.5px;
}

.loading-state {
  padding: 22px;
  color: var(--text-soft);
  font-size: 13px;
}
.error-state {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 22px;
}
.error-state h3 { margin: 0; font-size: 15px; color: var(--text); }
.error-state p { margin: 0; color: var(--text-soft); font-size: 13px; }

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}
.chart-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 16px;
}
.chart-card { min-width: 0; }
.instance-card { margin-top: 16px; }
.empty-state { color: var(--text-soft); font-size: 13px; text-align: center; }
.ops-footnote { margin: 14px 0 0; color: var(--text-soft); font-size: 11.5px; }
</style>
