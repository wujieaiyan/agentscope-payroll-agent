<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { api } from '../api/http';
import { splitHighlight } from '../utils/chatSessions';

const route = useRoute();
const router = useRouter();

const keyword = ref(String(route.query.q || ''));
const sessions = ref([]);
const results = ref([]);
const hasMore = ref(false);
const loading = ref(false);
const error = ref('');
const searchMode = ref(false);

const trimmed = computed(() => keyword.value.trim());
const visibleItems = computed(() => (searchMode.value ? results.value : sessions.value));
const countLabel = computed(() =>
  searchMode.value
    ? `找到 ${results.value.length} 个匹配会话`
    : `共 ${sessions.value.length} 个会话`
);
const emptyLabel = computed(() =>
  searchMode.value
    ? `没有找到包含「${trimmed.value}」的会话，换一个关键词试试。`
    : '还没有会话，返回对话开始第一次提问。'
);
const ROLE_LABELS = { USER: '我', ASSISTANT: '助手' };
const DEBOUNCE_MS = 300;

let debounceTimer = null;
let requestSeq = 0;

function formatDate(value) {
  if (!value) return '—';
  return String(value).replace('T', ' ').slice(0, 16);
}

function roleLabel(role) {
  return ROLE_LABELS[role] || role || '';
}

async function loadBrowse() {
  const seq = ++requestSeq;
  loading.value = true;
  error.value = '';
  searchMode.value = false;
  hasMore.value = false;
  try {
    const data = await api('/api/chat/sessions');
    if (seq !== requestSeq) return;
    sessions.value = data || [];
  } catch (err) {
    if (seq !== requestSeq) return;
    sessions.value = [];
    error.value = err.status === 403 ? '当前账号没有对话权限。' : err.message;
  } finally {
    if (seq === requestSeq) loading.value = false;
  }
}

async function runSearch(value) {
  const seq = ++requestSeq;
  loading.value = true;
  error.value = '';
  searchMode.value = true;
  try {
    const data = (await api(
      `/api/chat/sessions/search?q=${encodeURIComponent(value)}&limit=20`
    )) || {};
    if (seq !== requestSeq) return;
    results.value = data.items || [];
    hasMore.value = Boolean(data.has_more);
  } catch (err) {
    if (seq !== requestSeq) return;
    results.value = [];
    hasMore.value = false;
    error.value = err.status === 403 ? '当前账号没有对话权限。' : err.message;
  } finally {
    if (seq === requestSeq) loading.value = false;
  }
}

function execute(value) {
  const next = String(value ?? '').trim();
  syncQuery(next);
  if (next) {
    return runSearch(next);
  }
  results.value = [];
  return loadBrowse();
}

function syncQuery(value) {
  const current = String(route.query.q || '');
  if (current === value) return;
  router.replace({ path: '/chat/history', query: value ? { q: value } : {} });
}

function schedule(value) {
  if (debounceTimer) window.clearTimeout(debounceTimer);
  debounceTimer = window.setTimeout(() => {
    debounceTimer = null;
    execute(value);
  }, DEBOUNCE_MS);
}

function clearKeyword() {
  keyword.value = '';
  if (debounceTimer) window.clearTimeout(debounceTimer);
  debounceTimer = null;
  execute('');
}

function retry() {
  execute(trimmed.value);
}

function openSession(id) {
  router.push({ path: '/chat', query: { session: String(id) } });
}

function backToChat() {
  router.push('/chat');
}

watch(keyword, (value) => schedule(value));

onMounted(() => {
  if (trimmed.value) {
    runSearch(trimmed.value);
  } else {
    loadBrowse();
  }
});

onBeforeUnmount(() => {
  if (debounceTimer) window.clearTimeout(debounceTimer);
  requestSeq += 1;
});
</script>

<template>
  <div class="page chat-history-page">
    <div class="page-head">
      <div>
        <h2>全部对话</h2>
        <p>按主题与创建时间浏览，输入关键词可搜索标题与对话内容并直接定位。</p>
      </div>
      <button class="ghost sm" @click="backToChat">返回对话</button>
    </div>

    <div class="chat-history-search">
      <input
        v-model="keyword"
        type="search"
        maxlength="64"
        placeholder="搜索对话标题或内容，例如：年终奖计税"
        aria-label="搜索对话"
      />
      <button v-if="keyword" class="ghost sm" @click="clearKeyword">清空</button>
    </div>

    <div v-if="loading" class="chat-history-state">正在加载…</div>

    <div v-else-if="error" class="chat-history-state error">
      <p>{{ error }}</p>
      <button class="ghost sm" @click="retry">重试</button>
    </div>

    <template v-else>
      <div v-if="visibleItems.length" class="chat-history-count">
        {{ countLabel }}
        <template v-if="searchMode && hasMore">（仅显示前 20 条，输入更精确的关键词可缩小范围）</template>
      </div>
      <div v-else class="chat-history-state">{{ emptyLabel }}</div>
      <div v-if="visibleItems.length" class="chat-history-list">
        <article
          v-for="item in visibleItems"
          :key="item.id"
          class="chat-history-card"
          tabindex="0"
          role="button"
          @click="openSession(item.id)"
          @keydown.enter.prevent="openSession(item.id)"
        >
          <div class="chat-history-title">
            {{ item.title || '未命名会话' }}
            <span v-if="searchMode && item.title_matched" class="chat-history-badge">标题命中</span>
          </div>
          <div class="chat-history-meta">
            <span>创建于 {{ formatDate(item.created_at) }}</span>
            <span>更新于 {{ formatDate(item.updated_at) }}</span>
            <span>{{ item.message_count || 0 }} 条消息</span>
            <span v-if="searchMode">{{ item.match_count || 0 }} 处内容命中</span>
          </div>
          <div v-if="searchMode && item.matches && item.matches.length" class="chat-history-snippets">
            <p
              v-for="match in item.matches"
              :key="match.message_id"
              class="chat-history-snippet"
            >
              <span class="chat-history-role">{{ roleLabel(match.role) }}</span>
              <span
                v-for="(segment, index) in splitHighlight(match.snippet, trimmed)"
                :key="index"
              ><mark v-if="segment.hit">{{ segment.text }}</mark><template v-else>{{ segment.text }}</template></span>
            </p>
          </div>
          <div v-else-if="searchMode" class="chat-history-snippet muted">仅在标题中命中，打开会话查看详情。</div>
          <div v-else-if="item.last_message" class="chat-history-snippet muted">
            {{ item.last_message }}
          </div>
        </article>
      </div>
    </template>
  </div>
</template>
