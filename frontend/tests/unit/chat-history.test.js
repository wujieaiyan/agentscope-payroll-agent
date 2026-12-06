import { describe, it, expect, beforeEach, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ChatHistoryView from '../../src/views/ChatHistoryView.vue';
import { api } from '../../src/api/http';
import { pickInitialSession, splitHighlight } from '../../src/utils/chatSessions';

const routerMock = vi.hoisted(() => ({ push: vi.fn(), replace: vi.fn(), query: {} }));

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: routerMock.query }),
  useRouter: () => ({ push: routerMock.push, replace: routerMock.replace }),
}));
vi.mock('../../src/api/http', () => ({ api: vi.fn() }));

const SESSIONS = [
  {
    id: 7,
    title: '十月工资核算',
    created_at: '2026-10-01T09:30:00',
    updated_at: '2026-10-02T10:00:00',
    message_count: 4,
    last_message: '核算完成',
  },
  {
    id: 8,
    title: '年终奖计税',
    created_at: '2026-09-20T14:05:00',
    updated_at: '2026-09-21T08:00:00',
    message_count: 2,
    last_message: null,
  },
];

const SEARCH_RESULTS = [
  {
    id: 8,
    title: '年终奖计税',
    created_at: '2026-09-20T14:05:00',
    updated_at: '2026-09-21T08:00:00',
    message_count: 2,
    match_count: 1,
    title_matched: true,
    matches: [
      {
        message_id: 31,
        role: 'ASSISTANT',
        snippet: '年终奖单独计税更划算',
        created_at: '2026-09-20T14:06:00',
      },
    ],
  },
];

function mountView() {
  return mount(ChatHistoryView);
}

describe('pickInitialSession', () => {
  it('命中深链会话时选中它', () => {
    expect(pickInitialSession(SESSIONS, '8').id).toBe(8);
  });

  it('深链失效时回落到列表首项', () => {
    expect(pickInitialSession(SESSIONS, '999').id).toBe(7);
    expect(pickInitialSession(SESSIONS, undefined).id).toBe(7);
    expect(pickInitialSession(SESSIONS, 'abc').id).toBe(7);
  });

  it('空列表返回 null', () => {
    expect(pickInitialSession([], '7')).toBeNull();
    expect(pickInitialSession(null, '7')).toBeNull();
  });
});

describe('splitHighlight', () => {
  it('大小写不敏感地切分命中片段', () => {
    expect(splitHighlight('Gross Pay 与 gross pay', 'gross pay')).toEqual([
      { text: 'Gross Pay', hit: true },
      { text: ' 与 ', hit: false },
      { text: 'gross pay', hit: true },
    ]);
  });

  it('空关键词与空文本安全返回', () => {
    expect(splitHighlight('正文', '  ')).toEqual([{ text: '正文', hit: false }]);
    expect(splitHighlight('', '工资')).toEqual([]);
  });
});

describe('ChatHistoryView', () => {
  beforeEach(() => {
    vi.mocked(api).mockReset();
    routerMock.push.mockReset();
    routerMock.replace.mockReset();
    routerMock.query = {};
  });

  it('浏览模式显示主题与创建日期，点击跳转深链', async () => {
    vi.mocked(api).mockResolvedValue(SESSIONS);
    const wrapper = mountView();
    await flushPromises();

    expect(api).toHaveBeenCalledWith('/api/chat/sessions');
    const cards = wrapper.findAll('.chat-history-card');
    expect(cards).toHaveLength(2);
    expect(cards[0].text()).toContain('十月工资核算');
    expect(cards[0].text()).toContain('创建于 2026-10-01 09:30');

    await cards[0].trigger('click');
    expect(routerMock.push).toHaveBeenCalledWith({ path: '/chat', query: { session: '7' } });
  });

  it('输入关键词后防抖搜索，高亮片段并同步地址栏', async () => {
    vi.mocked(api)
      .mockResolvedValueOnce(SESSIONS)
      .mockResolvedValueOnce({ items: SEARCH_RESULTS, has_more: false });
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('input[type="search"]').setValue('年终奖');
    await new Promise((resolve) => setTimeout(resolve, 320));
    await flushPromises();

    expect(api).toHaveBeenLastCalledWith(
      '/api/chat/sessions/search?q=%E5%B9%B4%E7%BB%88%E5%A5%96&limit=20'
    );
    expect(wrapper.find('.chat-history-badge').text()).toBe('标题命中');
    expect(wrapper.find('.chat-history-snippet mark').text()).toBe('年终奖');
    expect(routerMock.replace).toHaveBeenCalledWith({ path: '/chat/history', query: { q: '年终奖' } });
  });

  it('带 q 进入时直接搜索，无需等待防抖', async () => {
    routerMock.query = { q: '年终奖' };
    vi.mocked(api).mockResolvedValue({ items: SEARCH_RESULTS, has_more: false });

    const wrapper = mountView();
    await flushPromises();

    expect(api).toHaveBeenCalledWith(
      '/api/chat/sessions/search?q=%E5%B9%B4%E7%BB%88%E5%A5%96&limit=20'
    );
    expect(wrapper.text()).toContain('找到 1 个匹配会话');
  });

  it('搜索无结果时给出空态', async () => {
    vi.mocked(api).mockResolvedValueOnce(SESSIONS).mockResolvedValueOnce([]);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('input[type="search"]').setValue('不存在的主题');
    await new Promise((resolve) => setTimeout(resolve, 320));
    await flushPromises();

    expect(wrapper.text()).toContain('没有找到包含「不存在的主题」的会话');
  });

  it('无权限时显示 403 提示', async () => {
    vi.mocked(api).mockRejectedValue(Object.assign(new Error('请求失败'), { status: 403 }));
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.text()).toContain('当前账号没有对话权限');
  });
});
