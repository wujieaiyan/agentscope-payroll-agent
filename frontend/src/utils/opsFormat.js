/** 运行监控数值与采集时间格式：按指标单位渲染卡片值、坐标轴刻度与实例健康。 */

export function formatMetricValue(value, unit) {
  if (value === null || value === undefined) return '—';
  const n = Number(value);
  if (!Number.isFinite(n)) return '—';
  switch (unit) {
    case 'seconds':
      return Math.abs(n) < 1 ? `${trim(n * 1000, 0)} ms` : `${trim(n, 2)} s`;
    case 'percent':
      return `${trim(n, 1)}%`;
    case 'rate':
      return `${trim(n, 2)}/s`;
    case 'bytes':
      return formatBytes(n);
    case 'bool':
      return n >= 1 ? '正常' : '降级';
    case 'count':
      return compactCount(n);
    default:
      return trim(n, 2);
  }
}

export function formatAxisValue(value, unit) {
  const n = Number(value || 0);
  if (unit === 'seconds') return Math.abs(n) < 1 ? `${Math.round(n * 1000)}ms` : `${trim(n, 1)}s`;
  if (unit === 'percent') return `${trim(n, 0)}%`;
  if (unit === 'rate') return trim(n, 2);
  if (unit === 'bytes') return formatBytes(n, 0);
  return compactCount(n);
}

export function formatScrapeAge(seconds) {
  if (seconds === null || seconds === undefined) return '—';
  const n = Math.max(0, Number(seconds));
  if (!Number.isFinite(n)) return '—';
  if (n < 60) return `${Math.round(n)} 秒前`;
  if (n < 3600) return `${Math.round(n / 60)} 分钟前`;
  if (n < 86400) return `${trim(n / 3600, 1)} 小时前`;
  return `${trim(n / 86400, 1)} 天前`;
}

export function scrapeHealth(seconds) {
  if (seconds === null || seconds === undefined) return { tone: 'muted', label: '未知' };
  const n = Number(seconds);
  if (!Number.isFinite(n)) return { tone: 'muted', label: '未知' };
  if (n <= 60) return { tone: 'green', label: '正常' };
  if (n <= 300) return { tone: 'orange', label: '延迟' };
  return { tone: 'red', label: '异常' };
}

function compactCount(value) {
  const abs = Math.abs(value);
  if (abs >= 1e8) return `${trim(value / 1e8, 1)} 亿`;
  if (abs >= 1e4) return `${trim(value / 1e4, 1)} 万`;
  return trim(value, abs >= 100 ? 0 : 1);
}

function formatBytes(value, digits = 1) {
  const abs = Math.abs(value);
  if (abs >= 1024 * 1024 * 1024) return `${trim(value / (1024 * 1024 * 1024), digits)} GB`;
  if (abs >= 1024 * 1024) return `${trim(value / (1024 * 1024), digits)} MB`;
  if (abs >= 1024) return `${trim(value / 1024, digits)} KB`;
  return `${Math.round(value)} B`;
}

function trim(value, digits) {
  return Number(value.toFixed(digits)).toString();
}
