<script setup>
import { computed } from 'vue';
import { formatScrapeAge, scrapeHealth } from '../utils/opsFormat';

const props = defineProps({
  instances: { type: Array, default: () => [] },
  selected: { type: String, default: '' },
  loading: { type: Boolean, default: false },
});

const emit = defineEmits(['select']);

const rows = computed(() =>
  (props.instances || []).map((item) => ({
    instance: item.instance,
    job: item.job || '—',
    age: formatScrapeAge(item.last_scrape_seconds_ago),
    health: scrapeHealth(item.last_scrape_seconds_ago),
  }))
);

function pick(row) {
  if (!row.instance) return;
  emit('select', row.instance);
}
</script>

<template>
  <div v-if="loading" class="instance-empty">正在加载实例…</div>
  <template v-else-if="rows.length">
    <div class="table-wrap">
      <table class="table instance-table">
        <thead>
          <tr>
            <th>实例</th>
            <th>job</th>
            <th>最近采集</th>
            <th>采集状态</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in rows"
            :key="row.instance"
            :class="{ active: row.instance === selected }"
            :title="row.instance === selected ? '再次点击取消按实例筛选' : '点击按该实例筛选'"
            @click="pick(row)"
          >
            <td class="mono">{{ row.instance }}</td>
            <td>{{ row.job }}</td>
            <td class="mono">{{ row.age }}</td>
            <td>
              <span class="badge" :class="row.health.tone">{{ row.health.label }}</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p class="instance-note">采集状态按 Prometheus 最近一次成功抓取推算；逐实例指标可在其他页签选择该实例查看。</p>
  </template>
  <div v-else class="instance-empty">暂无实例</div>
</template>

<style scoped>
.instance-table { cursor: pointer; }
.instance-table tbody tr.active { background: var(--primary-soft); }
.instance-table tbody tr:hover { background: var(--surface-2); }
.instance-empty {
  padding: 18px 4px;
  color: var(--text-soft);
  font-size: 12.5px;
}
.instance-note { margin: 8px 0 0; color: var(--text-soft); font-size: 11.5px; }
.badge.green { color: var(--success); background: rgba(25, 190, 107, 0.12); }
.badge.orange { color: var(--warning); background: rgba(255, 153, 0, 0.14); }
.badge.red { color: var(--danger); background: rgba(245, 34, 45, 0.12); }
.badge.muted { color: var(--text-soft); background: var(--surface-3); }
</style>
