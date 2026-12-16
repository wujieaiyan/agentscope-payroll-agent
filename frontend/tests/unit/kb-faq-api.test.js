import { describe, it, expect, beforeEach, vi } from 'vitest';

const httpMock = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  delete: vi.fn(),
}));

vi.mock('../../src/kb/api/http', () => ({ default: httpMock }));

import { faqApi } from '../../src/kb/api';

describe('faqApi 端点与参数映射', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('列表查询传分页/过滤参数并补齐字段默认值', async () => {
    httpMock.get.mockResolvedValue({
      items: [{ id: 1, question: '年假如何申请？', answer: '在 OA 提交。', status: 'ACTIVE' }],
      total: 1,
      page: 2,
      size: 10,
    });

    const result = await faqApi.list(7, { page: 2, size: 10, keyword: '年假', status: 'ACTIVE' });

    expect(httpMock.get).toHaveBeenCalledWith('/kb/series/7/faqs', {
      params: { page: 2, size: 10, keyword: '年假', status: 'ACTIVE' },
    });
    expect(result.page).toBe(2);
    expect(result.size).toBe(10);
    expect(result.total).toBe(1);
    expect(result.items[0].aliases).toEqual([]);
    expect(result.items[0].effectiveFrom).toBe('');
    expect(result.items[0].effectiveTo).toBe('');
  });

  it('列表缺省分页与空响应回落默认值', async () => {
    httpMock.get.mockResolvedValue(null);

    const result = await faqApi.list(7);

    expect(httpMock.get).toHaveBeenCalledWith('/kb/series/7/faqs', {
      params: { page: 1, size: 20, keyword: undefined, status: undefined },
    });
    expect(result).toEqual({ items: [], total: 0, page: 1, size: 20 });
  });

  it('创建按契约裁剪 payload 并透传静默选项', async () => {
    httpMock.post.mockResolvedValue({ id: 3, question: 'Q', answer: 'A', status: 'ACTIVE' });

    const saved = await faqApi.create(
      7,
      { question: 'Q', answer: 'A', status: 'ACTIVE', effectiveFrom: '', effectiveTo: null },
      { silent: true }
    );

    expect(httpMock.post).toHaveBeenCalledWith(
      '/kb/series/7/faqs',
      {
        question: 'Q',
        answer: 'A',
        status: 'ACTIVE',
        effectiveFrom: null,
        effectiveTo: null,
        aliases: [],
      },
      { silent: true }
    );
    expect(saved.id).toBe(3);
    expect(saved.aliases).toEqual([]);
  });

  it('更新用 revision 作为查询参数并携带日期与别名', async () => {
    httpMock.put.mockResolvedValue({ id: 3, revision: 2 });

    await faqApi.update(
      7,
      3,
      1,
      {
        question: 'Q',
        answer: 'A',
        status: 'DISABLED',
        effectiveFrom: '2026-12-01',
        effectiveTo: '2026-12-31',
        aliases: ['年假'],
      },
      { silent: true }
    );

    expect(httpMock.put).toHaveBeenCalledWith(
      '/kb/series/7/faqs/3',
      {
        question: 'Q',
        answer: 'A',
        status: 'DISABLED',
        effectiveFrom: '2026-12-01',
        effectiveTo: '2026-12-31',
        aliases: ['年假'],
      },
      { silent: true, params: { revision: 1 } }
    );
  });

  it('删除用 revision 作为查询参数', async () => {
    httpMock.delete.mockResolvedValue(null);

    await faqApi.remove(7, 3, 2, { silent: true });

    expect(httpMock.delete).toHaveBeenCalledWith('/kb/series/7/faqs/3', {
      silent: true,
      params: { revision: 2 },
    });
  });
});
