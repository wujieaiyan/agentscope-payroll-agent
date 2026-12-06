# 对话列表与内容检索规格 v0.1

- 状态：已实施（2026-12-05，D1–D5 按推荐确认并落地；验证证据见 §13）
- 日期：2026-12-05
- 范围：`frontend`（ChatView、新增 ChatHistoryView、路由与样式）、`payroll-common`（检索结果模型、`H2ChatStore`、`ChatSessionManager`）、`payroll-backend`（`ChatSessionController`）、`payroll-tests`、前端单测
- 读码基线：仓库 main + 当前未提交工作区；身份上下文、KB、rerank、用量看板的未提交改动不在本规格范围

## 1. 背景与问题

对话页左侧已有会话栏，但只解决"在会话之间切换"：列表最多展示标题、末条消息、消息数与更新时间，没有创建日期，也不能按内容查找。会话一多，用户只能滚动回忆标题，历史答案无法复用。

需求原文：对话模块增加列表界面，在右侧增加一个"全部对话"入口，点击进入对话列表页，显示主题与创建日期，并可按对话内容搜索定位到会话。

### 1.1 产品判断（PM 视角）

- 这是**发现与复用**能力，不是新对话能力：成功标准是"用户能在 2 步内找回一条旧答案"，因此列表页必须同时支持浏览与检索，不能只做搜索框。
- 不与左栏重复：左栏用于"当前会话切换"，列表页用于"跨会话查找"；左栏在 ≤900px 时整栏隐藏（`frontend/src/styles.css:955-956`），右入口同时承担窄屏下的唯一历史入口。
- 本期不做语义检索、不做跨用户检索、不做附件正文检索。检索结果只属于本人，这是数据隔离底线。

## 2. 目标与非目标

### 2.1 目标

| 编号 | 目标 | 验收口径 |
| --- | --- | --- |
| G1 | 右侧可进入列表页 | 对话页右侧常驻"全部对话"，点击进入 `/chat/history`，窄屏（≤900px）同样可见可用 |
| G2 | 列表可浏览 | 列表展示主题、创建日期、最近活跃、消息数；无关键词时按最近活跃倒序 |
| G3 | 可按内容定位 | 输入关键词后命中标题或消息内容，展示命中片段与条数，点击打开对应会话 |
| G4 | 严格隔离 | 任意关键词下只返回当前登录用户的会话，双账号交叉检索 0 条他人数据 |
| G5 | 状态完整 | 首载/空/无结果/失败/401/403 均有明确 UI，失败可重试，不把 403 显示成空列表 |

### 2.2 非目标

- 不做语义/向量检索，不做关键词高亮排序打分（P1 视性能再评估）。
- 不检索工具调用 JSON、路由快照、引用快照、附件正文；不检索 `ERROR` 消息。
- 不做跨用户、管理员全局检索（如未来需要，单独权限码与审计）。
- 不新增数据库迁移；本期只读，不改表结构。
- 不做搜索结果分页以外的归档/批量删除。

## 3. 现状证据（读码）

| 编号 | 现状 | 证据 |
| --- | --- | --- |
| E1 | 左侧会话栏已存在，显示标题/末条/条数/更新时间，无创建日期、无搜索 | `frontend/src/views/ChatView.vue:2146-2187` |
| E2 | 左栏在 ≤900px 隐藏 | `frontend/src/styles.css:948`、`:955-956` |
| E3 | 右侧仅有问题定位导航，且仅在问题数 >1 时出现 | `frontend/src/views/ChatView.vue:2836-2847`；样式 `frontend/src/styles.css:511-570` |
| E4 | 会话列表接口返回 `created_at`/`updated_at`/`message_count`/`last_message`，按 `updated_at DESC` | `payroll-backend/.../web/ChatSessionController.java:138-140`；`payroll-common/.../service/ChatSessionManager.java:459-461`；`payroll-common/.../db/H2ChatStore.java:37-44`、`:80-83` |
| E5 | 会话模型已含创建时间 | `payroll-common/.../domain/ChatSession.java:6-12` |
| E6 | 表与索引：`chat_sessions(user_id,updated_at)`、`chat_messages(session_id,message_id)`、两者 `created_at` 索引 | `payroll-common/src/main/resources/db/migration/common/V1__payroll_core.sql:36-59`；`V23__perf_indexes_and_retention.sql:5-7` |
| E7 | 全仓没有任何消息内容检索（无 `content LIKE` / 全文索引 / ES 会话索引） | 代码检索 `LOWER(.*content`、`content.*LIKE` 均无结果 |
| E8 | 对话接口以类级 `chat:use` 鉴权，按 `userId(request)` 隔离 | `ChatSessionController.java:69`、`:1221-1223` |
| E9 | ChatView 不读路由 query，进入时总是选中第一个会话或新建 | `ChatView.vue:2`（无 `useRoute`）、`:2110-2126` |
| E10 | 对话数据同时跑 H2(MODE=MySQL) 与 MySQL 8.0，存储层为原生 JDBC | `docker/docker-compose.yml:76`；`H2ChatStore.java` 全量 JDBC |

## 4. 待拍板决策

| 编号 | 问题 | 推荐 | 备选与影响 |
| --- | --- | --- | --- |
| D1 | 入口形态 | A：对话主区右缘常驻胶囊入口（文案"全部对话"），`/chat/history` | B：放进聊天头部动作区（导出/重置旁），改动最小但对"右侧"要求不明显；C：全局侧边栏新增菜单，会被当成第五个业务模块，不推荐 |
| D2 | 检索实现 | A：按用户范围内 SQL `LIKE`（转义后），单次最多 20 个会话、每会话 2 条片段 | B：MySQL `FULLTEXT`（H2 不兼容，双库分裂）；C：ES 索引会话消息（需新索引、同步链路，本期过重）。触发升级条件：单用户 >5 万条消息或 p95 >300ms |
| D3 | 检索范围 | A：标题 + `USER`/`ASSISTANT` 正文；不含工具 JSON/引用/附件/`ERROR` | B：仅正文（标题命中会让用户困惑）；C：含附件正文（需解析结果索引，P2） |
| D4 | 定位深度 | P0：打开会话；P1：`/chat?session=<id>&message=<messageId>` 滚动定位并高亮片段 | 只做会话级无法直接看到命中句，但实现风险最低；消息级需要 ChatView 增加滚动与高亮 |
| D5 | 排序与分页 | 浏览与搜索都按 `updated_at DESC`；`limit` 默认 20、最大 50；结果超过上限返回 `has_more` | 相关度排序（命中次数/新旧加权）没有稳定口径，P1 再评估 |

D1–D5 已按推荐确认（2026-12-05）：D1-A 右侧胶囊入口、D2-A SQL `LIKE`、D3-A 标题+USER/ASSISTANT 正文、D4-P0 会话级深链、D5 `updated_at DESC` + limit 20/50 + `has_more`。实现与原推荐的唯一偏差：`LIKE` 转义符由 `\` 改为 `!`（MySQL 字符串字面量中反斜杠本身是转义符，`ESCAPE '\'` 在双库下不稳定），见 §6.3。

## 5. 功能需求

### 5.1 P0-1 右侧入口

**FR-1** 对话主区（`.chat-main`）右侧增加常驻 `<router-link>` 入口，文案"全部对话"，`title="查看全部对话"`，点击进入 `/chat/history`（`ChatView.vue:2214`）。

**FR-2** 样式位于 `.chat-main` 内绝对定位：`right: 10px; top: 62px; z-index: 7`，胶囊形（`border-radius: 999px`）、白底浅阴影；不遮挡输入区，不与 `.question-rail`（垂直居中）重叠。实现中 z-index 取 7（高于问题导航），确保消息较多时仍可点击。

**FR-3** 宽度 ≤900px 时入口保留（此时左栏隐藏，它是唯一历史入口），文案不折叠；`title` 提供悬停提示，原生链接可键盘聚焦。

### 5.2 P0-2 列表页

**FR-4** 新增路由 `/chat/history`（name `chat-history`，title `全部对话`），组件 `frontend/src/views/ChatHistoryView.vue`，渲染在 `AppLayout` 内容区。

**FR-5** 顶部：返回对话按钮、标题"全部对话"、会话总数；下方为搜索框（占位"搜索标题或对话内容"）与清空按钮。

**FR-6** 无关键词（浏览态）调用现有 `GET /api/chat/sessions`，每行展示：
- 主题（空标题显示"未命名会话"）；
- **创建日期** `YYYY-MM-DD`（必需项）；
- 最近活跃时间 `YYYY-MM-DD HH:mm`、消息数；
- 末条消息摘要（单行截断）。

**FR-7** 有返回值时展示"命中 N 条"徽标；标题命中但正文未命中时展示"标题命中"，不显示空片段。

**FR-8** 空态分两种：浏览态"还没有对话，去对话页新建一个"；搜索态"没有找到与「关键词」相关的对话"。错误态展示消息与"重试"按钮；401 由 `api()` 统一跳登录；403 显示"没有对话使用权限"。

**FR-9** 行点击或"打开"按钮跳转 `/chat?session=<id>`；P1 追加 `&message=<messageId>`。

### 5.3 P0-3 内容检索

**FR-10** 搜索框输入 300ms 防抖；回车立即搜索；清空恢复浏览态。关键词去首尾空白，长度 1–64；空串不发请求。

**FR-11** 关键词同步到地址栏 `/chat/history?q=<kw>`，刷新与回退保持搜索态。

**FR-12** 请求竞态保护：单调递增 `requestSeq`，只有最新请求可写结果与关 loading（沿用用量看板做法）。

**FR-13** 结果片段由后端生成：关键词前后截取、折叠换行、首尾省略号，单条 ≤120 字；前端只做安全高亮（按小写索引切分渲染 `<mark>`，禁止 `v-html`）。

**FR-14** 每个会话最多展示 2 条片段，标注角色"你/助手"与消息时间；片段文本按纯文本渲染（消息可能含 Markdown）。

### 5.4 P0-4 定位回会话

**FR-15** `ChatView` 引入 `useRoute()`；`onMounted` 在 `loadSessions()` 后优先选中 `route.query.session` 指向且属于当前用户的会话，找不到时回退第一个会话，再没有则维持现有新建逻辑。

**FR-16** 会话被删除或不属于当前用户时不得报错或越权打开，静默回退；URL 保留原参数不影响使用。

### 5.5 P1

- P1-1 命中消息级定位：`&message=` 打开后滚动到该消息并闪烁高亮一次；需 `messagesBefore` 反向翻页直到命中消息。
- P1-2 会话切换时同步 URL（`router.replace`），刷新不回到第一个会话。
- P1-3 列表无限滚动/“加载更多”（后端 `before_updated` 游标）。
- P1-4 结果相关度排序或 MySQL FULLTEXT/ES（由 D2 触发条件决定）。
- P1-5 日期区间过滤（最近 7/30 天）。

## 6. 接口契约

### 6.1 检索接口

`GET /api/chat/sessions/search?q=<keyword>&limit=20`

- 鉴权：类级 `@RequirePermission(Permissions.CHAT_USE)`；仅返回 `user_id = 当前用户` 的会话。
- 参数：`q` 必填，trim 后 1–64 字；`limit` 默认 20，夹取 1–50。
- 校验失败抛 `PayrollException`："请输入搜索关键词" / "关键词过长，请控制在 64 字以内"（走 `ApiExceptionHandler`，见 `payroll-common/.../web/ApiExceptionHandler.java:64`）。

响应（全局 snake_case）：

```json
{
  "status": "OK",
  "message": "OK",
  "data": {
    "items": [
      {
        "id": 12,
        "title": "10 月工资核算",
        "created_at": "2026-12-01T09:30:00",
        "updated_at": "2026-12-03T18:12:00",
        "message_count": 18,
        "match_count": 3,
        "title_matched": false,
        "matches": [
          {
            "message_id": 101,
            "role": "USER",
            "snippet": "…9 月工资里武杰的餐补…",
            "created_at": "2026-12-01T09:31:00"
          }
        ]
      }
    ],
    "has_more": false
  }
}
```

- `items` 按 `updated_at DESC, id DESC`；`has_more` 通过多查 1 条判断。
- `matches` 每会话最多 2 条，按 `message_id DESC`；无正文命中时为空数组。

### 6.2 结果模型

新增 `payroll-common/.../domain/ChatSearchResult.java`、`ChatSearchMatch.java` 与 `ChatSearchResponse.java`（record）：

```java
record ChatSearchResult(long id, String title, LocalDateTime createdAt, LocalDateTime updatedAt,
                        int messageCount, int matchCount, boolean titleMatched,
                        List<ChatSearchMatch> matches) {}

record ChatSearchMatch(long messageId, String role, String snippet, LocalDateTime createdAt) {}

record ChatSearchResponse(List<ChatSearchResult> items, boolean hasMore) {
    public ChatSearchResponse { items = items == null ? List.of() : List.copyOf(items); }
}
```

`ChatSessionManager.search` 与 `H2ChatStore.search` 均返回 `ChatSearchResponse`，`has_more` 在存储层判定，避免控制器重复计算。

### 6.3 存储查询（`H2ChatStore.search`）

关键词统一转成小写并按 `!` → `!!`、`%` → `!%`、`_` → `!_` 转义，使用 `LIKE ? ESCAPE '!'`（原推荐 `'\'` 在 MySQL 字符串字面量中需二次转义，跨库不稳定，故改用 `!`）。

```sql
-- 1) 会话级（标题命中或正文命中）
SELECT s.session_id, s.title, s.created_at, s.updated_at,
       (SELECT COUNT(*) FROM chat_messages m
         WHERE m.session_id = s.session_id) AS message_count,
       (SELECT COUNT(*) FROM chat_messages m
         WHERE m.session_id = s.session_id
           AND m.role IN ('USER','ASSISTANT')
           AND LOWER(m.content) LIKE ? ESCAPE '!') AS match_count
FROM chat_sessions s
WHERE s.user_id = ?
  AND (LOWER(s.title) LIKE ? ESCAPE '!'
       OR EXISTS (SELECT 1 FROM chat_messages m
                   WHERE m.session_id = s.session_id
                     AND m.role IN ('USER','ASSISTANT')
                     AND LOWER(m.content) LIKE ? ESCAPE '!'))
ORDER BY s.updated_at DESC, s.session_id DESC
LIMIT ?
```

```sql
-- 2) 片段（MySQL 8.0 / H2 2.x 均支持窗口函数）
SELECT t.message_id, t.session_id, t.role, t.content, t.created_at
FROM (
  SELECT m.message_id, m.session_id, m.role, m.content, m.created_at,
         ROW_NUMBER() OVER (PARTITION BY m.session_id ORDER BY m.message_id DESC) AS rn
  FROM chat_messages m
  WHERE m.session_id IN (?, ...)
    AND m.role IN ('USER','ASSISTANT')
    AND LOWER(m.content) LIKE ? ESCAPE '!'
) t
WHERE t.rn <= 2
ORDER BY t.session_id, t.message_id DESC
```

- 第 2 条仅在第一批有会话 ID 时执行；无 ID 直接跳过。
- `has_more`：第一条 SQL 绑定 `limit + 1`，多出的那条只用于判定存在性，随后裁剪到 `limit`；不再额外发 `COUNT(*)`。
- `title_matched` 在 Java 侧按同一个 pattern 判断（`title.toLowerCase(Locale.ROOT).contains(lower)`），避免再查一次。
- 片段规则：命中位置前 24 字、后 40 字，折叠连续空白，总长 ≤120，首尾加 `…`；大小写不敏感按 `Locale.ROOT`。
- 保持原生 JDBC 写法，与 `H2ChatStore` 其余方法一致，不引入 MyBatis mapper，因而不受 `MapperSqlGuardTest` 的 `SELECT *` 等约束。

## 7. 前端设计

### 7.1 路由

```js
{ path: 'chat/history', name: 'chat-history',
  component: () => import('../views/ChatHistoryView.vue'),
  meta: { title: '全部对话' } }
```

不加入 `meta.menu`，避免出现在业务侧边栏；`AppLayout` 的"对话"导航保持现有高亮规则。

### 7.2 ChatView 改动

- `<script setup>` 增加 `import { useRoute } from 'vue-router'` 与 `const route = useRoute()`。
- `onMounted` 在 `loadSessions()` 之后调用 `pickInitialSession(sessions.value, route.query.session)`：命中 → 选中；否则第一个会话 → 选中；否则新建。
- 模板 `.chat-main` 内、`</header>` 之后新增 `<router-link class="chat-side-rail">`，指向 `{ name: 'chat-history' }`。
- 样式加到 `frontend/src/styles.css` 的 chat 段落，新增 `.chat-side-rail`；≤900px 不隐藏（左栏已隐藏，它是唯一入口）。

### 7.3 ChatHistoryView

- 数据：`sessions`（浏览）、`results`（搜索）、`keyword`、`loading`、`error`、`requestSeq`、`hasMore`。
- 浏览态直接使用 `GET /api/chat/sessions` 的返回；不在前端二次排序（后端已按 `updated_at`）。
- 搜索态调用 `/api/chat/sessions/search`；`keyword.trim()` 为空则清空结果并回到浏览态。
- 行结构：左侧主题与片段，右侧"命中 N 条"+创建/活跃时间+打开箭头；整行 `role="button"` 或 `<router-link>`，支持 Enter。
- 高亮函数：`splitHighlight(text, keyword)`（`frontend/src/utils/chatSessions.js`）返回 `{text, hit}[]`，模板用 `<mark v-if="part.hit">`，不拼 HTML。
- 时间：检索结果使用 `created_at` 的日期；浏览态使用 `created_at` + `updated_at`；统一本地时间字符串，不做时区换算（与现有页面一致）。

## 8. 性能、安全与兼容

- 数据隔离：SQL 首条件 `s.user_id = ?`，片段查询的会话 ID 来自第一步结果；不存在按 ID 直查会话的分支。
- 查询上限：关键词 ≤64 字、结果 ≤50 会话、片段 ≤100 条；防止一次搜索拉全库。
- LIKE 转义：`!` → `!!`、`%` → `!%`、`_` → `!_`，并显式 `ESCAPE '!'`；H2 与 MySQL 行为一致（避免反斜杠在 MySQL 字面量中的二次转义陷阱）。
- 性能基线：单用户 1 万条消息内目标 p95 ≤300ms；超过或会话数 >500 时执行 D2 升级评估。
- 限流：前端 300ms 防抖 + 单飞（新请求取消旧结果写入）；后端不新增限流，沿用登录会话。
- 兼容：无 DDL、无 Flyway、无 MyBatis 变更；H2 与 MySQL 8.0 同步支持。
- 日志：不打印关键词与片段内容；仅在 debug 级别记录命中会话数。

## 9. 实施批次与文件清单

### 批次 1（P0 后端）

| 文件 | 改动 |
| --- | --- |
| `payroll-common/.../domain/ChatSearchResult.java` | 新增结果 record |
| `payroll-common/.../domain/ChatSearchMatch.java` | 新增片段 record |
| `payroll-common/.../domain/ChatSearchResponse.java` | 新增 `{items, has_more}` 包装 record |
| `payroll-common/.../db/H2ChatStore.java` | 新增 `ChatSearchResponse search(long userId, String keyword, int limit)`、`!` 转义、`limit+1` 判定 `has_more`、片段截取 |
| `payroll-common/.../service/ChatSessionManager.java` | 新增 `ChatSearchResponse search(...)`，委托 `store.search(...)`，参数校验（trim、≤64 字、limit 夹取 1–50） |
| `payroll-backend/.../web/ChatSessionController.java` | 新增 `@GetMapping("/search")`（`q`、`limit`，默认 20） |
| `payroll-tests/.../ChatSearchWebTest.java` | 新增集成测试（401、隔离、标题/正文命中、limit 夹取、空结果、`has_more`） |
| `payroll-tests/.../db/H2ChatStoreSearchTest.java` | 新增存储测试（转义、片段、排序、`has_more` 上限） |

### 批次 2（P0 前端）

| 文件 | 改动 |
| --- | --- |
| `frontend/src/views/ChatHistoryView.vue` | 新增列表页与搜索 |
| `frontend/src/router/index.js` | 新增 `/chat/history` |
| `frontend/src/views/ChatView.vue` | 右侧入口 + `?session=` 深链 |
| `frontend/src/styles.css` | `.chat-side-rail` 与列表页样式（或页面 scoped） |
| `frontend/tests/unit/chat-history.test.js` | 浏览、搜索、空/错、深链目标 |
| `frontend/src/utils/chatSessions.js` | 提取 `pickInitialSession(sessions, querySession)` 便于单测 |

### 批次 3（验证与文档）

`mvn -o -q -DskipTests package`、定向测试、`npm run test`、`npm run build`、浏览器双账号验收；README 接口表补一行 `/api/chat/sessions/search`。

## 10. 测试清单

| 编号 | 场景 | 预期 |
| --- | --- | --- |
| T1 | 匿名访问检索接口 | 401 |
| T2 | 用户 A 搜索用户 B 独有关键词 | `items` 为空，不泄露标题/片段 |
| T3 | 标题命中、正文未命中 | `title_matched=true`、`matches=[]`、`match_count=0` |
| T4 | 正文多次命中 | `match_count` 准确，`matches` ≤2 条且含关键词 |
| T5 | 关键词含 `!`/`%`/`_` | 只按字面匹配，不放大结果 |
| T6 | `q` 空白 / 超过 64 字 | 400 + 中文可读消息 |
| T7 | `limit=999` | 夹取到 50，不报错 |
| T8 | 无关键词浏览 | 列表含 `created_at`，按 `updated_at` 倒序 |
| T9 | `/chat?session=<本人会话>` | 直接选中该会话，不新建 |
| T10 | `/chat?session=<他人/不存在会话>` | 回退第一个会话，无报错、无越权 |
| T11 | 列表页首载/空/错误重试/403 | 四种 UI 区分，错误可重试 |
| T12 | 连续快速输入 | 仅最后一次结果生效 |
| T13 | 命中数超过 limit | `has_more=true`，只返回 limit 个会话 |

## 11. 文档回写

- README 接口清单增加 `GET /api/chat/sessions/search`（参数、返回、限额）。
- 本规格状态在实施完成后改为"已实施"，并附测试与真机证据。
- 若 D1 选择 B（头部按钮）或 D4 进入 P1，回写对应段落与批次表。

## 12. 风险与回滚

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| LONGTEXT `LIKE` 全表扫描 | 大用户搜索变慢 | 用户范围前置、结果/关键词限额；超阈值升级 D2-B/C |
| 片段含敏感内容 | 界面暴露本人数据（可接受） | 仅本人可见；日志不落片段 |
| 深链会话被删/非本人 | 页面异常 | 回退第一个会话，不提示错误详情 |
| 与左栏功能重叠 | 用户困惑 | 左栏切换、列表页查找；文案与位置区分 |
| 入口遮挡消息 | 阅读受影响 | 顶部固定、宽度 ≤110px、`messages` 已预留右侧 44px |

回滚：前端删除路由与入口、后端删除 `/search` 映射与 store 方法；无数据库变更，回滚零迁移成本。

## 13. 验收（DoD）

- [x] `mvn -o -q -DskipTests package` EXIT=0（2026-12-05 全反应堆离线打包）。
- [x] `ChatSearchWebTest` 3/3、`H2ChatStoreSearchTest` 8/8 全绿（surefire 报告，0 failures / 0 errors）；既有 `ChatSessionControllerTest` 未回归。
- [x] `npm run test` 8 个文件 61/61 通过（含 `chat-history.test.js` 10 条）；`npm run build` EXIT=0。
- [x] 双账号交叉检索：由 `ChatSearchWebTest` 覆盖（alice 搜索 bob 独有关键词返回空），存储/接口层已验证 0 条他人会话。
- [x] README（`/api/chat/sessions/search` 一行）与本规格回写完成。
- [ ] 浏览器真机验收（nginx 8880 + 两账号）：未执行——本次仅做离线构建与自动化测试，未启动本机 Web/runtime/nginx；右侧入口、片段高亮、`?session=` 深链等 UI 行为仍建议上线前真机过一遍。
- [ ] MySQL 8.0 实库检索：未执行——仅 H2(MODE=MySQL) 覆盖；SQL 仅用 `LIKE ... ESCAPE '!'`、`EXISTS`、`ROW_NUMBER()`，语法与 MySQL 8.0 兼容，但未连真库验证执行计划。

## 14. 可执行性审计（自检）

| 检查项 | 结论 | 依据 |
| --- | --- | --- |
| 入口位置是否有现成容器 | 是 | `.chat-main` 为 `position: relative`（`styles.css:484`），可直接绝对定位 |
| 是否与问题导航冲突 | 否 | 问题导航垂直居中（`styles.css:512-513`），入口固定在顶部 `top:62px` |
| 是否必须新增权限码 | 否 | 类级 `chat:use` 已覆盖（`ChatSessionController.java:69`） |
| 是否需要数据库迁移 | 否 | 只读查询，现有索引足够（`V1:47`、`:59`；`V23:6-7`） |
| H2/MySQL 语法是否一致 | 是 | 仅用 `LIKE ... ESCAPE`、`EXISTS`、窗口函数；MySQL 8.0 与 H2 2.x 均支持 |
| 深链是否已有支持 | 否，需改 | ChatView 当前无 `useRoute`（`ChatView.vue:2`、`:2110-2126`） |
| 时间字段是否已返回 | 是 | `ChatSession.createdAt`（`ChatSession.java:7`）、列表 SQL 含 `created_at`（`H2ChatStore.java:39`） |
| 是否存在既有内容检索可复用 | 否 | 全仓无 `content LIKE`/全文索引/ES 会话索引 |
| 测试夹具是否可造数 | 是 | `H2ChatStore.create/append/appendAssistant` 可直接写入（`H2ChatStore.java:54`、`:285`、`:339`） |
| 是否有未拍板项阻塞 | 否 | D1–D5 已于 2026-12-05 确认并实施；`LIKE` 转义符改 `!` 已在 §6.3 记录 |
