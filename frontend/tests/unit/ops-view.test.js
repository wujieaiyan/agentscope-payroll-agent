import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import OpsView from '../../src/views/admin/OpsView.vue';
import { api } from '../../src/api/http';

vi.mock('../../src/api/http', () => ({ api: vi.fn() }));
vi.mock('../../src/stores/toast', () => ({ toast: vi.fn() }));

const CATALOG = {
  enabled: true,
  source: 'prometheus',
  ranges: ['15m', '1h', '6h', '24h', '7d'],
  refresh_seconds: [30, 60, 300, 0],
  groups: [
    { key: 'overview', title: '总览', description: '' },
    { key: 'chat', title: '对话链路', description: '' },
  ],
  panels: [
    { id: 'ov.readyz', group: 'overview', title: '就绪状态', kind: 'stat', unit: 'bool', available: true },
    { id: 'ov.turns.active', group: 'overview', title: '进行中轮次', kind: 'stat', unit: 'count', available: true },
    { id: 'ov.turn.p95', group: 'overview', title: '轮次耗时 P95', kind: 'stat', unit: 'seconds', available: true },
    { id: 'ov.turn.p95.series', group: 'overview', title: '轮次耗时 P95 趋势', kind: 'series', unit: 'seconds', available: true },
  ],
  instances: [{ instance: 'payroll-1:8100', job: 'payroll-agent', last_scrape_seconds_ago: 12 }],
  modes: ['single', 'cluster'],
};

function stat(id, title, unit, value, status = 'OK') {
  return {
    id,
    group: 'overview',
    title,
    kind: 'stat',
    unit,
    description: '',
    available: true,
    status,
    message: status === 'NO_DATA' ? '当前时间窗无数据' : null,
    series: [],
    value,
  };
}

function seriesPanel(points, status = 'OK') {
  return {
    id: 'ov.turn.p95.series',
    group: 'overview',
    title: '轮次耗时 P95 趋势',
    kind: 'series',
    unit: 'seconds',
    description: '成功轮次的执行段耗时 P95',
    available: true,
    status,
    message: status === 'NO_DATA' ? '当前时间窗无数据' : null,
    series: points.length ? [{ label: 'P95', points }] : [],
    value: null,
  };
}

function panels({ active = 3, empty = false } = {}) {
  const base = Date.parse('2026-12-12T10:00:00Z');
  const points = empty
    ? []
    : [0, 1, 2, 3].map((index) => ({ ts: base + index * 60_000, value: 0.2 + index * 0.1 }));
  return {
    generated_at: '2026-12-12T10:00:00Z',
    range: '1h',
    step: 60,
    group: 'overview',
    instance: null,
    mode: null,
    panels: [
      stat('ov.readyz', '就绪状态', 'bool', 1),
      stat('ov.turns.active', '进行中轮次', 'count', active, empty ? 'NO_DATA' : 'OK'),
      stat('ov.turn.p95', '轮次耗时 P95', 'seconds', 0.42, empty ? 'NO_DATA' : 'OK'),
      seriesPanel(points, empty ? 'NO_DATA' : 'OK'),
    ],
  };
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const TABS_STUB = {
  props: ['modelValue'],
  emits: ['update:modelValue', 'tabChange'],
  template: '<div class="tabs-stub"><slot /></div>',
};
const TAB_PANE_STUB = { props: ['name', 'label'], template: '<span></span>' };

function mountView() {
  return mount(OpsView, {
    global: { stubs: { ElTabs: TABS_STUB, ElTabPane: TAB_PANE_STUB } },
  });
}

function metricValue(wrapper, label) {
  const card = wrapper.findAll('.metric-card').find((item) => item.text().includes(label));
  return card?.find('.metric-value').text();
}

function buttonByText(wrapper, text) {
  return wrapper.findAll('button').find((item) => item.text() === text);
}

function mockApi(panelResolver) {
  api.mockImplementation((path) => {
    if (path.includes('/catalog')) return Promise.resolve(CATALOG);
    if (path.includes('/instances')) return Promise.resolve(CATALOG.instances);
    return panelResolver();
  });
}

describe('OpsView 运行监控页', () => {
  let wrapper;

  beforeEach(() => {
    api.mockReset();
  });

  afterEach(() => {
    wrapper?.unmount();
    wrapper = null;
    vi.useRealTimers();
  });

  it('正常数据渲染 KPI、图表与实例表', async () => {
    mockApi(() => Promise.resolve(panels()));
    wrapper = mountView();
    await flushPromises();

    expect(wrapper.findAll('.metric-card')).toHaveLength(3);
    expect(metricValue(wrapper, '就绪状态')).toBe('正常');
    expect(metricValue(wrapper, '进行中轮次')).toBe('3');
    expect(metricValue(wrapper, '轮次耗时 P95')).toBe('420 ms');
    expect(wrapper.find('.chart-grid').exists()).toBe(true);
    expect(wrapper.find('.ops-chart svg').exists()).toBe(true);
    expect(wrapper.find('.instance-table').exists()).toBe(true);
    expect(wrapper.text()).toContain('payroll-1:8100');
    expect(wrapper.text()).toContain('数据时间');
  });

  it('空序列显示「当前时间窗无数据」', async () => {
    mockApi(() => Promise.resolve(panels({ empty: true })));
    wrapper = mountView();
    await flushPromises();

    expect(wrapper.text()).toContain('当前时间窗无数据');
    expect(wrapper.find('.ops-chart svg').exists()).toBe(false);
  });

  it('503 显示降级横幅并保留旧数据', async () => {
    let resolver = () => Promise.resolve(panels());
    mockApi(() => resolver());
    wrapper = mountView();
    await flushPromises();
    expect(metricValue(wrapper, '轮次耗时 P95')).toBe('420 ms');

    resolver = () => Promise.reject(Object.assign(new Error('监控数据源暂不可用'), { status: 503 }));
    await buttonByText(wrapper, '刷新').trigger('click');
    await flushPromises();

    expect(wrapper.find('.stale-banner').exists()).toBe(true);
    expect(wrapper.text()).toContain('监控数据源暂不可用');
    expect(wrapper.text()).toContain('展示上次成功数据');
    expect(wrapper.find('.error-state').exists()).toBe(false);
    expect(metricValue(wrapper, '轮次耗时 P95')).toBe('420 ms');
  });

  it('无缓存时 503 显示「监控数据源不可用」并提供重试', async () => {
    mockApi(() =>
      Promise.reject(Object.assign(new Error('监控数据源暂不可用'), { status: 503 }))
    );
    wrapper = mountView();
    await flushPromises();

    const card = wrapper.find('.error-state');
    expect(card.exists()).toBe(true);
    expect(card.text()).toContain('监控数据源不可用');
    expect(card.text()).toContain('监控数据源暂不可用，请稍后重试。');
    expect(buttonByText(wrapper, '重新加载')).toBeTruthy();
  });

  it('403 显示权限码提示', async () => {
    api.mockRejectedValue(Object.assign(new Error('Forbidden'), { status: 403 }));
    wrapper = mountView();
    await flushPromises();

    expect(wrapper.text()).toContain('没有查看监控数据的权限（ops:read）');
    expect(wrapper.find('.error-state').exists()).toBe(true);
  });

  it('切换范围后请求参数正确，过期响应被丢弃', async () => {
    const first = deferred();
    const second = deferred();
    let panelsCalls = 0;
    api.mockImplementation((path) => {
      if (path.includes('/catalog')) return Promise.resolve(CATALOG);
      if (path.includes('/instances')) return Promise.resolve(CATALOG.instances);
      panelsCalls += 1;
      return panelsCalls === 1 ? first.promise : second.promise;
    });

    wrapper = mountView();
    await flushPromises();

    await wrapper.findAll('.seg-btn').find((item) => item.text() === '15 分钟').trigger('click');
    await flushPromises();

    const urls = api.mock.calls.map((call) => call[0]).filter((path) => path.includes('/api/ops/metrics/panels'));
    expect(urls).toHaveLength(2);
    expect(urls[0]).toContain('range=1h');
    expect(urls[1]).toContain('range=15m');

    second.resolve(panels({ active: 7 }));
    await flushPromises();
    expect(metricValue(wrapper, '进行中轮次')).toBe('7');

    first.resolve(panels({ active: 9 }));
    await flushPromises();
    expect(metricValue(wrapper, '进行中轮次')).toBe('7');
  });
});
