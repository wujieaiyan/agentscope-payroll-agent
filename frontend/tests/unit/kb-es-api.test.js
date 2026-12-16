import { describe, it, expect, beforeEach, vi } from 'vitest';

const httpMock = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
}));

vi.mock('../../src/kb/api/http', () => ({ default: httpMock }));

import { esSyncApi } from '../../src/kb/api';

describe('esSyncApi 端点映射', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('按系列查询摘要、触发对账与失败重试', () => {
    esSyncApi.summary(7);
    expect(httpMock.get).toHaveBeenCalledWith('/kb/series/7/es-sync/summary');

    esSyncApi.reconcile(7);
    expect(httpMock.post).toHaveBeenCalledWith('/kb/series/7/es-sync/reconcile');

    esSyncApi.retry(7);
    expect(httpMock.post).toHaveBeenCalledWith('/kb/series/7/es-sync/retry');
  });

  it('全局总览请求静默且不带错误提示', () => {
    esSyncApi.overview();
    expect(httpMock.get).toHaveBeenCalledWith('/kb/es-sync/overview', { silent: true });
  });
});
