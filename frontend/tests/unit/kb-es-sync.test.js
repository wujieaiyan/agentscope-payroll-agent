import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { ElMessage } from 'element-plus';
import OverviewTab from '../../src/kb/views/detail/OverviewTab.vue';

const apiMocks = vi.hoisted(() => ({
  configApi: { current: vi.fn() },
  documentApi: { statusSummary: vi.fn() },
  taskApi: { list: vi.fn() },
  esSyncApi: {
    summary: vi.fn(),
    overview: vi.fn(),
    reconcile: vi.fn(),
    retry: vi.fn(),
  },
}));

vi.mock('../../src/kb/api', () => apiMocks);
vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}));

const SUMMARY = {
  series_id: 7,
  role: 'ADMIN',
  es_enabled: true,
  es_available: true,
  es_sync_enabled: true,
  es_usable: false,
  status_counts: { PENDING: 2, PROCESSING: 1, SYNCED: 10, FAILED: 1 },
  failed_by_type: { PERMANENT: 1, TRANSIENT: 0 },
  pending: 3,
  failed: 1,
  last_synced_at: '2026-12-12T10:00:00Z',
  last_updated_at: '2026-12-12T10:01:00Z',
  next_due_at: '2026-12-12T10:02:00Z',
  last_reconcile_at: '2026-12-12T09:00:00Z',
  failures: [
    {
      series_id: 7,
      document_id: 12,
      failure_type: 'PERMANENT',
      last_error_code: 'ES_PERMANENT',
      last_error: 'bad mapping',
    },
  ],
};

const OVERVIEW = {
  es_enabled: true,
  es_available: true,
  es_sync_enabled: true,
  status_counts: { PENDING: 2, PROCESSING: 1, SYNCED: 10, FAILED: 1 },
  failed_by_type: { PERMANENT: 1, TRANSIENT: 0 },
  pending: 3,
  failed: 1,
  top_failing_series: [
    { series_id: 7, permanent_count: 1, transient_count: 0, failed_count: 1 },
  ],
  last_reconcile_at: '2026-12-12T09:00:00Z',
  reconcile_cursor: 3,
  reconcile_interval_minutes: 10,
  reconcile_max_series: 200,
  retrieval_fallback: { ES_DISABLED: 1, ES_UNAVAILABLE: 2, ES_SYNC_PENDING: 4 },
  failure_samples: [],
};

const ElButtonStub = {
  props: ['disabled', 'loading', 'type', 'size', 'text', 'round'],
  emits: ['click'],
  template:
    '<button :disabled="disabled || loading" @click="$emit(\'click\')"><slot /></button>',
};
const ElTagStub = { template: '<span class="el-tag-stub"><slot /></span>' };
const ElEmptyStub = {
  props: ['description'],
  template: '<div class="el-empty-stub">{{ description }}</div>',
};
const ElAlertStub = {
  props: ['title', 'description', 'type'],
  template: '<div class="el-alert-stub">{{ title }} {{ description }}</div>',
};
const ElTableStub = {
  props: ['data'],
  template:
    '<div class="el-table-stub">{{ JSON.stringify(data || []) }}<slot /></div>',
};
const ElTableColumnStub = { template: '<div />' };
const ElProgressStub = { template: '<div />' };

function mountTab(role = 'ADMIN', seriesId = 7) {
  return mount(OverviewTab, {
    props: { series: { id: seriesId }, role },
    global: {
      directives: { loading: {} },
      stubs: {
        ElButton: ElButtonStub,
        ElTag: ElTagStub,
        ElEmpty: ElEmptyStub,
        ElAlert: ElAlertStub,
        ElTable: ElTableStub,
        ElTableColumn: ElTableColumnStub,
        ElProgress: ElProgressStub,
      },
    },
  });
}

function buttonByText(wrapper, text) {
  return wrapper.findAll('button').find((item) => item.text() === text);
}

function syncCell(wrapper, label) {
  return wrapper
    .findAll('.es-sync-body .es-sync-cell')
    .find((cell) => cell.find('span').text() === label);
}

describe('OverviewTab ES 索引同步面板', () => {
  let wrapper;

  beforeEach(() => {
    vi.clearAllMocks();
    apiMocks.configApi.current.mockResolvedValue(null);
    apiMocks.documentApi.statusSummary.mockResolvedValue({ total: 0 });
    apiMocks.taskApi.list.mockResolvedValue({ items: [] });
    apiMocks.esSyncApi.summary.mockResolvedValue(SUMMARY);
    apiMocks.esSyncApi.overview.mockResolvedValue(OVERVIEW);
    apiMocks.esSyncApi.reconcile.mockResolvedValue({ enqueued: 2 });
    apiMocks.esSyncApi.retry.mockResolvedValue({ requeued: 3 });
  });

  afterEach(() => {
    wrapper?.unmount();
    wrapper = null;
  });

  it('ADMIN 看到待同步/失败/毒丸与降级提示，可触发对账和重试并刷新', async () => {
    wrapper = mountTab('ADMIN');
    await flushPromises();

    expect(apiMocks.esSyncApi.summary).toHaveBeenCalledWith(7);
    expect(apiMocks.esSyncApi.overview).toHaveBeenCalledTimes(1);

    expect(syncCell(wrapper, '待同步').text()).toContain('3');
    const failedCell = syncCell(wrapper, '同步失败');
    expect(failedCell.text()).toContain('1');
    expect(failedCell.text()).toContain('永久 1');
    expect(failedCell.text()).toContain('瞬时 0');

    const alert = wrapper.find('.es-sync-body .el-alert-stub');
    expect(alert.exists()).toBe(true);
    expect(alert.text()).toContain('当前该库检索使用本地索引');

    const failureTable = wrapper.find('.es-sync-body .el-table-stub');
    expect(failureTable.exists()).toBe(true);
    expect(failureTable.text()).toContain('ES_PERMANENT');
    expect(failureTable.text()).toContain('"document_id":12');

    const overview = wrapper.find('.es-overview');
    expect(overview.exists()).toBe(true);
    expect(overview.text()).toContain('禁用 1');
    expect(overview.text()).toContain('不可用 2');
    expect(overview.text()).toContain('待同步 4');
    expect(overview.text()).toContain('"series_id":7');

    const reconcileBtn = buttonByText(wrapper, '立即对账');
    const retryBtn = buttonByText(wrapper, '重试失败项');
    expect(reconcileBtn).toBeTruthy();
    expect(retryBtn).toBeTruthy();
    expect(reconcileBtn.attributes('disabled')).toBeUndefined();
    expect(retryBtn.attributes('disabled')).toBeUndefined();

    await reconcileBtn.trigger('click');
    await flushPromises();
    expect(apiMocks.esSyncApi.reconcile).toHaveBeenCalledWith(7);
    expect(ElMessage.success).toHaveBeenCalledWith('对账完成，已入队 2 项修复');
    expect(apiMocks.esSyncApi.summary).toHaveBeenCalledTimes(2);
    expect(apiMocks.esSyncApi.overview).toHaveBeenCalledTimes(2);

    await retryBtn.trigger('click');
    await flushPromises();
    expect(apiMocks.esSyncApi.retry).toHaveBeenCalledWith(7);
    expect(ElMessage.success).toHaveBeenCalledWith('已重置 3 条失败记录');
  });

  it('EDITOR 仅可重试失败项，无失败且可用时隐藏告警和失败表', async () => {
    apiMocks.esSyncApi.summary.mockResolvedValue({
      ...SUMMARY,
      es_usable: true,
      failed_by_type: { PERMANENT: 0, TRANSIENT: 0 },
      failed: 0,
      failures: [],
    });
    wrapper = mountTab('EDITOR');
    await flushPromises();

    expect(buttonByText(wrapper, '立即对账')).toBeUndefined();
    const retryBtn = buttonByText(wrapper, '重试失败项');
    expect(retryBtn).toBeTruthy();
    expect(retryBtn.attributes('disabled')).toBeDefined();
    expect(wrapper.find('.es-sync-body .el-alert-stub').exists()).toBe(false);
    expect(wrapper.find('.es-sync-body .el-table-stub').exists()).toBe(false);
  });

  it('READER 不显示运维动作按钮', async () => {
    wrapper = mountTab('READER');
    await flushPromises();

    expect(buttonByText(wrapper, '立即对账')).toBeUndefined();
    expect(buttonByText(wrapper, '重试失败项')).toBeUndefined();
    expect(syncCell(wrapper, '待同步').text()).toContain('3');
  });

  it('补偿未启用时提示未启用并禁用按钮', async () => {
    apiMocks.esSyncApi.summary.mockResolvedValue({
      ...SUMMARY,
      es_enabled: false,
      es_sync_enabled: false,
      es_usable: false,
    });
    wrapper = mountTab('ADMIN');
    await flushPromises();

    const alert = wrapper.find('.es-sync-body .el-alert-stub');
    expect(alert.exists()).toBe(true);
    expect(alert.text()).toContain('索引同步补偿未启用');
    expect(buttonByText(wrapper, '立即对账').attributes('disabled')).toBeDefined();
    expect(buttonByText(wrapper, '重试失败项').attributes('disabled')).toBeDefined();
  });
});
