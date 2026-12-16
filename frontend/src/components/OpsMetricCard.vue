<script setup>
import { computed } from 'vue';
import { formatMetricValue } from '../utils/opsFormat';

const props = defineProps({
  panel: { type: Object, required: true },
  loading: { type: Boolean, default: false },
});

const tone = computed(() => {
  const panel = props.panel || {};
  if (!panel.available || panel.status === 'MISSING' || panel.status === 'NO_DATA') return 'muted';
  if (panel.status === 'TRUNCATED') return 'orange';
  if (panel.unit === 'bool') return Number(panel.value) >= 1 ? 'green' : 'red';
  return 'blue';
});

const statusText = computed(() => {
  switch (props.panel?.status) {
    case 'OK':
      return '正常';
    case 'TRUNCATED':
      return '已截断';
    case 'MISSING':
      return '未采集';
    case 'NO_DATA':
      return '无数据';
    default:
      return '';
  }
});

const display = computed(() => formatMetricValue(props.panel?.value, props.panel?.unit));
const hint = computed(() => props.panel?.message || props.panel?.description || '');
</script>

<template>
  <div class="metric-card" :class="tone">
    <div class="metric-head">
      <span class="metric-label">{{ panel.title }}</span>
      <span v-if="statusText" class="metric-status" :class="tone">{{ statusText }}</span>
    </div>
    <strong class="metric-value">{{ loading ? '—' : display }}</strong>
    <span class="metric-hint">{{ loading ? '加载中…' : hint }}</span>
  </div>
</template>

<style scoped>
.metric-card {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 16px 14px 18px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  box-shadow: var(--shadow);
  overflow: hidden;
}
.metric-card::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 3px;
  background: var(--primary);
}
.metric-card.green::before { background: var(--success); }
.metric-card.red::before { background: var(--danger); }
.metric-card.orange::before { background: var(--warning); }
.metric-card.muted::before { background: var(--border-strong); }
.metric-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.metric-label { font-size: 12.5px; color: var(--text-soft); }
.metric-status { font-size: 11px; padding: 1px 6px; border-radius: 9px; background: var(--surface-3); color: var(--text-soft); }
.metric-status.green { background: rgba(25, 190, 107, 0.12); color: var(--success); }
.metric-status.red { background: rgba(245, 34, 45, 0.12); color: var(--danger); }
.metric-status.orange { background: rgba(255, 153, 0, 0.14); color: var(--warning); }
.metric-value {
  font-size: 24px;
  line-height: 1.2;
  color: var(--text);
  font-variant-numeric: tabular-nums;
}
.metric-hint { font-size: 11.5px; color: var(--text-soft); }
</style>
