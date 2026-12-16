<script setup>
import { computed } from 'vue';
import { formatAxisValue, formatMetricValue } from '../utils/opsFormat';

const props = defineProps({
  panel: { type: Object, required: true },
  height: { type: Number, default: 240 },
});

const WIDTH = 760;
const PAD = { top: 14, right: 18, bottom: 26, left: 56 };
const COLORS = ['#2d8cf0', '#19be6b', '#ff9900', '#f5222d', '#7c4dff', '#00b8d9', '#eb2f96', '#52c41a'];
const MAX_RENDER_POINTS = 400;

const boxHeight = computed(() => Math.max(180, Number(props.height) || 240));
const emptyText = computed(() =>
  props.panel && (props.panel.available === false || props.panel.status === 'MISSING')
    ? '指标未采集'
    : '当前时间窗无数据'
);

const chart = computed(() => {
  const innerW = WIDTH - PAD.left - PAD.right;
  const innerH = boxHeight.value - PAD.top - PAD.bottom;
  const baseY = PAD.top + innerH;

  const series = (props.panel?.series || [])
    .map((item, index) => {
      const all = (item.points || [])
        .map((point) => ({ ts: Number(point.ts), value: Number(point.value) }))
        .filter((point) => Number.isFinite(point.ts) && Number.isFinite(point.value))
        .sort((a, b) => a.ts - b.ts);
      return {
        label: item.label || `序列 ${index + 1}`,
        color: COLORS[index % COLORS.length],
        all,
      };
    })
    .filter((item) => item.all.length);

  const values = series.flatMap((item) => item.all.map((point) => point.value));
  const timestamps = series.flatMap((item) => item.all.map((point) => point.ts));
  if (!values.length || !timestamps.length) return null;

  const minTs = Math.min(...timestamps);
  const maxTs = Math.max(...timestamps);
  let low = Math.min(...values);
  let high = Math.max(...values);
  if (high - low === 0) {
    const pad = Math.abs(high) * 0.1 || 1;
    low -= pad;
    high += pad;
  }
  const baseline = low >= 0 ? 0 : low - (high - low) * 0.04;
  const top = high + (high - low) * 0.08;
  const span = top - baseline || 1;

  const x = (ts) =>
    maxTs === minTs ? PAD.left + innerW / 2 : PAD.left + ((ts - minTs) / (maxTs - minTs)) * innerW;
  const y = (value) => baseY - ((value - baseline) / span) * innerH;

  const drawn = series.map((item) => {
    const points = decimate(item.all).map((point) => ({ x: x(point.ts), y: y(point.value) }));
    const line = points.map((point, index) => `${index ? 'L' : 'M'} ${point.x.toFixed(1)} ${point.y.toFixed(1)}`).join(' ');
    const last = points[points.length - 1];
    const lastRaw = item.all[item.all.length - 1];
    return {
      label: item.label,
      color: item.color,
      line,
      last,
      title: `${item.label} · ${formatMetricValue(lastRaw.value, props.panel.unit)} · ${formatTime(lastRaw.ts)}`,
      area:
        series.length === 1 && points.length
          ? `${line} L ${points[points.length - 1].x.toFixed(1)} ${baseY} L ${points[0].x.toFixed(1)} ${baseY} Z`
          : '',
    };
  });

  const ticks = [0, 0.25, 0.5, 0.75, 1].map((ratio) => ({
    y: baseY - ratio * innerH,
    label: formatAxisValue(baseline + ratio * span, props.panel.unit),
  }));

  const spanMs = maxTs - minTs;
  const xLabels =
    maxTs === minTs
      ? [{ x: PAD.left + innerW / 2, label: formatTick(minTs, spanMs), anchor: 'middle' }]
      : [0, 1, 2, 3, 4, 5].map((index) => {
          const ts = minTs + (spanMs * index) / 5;
          return {
            x: x(ts),
            label: formatTick(ts, spanMs),
            anchor: index === 0 ? 'start' : index === 5 ? 'end' : 'middle',
          };
        });

  return { baseY, series: drawn, ticks, xLabels };
});

function decimate(points) {
  if (points.length <= MAX_RENDER_POINTS) return points;
  const step = Math.ceil(points.length / MAX_RENDER_POINTS);
  const result = points.filter((_, index) => index % step === 0);
  const last = points[points.length - 1];
  if (result[result.length - 1] !== last) result.push(last);
  return result;
}

function formatTick(ts, spanMs) {
  const date = new Date(ts);
  const hm = `${pad(date.getHours())}:${pad(date.getMinutes())}`;
  if (spanMs >= 48 * 3600 * 1000) return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${hm}`;
  if (spanMs <= 30 * 60 * 1000) return `${hm}:${pad(date.getSeconds())}`;
  return hm;
}

function formatTime(ts) {
  const date = new Date(ts);
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(
    date.getMinutes()
  )}:${pad(date.getSeconds())}`;
}

function pad(value) {
  return String(value).padStart(2, '0');
}
</script>

<template>
  <div class="ops-chart">
    <div class="chart-head">
      <div class="chart-title">
        <h4>{{ panel.title }}</h4>
        <small v-if="panel.description">{{ panel.description }}</small>
      </div>
      <span v-if="panel.status === 'TRUNCATED'" class="chart-badge">已截断</span>
    </div>
    <div v-if="chart" class="legend">
      <span v-for="item in chart.series" :key="item.label" class="legend-item">
        <span class="dot" :style="{ background: item.color }"></span>{{ item.label }}
      </span>
    </div>
    <svg
      v-if="chart"
      :viewBox="`0 0 ${WIDTH} ${boxHeight}`"
      :style="{ height: `${boxHeight}px` }"
      class="chart-svg"
      role="img"
      :aria-label="panel.title"
    >
      <g>
        <line
          v-for="tick in chart.ticks"
          :key="`grid-${tick.y}`"
          :x1="PAD.left"
          :x2="WIDTH - PAD.right"
          :y1="tick.y"
          :y2="tick.y"
          class="grid-line"
        />
        <text
          v-for="tick in chart.ticks"
          :key="`tick-${tick.y}`"
          :x="PAD.left - 8"
          :y="tick.y + 4"
          class="axis-text"
          text-anchor="end"
        >
          {{ tick.label }}
        </text>
      </g>
      <g v-for="item in chart.series" :key="`series-${item.label}`">
        <path v-if="item.area" :d="item.area" :fill="item.color" fill-opacity="0.14" />
        <path :d="item.line" class="series-line" :stroke="item.color" />
        <circle
          v-if="item.last"
          :cx="item.last.x"
          :cy="item.last.y"
          r="2.6"
          :fill="item.color"
          class="last-node"
        >
          <title>{{ item.title }}</title>
        </circle>
      </g>
      <text
        v-for="item in chart.xLabels"
        :key="`x-${item.x}`"
        :x="item.x"
        :y="boxHeight - 8"
        class="axis-text"
        :text-anchor="item.anchor"
      >
        {{ item.label }}
      </text>
    </svg>
    <div v-else class="empty">{{ emptyText }}</div>
  </div>
</template>

<style scoped>
.ops-chart { display: flex; flex-direction: column; gap: 6px; }
.chart-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
.chart-title h4 { margin: 0; font-size: 13.5px; color: var(--text); }
.chart-title small { color: var(--text-soft); font-size: 11.5px; }
.chart-badge {
  flex: none;
  padding: 1px 7px;
  border-radius: 9px;
  background: rgba(255, 153, 0, 0.14);
  color: var(--warning);
  font-size: 11px;
}
.legend { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 14px; font-size: 11.5px; color: var(--text-soft); }
.legend-item { display: inline-flex; align-items: center; gap: 5px; }
.legend .dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.chart-svg { width: 100%; display: block; }
.grid-line { stroke: var(--border); stroke-width: 1; stroke-dasharray: 3 4; }
.axis-text { font-size: 10.5px; fill: var(--text-soft); }
.series-line { fill: none; stroke-width: 1.7; }
.last-node { stroke: #fff; stroke-width: 1.2; }
.empty {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 140px;
  color: var(--text-soft);
  font-size: 12.5px;
}
</style>
