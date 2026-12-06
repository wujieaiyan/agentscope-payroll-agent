# 对话身份上下文与身份问答规格 v0.1

- 状态：规格待拍板（D1–D6 未确认，未改码）
- 日期：2026-12-03
- 范围：`payroll-common`（协议/上下文/缓存键）、`payroll-agent`（提示词/路由/L0 身份问答）、`payroll-backend`（身份快照与绑定管理）、`payroll-tests`
- 读码基线：仓库 main + 当前未提交工作区（KB/rerank/semantic-routing 的未提交文件不在本规格改动范围）

## 1. 背景与事故结论

2026-12-03 22:49 用户在会话 s=686 中自述「我的名字叫武杰」，当时回答正确（「你好，武杰…」）；23:15 再次问「我是谁」，回答变成「根据您提供的信息，您是工号为 EMP007 的员工」（消息 1644→1645）。同一会话 11-30 曾问「武杰的工资是多少」，助手回答里出现「武杰（EMP007）2026-10 工资核算答复」。

结论：不是"模型不知道名字"，而是三件事同时成立：

1. 22:49 的自述在最近窗口内，23:15 时已被压缩折叠；落库摘要只剩 `"武杰（工号 EMP007"`（10 字），因为它来自工资核算回答，而不是用户自述。
2. 摘要器提示词要求保留"用户关注的员工姓名或工号"，没有区分"提问者"与"核算对象"；摘要接受逻辑只要非空即收，没有结构或长度门槛。
3. 系统没有任何可信身份输入，也没有规则禁止"从员工档案/工资记录推断提问者身份"，模型只能把语义上最接近的人名当成用户。

另有一项此前未发现的事实：s=686 属于账号 `admin`（user_id=1，显示名"系统管理员"），而武杰是另一个账号 `wujie`（user_id=2）的员工档案 EMP007。因此"注入登录名"会得到"系统管理员"，"不注入"会得到"武杰"——两者都不对，产品必须先定义身份语义。

## 2. 目标与非目标

### 2.1 目标

| 编号 | 目标 | 验收口径 |
| --- | --- | --- |
| G1 | 身份问答确定性 | 身份意图全部走确定性路径，0 次模型调用，答案只来源于认证快照 |
| G2 | 身份不被用户文本改写 | 用户自述姓名只能作为称呼，不能改变账号/档案/授权 |
| G3 | 压缩不破坏身份 | 20 轮压缩后身份问答仍 100% 正确（事故回归） |
| G4 | 不跨用户串答 | 同部门同权限双账号交叉问身份，0 次命中他人答案 |
| G5 | 绑定可审计 | 账号↔员工档案的建立/解除 100% 审计，可回溯 |

### 2.2 非目标

- 不接 SSO/LDAP/SCIM（P2）。
- 不改授权模型：绑定员工档案不自动获得 `payroll:read` 或本人工资可见性。
- 不做姓名模糊匹配，不按姓名自动绑定。
- 不自动修复存量会话摘要（修复需人工确认，见 §8.3）。
- 不改 KB、rerank、semantic-routing 的未提交文件。

## 3. 术语与三层身份模型

| 层 | 名称 | 来源 | 可信度 | 用途 |
| --- | --- | --- | --- | --- |
| L1 | 登录身份 Principal | 认证会话（`AuthUser`） | 可信 | 账号、显示名、角色、部门；"你是谁"的第一答案 |
| L2 | 员工档案绑定 Binding | 管理台显式维护 / 未来 HRIS | 可信，可审计 | 账号↔工号；回答"你的工号/档案" |
| L3 | 会话自称 Alias | 用户消息自述 | 不可信 | 仅作称呼偏好（P1），永不参与授权或工资查询 |

身份语义优先级（D1 推荐）：**L1 → L2 → L3**。回答身份问题时先说明账号，再说明档案绑定；没有绑定时明确说"未关联"，绝不猜测。

## 4. 现状证据（读码）

| 编号 | 现状 | 证据 |
| --- | --- | --- |
| S1 | 跨进程只传数字 `user_id`，无显示名/角色/员工绑定 | `payroll-common/.../service/AgentRuntimeClient.java:79-92`；`payroll-agent/.../runtime/InternalTurnController.java:540-549`（`SubmitRequest` 无身份字段） |
| S2 | Web 端从认证取 userId 即止 | `payroll-backend/.../web/ChatSessionController.java:334`、`:353`、`:1192-1194` |
| S3 | 认证模型已有 username/displayName/role/department，但只用于鉴权与页面 | `payroll-common/.../domain/AuthUser.java:7-15` |
| S4 | 账号表与员工表之间没有绑定关系 | `V1__payroll_core.sql:23-34`（`app_users`）、`:86-102`（`employees`）；`V1–V31` 无绑定表 |
| S5 | Agent 答案缓存键不含用户维度 | `ChatSessionController.java:486-493`（`fingerprint(departmentId, permissions)`）；`ProfileMemory.java:186-189`（仅画像非空才追加 `|pu=userId:rev`） |
| S6 | 摘要自由文本、无质量门，且提示词强制保留员工姓名 | `prompts/context-summarizer.md:4-7`；`ConversationContext.java:223-232`；`PayrollChatService.java:2738-2742`（任意非空即接受） |
| S7 | 通用规则无身份条款 | `prompts/general-rules.md:1-5` |
| S8 | 路由只有"你是谁"，没有"我是谁" | `router/fallback-buckets.json:42` |
| S9 | 事故现场 | 消息 1626/1629（22:49 正确）、1644/1645（23:15 错误）；s=686 `context_summary="武杰（工号 EMP007"`、`context_turns=9` |
| S10 | 提示词装配顺序无身份块 | `PayrollChatService.java:1048`（画像）、`:1134`（历史）、`:1139`（续写） |

## 5. 待拍板决策（阻塞实施）

| 编号 | 问题 | 推荐 | 备选与影响 |
| --- | --- | --- | --- |
| D1 | "我是谁"语义 | A+B：先答账号显示名，再答档案绑定；无绑定明确说未关联 | 仅 A 会答"系统管理员"但不回答工号诉求；仅 C 会把自称当身份，不可接受 |
| D2 | 身份如何到 runtime | 协议携带 `identity` 快照（认证边界单一来源），runtime 校验 `user_id` 一致；绑定每轮实时查库后随快照下发 | runtime 按 userId 查库：少改协议，但身份来源分散、CLI 路径不一致 |
| D3 | 绑定基数与入口 | 1:1，管理台「用户管理」维护，权限复用 `user:manage`；P1 再做自助申请 | 1:N 需要主账号概念，P2 |
| D4 | 自称姓名 | P1：存画像 `preferred_name`（来源标记 `USER_CLAIM`），仅用于称呼 | P0 不入库；把自称写进摘要或身份快照均禁止 |
| D5 | 缓存键 | Agent 答案缓存键始终追加 `|u={userId}`；身份 L0 答案不读写缓存 | 仅按部门+权限共享：同部门同权限用户会拿到彼此的名字 |
| D6 | 摘要结构 | 固定四段标题 + 质量门（≥24 字、至少 2 段）；不通过则走既有 `discardOldest` 降级 | 严格 JSON schema：模型服从度风险更高，P2 再评估 |

## 6. 功能需求

### 6.1 P0-1 身份快照协议

**FR-1** Web 在提交轮次前组装身份快照：`user_id`、`username`、`display_name`、`role_code`、`role_name`、`department_id`、`employee_id`、`employee_name`、`employee_department`、`binding_status(ACTIVE/NONE)`、`binding_revision`、`version`（前 11 字段的 SHA-256 前 16 位十六进制）。

**FR-2** `AgentRuntimeClient.submit` 的 JSON 增加 `identity` 对象；`SubmitRequest` 增加同构字段；旧字段与签名方式不变（HMAC 覆盖整个 body，新增字段自动纳入）。

**FR-3** runtime 校验：`identity.user_id == request.user_id`；`identity.version` 重算一致；不满足返回 400 并写审计 `identity.claims.reject`。缺省 `identity` 时降级为旧行为并打点 `identity.claims.missing`（兼容 CLI/旧 Web）。

**FR-4** 快照不得包含密码哈希、权限集合明细、工资、工号以外的人事字段；日志只记录 `user_id`、`binding_status`、`version`。

### 6.2 P0-2 身份问答确定性路径（L0）

**FR-5** 新增身份意图词表资源 `payroll-agent/src/main/resources/router/identity-intents.json`，包含触发式（精确/包含）与排除式（含"工资/薪资/社保"等则判为薪酬问题）。归一化：去空白与标点、小写，长度 ≤ 24。

**FR-6** 在 `PayrollChatService.run` 完成问题归一化后、KB 路由（`KbRoutingPolicy.decide`）之前执行 L0：命中身份意图即用快照渲染答案，直接 `events.onText` 并结束本轮，不调用模型、不读写答案缓存、不触发 KB。

**FR-7** 固定答复文案（模板放 `prompts/identity-answer.md`，占位符由 Java 渲染）：
- 已绑定：你是{display_name}（账号 {username}，角色 {role_name}）；当前账号关联的员工档案是 {employee_name}（{employee_id}），部门 {employee_department}。
- 未绑定：你是{display_name}（账号 {username}，角色 {role_name}）；当前账号尚未关联员工档案。如需查询本人工资，请联系管理员完成账号与工号绑定。
- 无认证（system）：当前为未启用认证的本地模式，内置管理员没有员工档案绑定。
文案不得出现任何金额、税额、社保公积金或考勤数据。

**FR-8** 身份问答仍写入会话消息（保证历史连贯），但不写摘要事实；身份块每轮由快照重新注入，不依赖摘要正确性。

### 6.3 P0-3 账号↔员工档案绑定

**FR-9** 新增迁移 `V32__account_employee_binding.sql`（唯一新增 DDL 位置）：

```sql
CREATE TABLE account_employee_binding (
    user_id BIGINT NOT NULL PRIMARY KEY,
    employee_id VARCHAR(32) NOT NULL,
    source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    revision BIGINT NOT NULL DEFAULT 1,
    bound_by BIGINT NULL,
    bound_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_binding_employee UNIQUE (employee_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE INDEX idx_binding_employee ON account_employee_binding (employee_id);
```

约定：一账号至多一条、一员工至多绑定一个账号；解除绑定删除行，历史由审计表保留。

**FR-10** 管理接口（四件套齐全，权限复用 `user:manage`，labels 增补）：
- `GET /api/admin/identity/bindings?query=`：按账号/姓名/工号检索，返回 `user_id/username/display_name/employee_id/employee_name/revision`。
- `PUT /api/admin/identity/bindings/{userId}`：body `{employeeId, revision}`；员工不存在、已被他人绑定、revision 冲突返回 409；成功审计 `identity.binding.upsert`。
- `DELETE /api/admin/identity/bindings/{userId}?revision=`：成功审计 `identity.binding.revoke`，revision 冲突 409。

**FR-11** 绑定只影响身份问答与展示，不改变任何权限判定；`PayrollTools.resolveEmployeeId` 的精确匹配与多义报错逻辑保持不变。

### 6.4 P0-4 缓存键与摘要质量门

**FR-12** `PayrollChatService` 构造答案缓存作用域时无条件追加 `"|u=" + userId`（身份 L0 路径本就不进缓存）。命中率变化纳入指标 `answer.cache.scope.user`。

**FR-13** 摘要器提示词改为四段固定结构，禁止身份断言与具体数值：

```
【会话主题】…
【指代映射】用户提到的对象与其指代（如"他"→张三/EMP003）；不写"用户是…"
【未完成事项】…
【输出偏好】…
```

同时删除"必须保留用户关注的员工姓名或工号"中的歧义表述，改为"保留用户查询的对象姓名/工号，并标明这是查询对象，不是提问者"。

**FR-14** `ConversationContext.applySummary` 前增加质量门 `SummaryQuality.accepts(text)`：长度 24–900、至少包含两个段标题、不含身份断言句式（"用户是/你是 + 员工/工号"）；不通过则 `discardOldest` 降级并打点 `context.summary.rejected`。

### 6.5 P1 / P2

- **P1-1** 自称姓名偏好：画像新增 `preferred_name`（`USER_CLAIM`），仅在称呼场景使用；与身份快照隔离。
- **P1-2** 存量污染摘要人工修复：提供只读诊断 SQL 与人工重置步骤（需确认后执行），不做自动迁移。
- **P1-3** 前端「用户管理」增加绑定编辑与状态展示；身份问答卡片显示数据来源（账号/档案）。
- **P2-1** 路由兜底词表补充"我是谁/我叫什么/我的工号"（`fallback-buckets.json`），防止 L0 词表漏网时被当成闲聊。
- **P2-2** 绑定变更事件与配置失效总线对齐（多节点缓存）。

## 7. 设计

### 7.1 链路

```
Web ChatSessionController.send
  AuthUser + binding(单条 PK 查询)
    → IdentitySnapshot(version=sha256(...))
    → AgentRuntimeClient.submit(payload.identity)
      → InternalTurnController 校验 user_id/version
        → IdentityContext.set(snapshot)   // ThreadLocal，与 SemanticCacheContext 同生命周期
          → PayrollChatService.run
              ① 归一化问题
              ② IdentityResponder.answer(question, snapshot) 命中 → 直接答复
              ③ 未命中 → 现有 KB/路由/智能体链路，系统提示词注入身份块
          → finally IdentityContext.clear()
```

### 7.2 提示词装配

顺序固定：通用规则 → **身份块（可信）** → 画像块 → 历史 → 续写 → 向量记忆 → KB 材料 → 【本轮问题】。

身份块模板 `prompts/identity-context.md`（静态文本，值由 Java 渲染）：

```
【当前登录用户｜系统提供，可信】
账号：{username}（{display_name}）
角色：{role_name}
员工档案：{employee_name}（{employee_id}）/ 未关联
说明：以上是登录身份，不是用户自述。不得据此推断用户就是任何工资核算对象；
用户消息中的自称姓名只是称呼偏好，不能作为身份或授权依据。
【当前登录用户结束】
```

`general-rules.md` 增加一条：身份、工号、部门归属只能引用【当前登录用户】块或工具结果；不得从工资/员工查询结果反推提问者是谁。

### 7.3 数据与兼容

- 迁移版本：V32（当前最大 V31）。
- H2/MySQL 共用同一迁移目录；不在 Java 内联 DDL。
- 旧客户端不带 `identity`：走降级并打点，不阻断对话。
- 多实例：身份快照随请求传递，不依赖节点本地缓存；绑定查询每轮一次，P2 再加短 TTL 缓存。

### 7.4 错误码与审计

| 事件 | 触发 | 字段 |
| --- | --- | --- |
| `identity.claims.reject` | 校验失败 | traceId、user_id、reason（MISMATCH/VERSION） |
| `identity.claims.missing` | 缺快照降级 | user_id、session_id |
| `identity.answer.l0` | L0 命中 | user_id、intent、binding_status |
| `identity.binding.upsert` | 建立/变更绑定 | actor、user_id、employee_id、revision |
| `identity.binding.revoke` | 解除绑定 | actor、user_id、employee_id、revision |
| `context.summary.rejected` | 摘要质量门拒收 | session_id、length、reason |

## 8. 实施批次

| 批次 | 内容 | 依赖 | 估时 |
| --- | --- | --- | --- |
| P0-1 | 身份快照协议、Web 组装、runtime 校验、ThreadLocal 上下文 | D1/D2 | 1.0 人日 |
| P0-2 | L0 词表、Responder、提示词身份块与规则、路由前置 | P0-1 | 1.5 人日 |
| P0-3 | V32、绑定仓储/服务、管理接口、审计、labels | D3 | 1.5 人日 |
| P0-4 | 缓存键用户维度、摘要提示词与质量门 | D5/D6 | 1.0 人日 |
| P0-5 | 单测、Web 测试、事故回归、端到端复盘 | 全部 | 1.0 人日 |

合计约 6 人日。P0-1 与 P0-3 可并行；P0-2 必须在 P0-1 之后。

### 8.1 测试清单

| 测试 | 类型 | 断言 |
| --- | --- | --- |
| `IdentityClaimsTest` | 单测 | version 计算稳定；缺字段被拒；不含敏感字段 |
| `IdentityResponderTest` | 单测 | 20 条身份问法全部命中；含"工资"问法不命中；已/未绑定文案正确；不调用模型 |
| `IdentityContextTest` | 单测 | ThreadLocal 设置/清理；并发线程隔离 |
| `IdentityBindingWebTest` | Web | 403/404/409、审计落库、revision 冲突 |
| `IdentityProtocolTest` | 协议 | `user_id` 不一致返回 400；version 篡改返回 400；缺省降级打点 |
| `CacheScopeIdentityTest` | 单测 | 同部门同权限不同 userId 的缓存键不同 |
| `SummaryQualityTest` | 单测 | 短摘要/无段标题/身份断言被拒；合法摘要通过 |
| `IdentityCompressionRegressionTest` | 集成 | 模拟 20 轮对话 + 压缩后问「我是谁」，admin 答"系统管理员"且不出现"EMP007"；wujie 答"武杰（EMP007）" |

### 8.2 端到端复盘脚本（事故复现）

1. 以 `admin` 登录，在任意会话问「武杰的工资是多少」得到核算答复；
2. 插入 20 轮普通对话触发压缩；
3. 问「我是谁」：必须回答"系统管理员（admin）…当前账号尚未关联员工档案"，不得出现"EMP007/武杰"；
4. 在用户管理把 `admin` 绑定到 EMP007 后重问：回答同时包含账号与档案，且仍不暴露工资数据；
5. 以 `wujie` 登录问「我是谁」：回答"武杰（wujie）…员工档案 武杰（EMP007）"；
6. 两账号在同一部门/权限下交叉重新问身份，观察缓存未串答。

### 8.3 存量摘要修复（需确认）

s=686 的 `context_summary` 已被污染。修复方式为人工确认后将该会话摘要重置为空并保留消息原文（压缩会基于最近窗口重建），不做批量自动清洗；执行前备份 `chat_sessions` 对应行。

## 9. 文档回写

- `docs/user-profile-memory-spec.md`：补充 `preferred_name`（P1）与身份快照的边界。
- `docs/architecture.md`：补一张身份链路图（L1/L2/L3）。
- `README` 或 `multi-agent-handoff.md`：记录 `identity` 协议字段与降级行为。

## 10. 风险与回滚

| 风险 | 缓解 |
| --- | --- |
| 模型仍从工资记录推断身份 | L0 覆盖身份意图；提示词仅作第二道防线；回归用例锁定 |
| 绑定数据缺失导致体验落差 | 未绑定文案明确指引；不伪造工号 |
| 摘要模型不遵守四段结构 | 质量门拒收 + 既有 `discardOldest` 降级 + 指标告警 |
| 缓存命中率下降 | 指标观测；P2 可对非个性化意图单独放宽 |
| 协议字段遗漏导致 400 | 缺省快照降级为旧行为并打点，灰度期不阻断 |

回滚：`identity` 字段为可选，关闭 `payroll.identity.enabled=false` 即回到旧链路；V32 表保留不影响旧代码。

## 11. 验收（DoD）

- `mvn -o -q -DskipTests package` 通过。
- §8.1 全部测试通过；全量测试无新增失败。
- §8.2 六步端到端有截图/日志证据；20 轮压缩回归通过。
- 审计事件六类均可在管理台查询。
- 未触碰 KB/rerank/semantic-routing 的未提交文件；文档回写完成。

## 12. 可执行性审计

| 需求 | 落点 | 验证 |
| --- | --- | --- |
| FR-1/2 | `ChatSessionController.send`、`AgentRuntimeClient`、`SubmitRequest` | `IdentityProtocolTest` |
| FR-3/4 | `InternalTurnController.execute`、`IdentityContext` | 同上 + 日志断言 |
| FR-5/6 | `router/identity-intents.json`、`PayrollChatService.run` | `IdentityResponderTest` |
| FR-7 | `prompts/identity-answer.md` | 文案快照测试 |
| FR-8 | 上下文追加路径 + 提示词身份块 | `IdentityCompressionRegressionTest` |
| FR-9/10 | `V32__account_employee_binding.sql`、`IdentityBindingController` | `IdentityBindingWebTest` |
| FR-11 | 不改权限判定；绑定仅只读 | 权限回归用例 |
| FR-12 | `PayrollChatService` 缓存作用域拼接 | `CacheScopeIdentityTest` |
| FR-13/14 | `context-summarizer.md`、`ConversationContext` | `SummaryQualityTest` |
| P1/P2 | 画像/前端/路由词表 | 后续规格批次 |
