# Agent 管理模块交接说明

## 功能范围

参考智枢"专家智能体广场"，为管理台增加 Agent 定义的管理界面，并支持管理员全局指定薪酬核算使用的智能体：

- 卡片流展示全部智能体：头像、名称、标签、技能数、描述、可见范围、上下架状态、创建人/更新时间
- 顶部筛选：关键字、标签、技能、状态、可见范围
- 新建 / 编辑 / 删除（写操作需要 `agent:manage` 权限码）
- 全局核算智能体：仅公开且已上架的智能体可设；所有会话下一轮对话生效，失效自动回退默认计算专家
- Nacos 未启用时整个页面只读，列表回退为三个内置薪酬角色智能体

## 存储：Nacos 单个 JSON 配置

- dataId: `payroll-agents.json`，group 沿用 `payroll-agent`（见 `NacosSkillSettings`）
- 整份列表作为一个 JSON 数组读写，读路径 TTL 缓存 60s，写入后立即刷新缓存
- 首次写入会把当前完整列表（含内置默认）持久化，之后内置默认不再参与回退
- 配置内容为 `AgentDefinition` 的 camelCase JSON（该类用 `@JsonNaming` 覆盖了全局 SNAKE_CASE）

### 存储来源开关（M5.1）

- `payroll.definitions.source=nacos`（默认）：上述 Nacos 整文档行为不变。
- `payroll.definitions.source=db`：定义落 `agent_definition` 表（Flyway V21 + H2 内联 DDL；
  `id` 主键、`payload_json` 存单条定义、行级 `revision` 递增）。读取走数据库，失败返回 503、
  不回退 Nacos；写入先提交数据库，再 best-effort 发布 `payroll-agents.json`（失败只 WARN，不回滚）。
  管理接口与前端契约不变，仍按 revision 写前重读，不一致返回 409。
- `payroll.definitions.import-from-nacos=true`：仅 db 模式且表为空时启动导入一次，重复执行不产生重复行。

```json
[
  {
    "id": "payroll-calculator",
    "name": "薪酬计算专家",
    "avatar": "🧮",
    "description": "薪酬计算智能体：理解诉求并调用确定性工具完成核算…",
    "tags": ["薪酬", "内置"],
    "skillIds": ["payroll-calculator"],
    "visibility": "PUBLIC",
    "status": "ONLINE",
    "createdBy": "system",
    "createdAt": "2026-11-07T21:40:42.888",
    "updatedAt": "2026-11-07T21:40:42.888"
  }
]
```

全局核算智能体单独存放在 dataId `payroll-agent-settings.json`，group 同为 `payroll-agent`：

```json
{ "calculationAgentId": "agent-1a2b3c4d" }
```

读取带 60s TTL 缓存，管理接口写入后立即刷新；配置缺失或为空时使用 `payroll-calculator`。

## 运行时：按技能选择管线

| 选中的智能体 | 行为 |
| --- | --- |
| 技能含 `payroll-calculator` | 沿用「计算 → 验证 → 核算」三段流水线 |
| 技能不含 `payroll-calculator` | 单智能体模式：可用工具由技能并集决定（计算技能→计算工具，验证技能→验证工具），直接输出最终答复 |
| 未配置 / 已下架 / 已删除 | `NacosAgentRegistry.activeAgent()` 回退内置薪酬计算专家 |

- `PayrollChatService` 每轮通过 `Supplier<AgentDefinition>` 读取配置；`Team.matches()` 比较 id/名称/描述/技能，变化时关闭旧实例并重建
- 单智能体模式仍会注入 `COMMON_RULES`（金额必须来自工具）与 `SKILL_BOOT_RULE`（先加载技能）；提示词正文维护在 `payroll-agent/src/main/resources/prompts/*.md`，由 `PromptLibrary` 加载，文件缺失时启动失败
- 聊天页 `/api/health` 返回 `chat_agent`，工具栏徽标展示当前核算智能体

## 定义漂移检测（P2-2，默认 `notice`）

会话绑定智能体后，智能体的技能/能力/模型/提示词签名会写入 `chat_sessions.agent_definition_sig`（V30）。
每轮开始重算签名并与存量比较，不一致即视为定义漂移，按下表处理（`payroll.chat.definition-drift`）：

| 取值 | 行为 |
| --- | --- |
| `notice`（默认） | 保留会话上下文，路由理由追加「智能体定义已更新，本会话沿用历史上下文」提示 |
| `reset` | 清空该会话上下文摘要与消息窗口后重建，等价于换人对话，并提示已重置 |
| `off` | 不检测，行为与改造前一致 |

- 签名只在变化时写库，首轮观测只记录不判定漂移，避免新会话误报；
- 计数指标 `payroll.agent.definition.drift{mode}`，可据此观察线上定义变更频率；
- 签名来自 `PayrollAgentFactory.agentSignature()`（定义签名 + 模型键），仅对 `agent:` 绑定的会话生效。

## 启动预热（P2-3，默认关闭）

`PAYROLL_AGENT_WARMUP_ENABLED=true` 时，`AgentWarmupRunner` 在应用启动完成后异步（守护线程）为在线单兵智能体
（`status=ONLINE` 且非 `payroll-calculator` 流水线）预建共享 `Team`，首个请求不再承担装配延迟。

- 预热数量 `PAYROLL_AGENT_WARMUP_MAX` 默认 8，代码硬顶 32，避免占满 64 项智能体缓存；
- 预热复用 `PayrollAgentFactory.sharedTeam()`，与在线请求命中同一缓存键，不会重复构建；
- 单个智能体预热失败只记 WARN 并隔离，不影响其余智能体与应用启动；
- 指标 `payroll.agent.warmup{result}` 计数、`payroll.agent.warmup.duration{result}` 计时（`result=ok/error`）。

## 后端结构

| 文件 | 职责 |
| --- | --- |
| `domain/AgentDefinition.java` | 定义记录；`visibility=PUBLIC/PRIVATE`（见「可见范围与写保护」），`status=ONLINE/OFFLINE` |
| `skill/NacosAgentRegistry.java` | 读写 Nacos 配置，内置默认回退；`activeAgent()` / `setActiveAgent()` 管理全局核算智能体 |
| `skill/NacosConfigClient.java` | 新增 `publish` / `remove`，沿用 v1 OpenAPI 与 token 逻辑 |
| `web/AgentAdminController.java` | `/api/admin/agents` 列表/元信息/技能/CRUD/核算智能体，写操作 `@RequirePermission(AGENT_MANAGE)` |
| `agent/PayrollAgentFactory.java` | `createTeam(tools, activeAgent)`：按技能决定三段流水线或单智能体 |
| `service/PayrollChatService.java` | 每轮解析核算智能体，配置变化时重建 Team |
| `support/Permissions.java` | 新增 `agent:manage`（ADMIN 自动拥有；HR/VIEWER 不含） |

接口：

- `GET /api/admin/agents?keyword=&tag=&skillId=&status=&visibility=`
- `GET /api/admin/agents/meta` → `{writable, location, tags, activeAgentId, ownerGuard, viewerAdmin}`
- `GET /api/admin/agents/active` → `{agentId, name, configured}`
- `GET /api/admin/agents/mcp-servers` → `{servers:[{name,transport,allowedTools}], scope}`（不返回 URL/headers）
- `PUT /api/admin/agents/{id}/active` → 设为全局核算智能体（审计 `agent.activate`）
- `GET /api/admin/agents/skills` → 可绑定技能（来自 CompositeSkillRepository）
- `POST /api/admin/agents`、`PUT /api/admin/agents/{id}`、`DELETE /api/admin/agents/{id}`

入参校验：名称必填且 ≤30 字；技能必须存在于技能仓库；标签去重且 ≤12 字；头像空则默认 🤖；
`mcpServers` 必须存在于 `PAYROLL_MCP_SERVERS` 配置（Web 节点未配置该环境变量时只 WARN 并保留声明）。

## 可见范围与写保护

`visibility` 不是管理台的读权限：`agent:manage` 持有者始终能看到全部智能体。它的真实语义是：

- `PUBLIC`：可被团队/流程选角（`TeamCandidateSelector`、`PlanValidator`），可设为全局核算智能体；
- `PRIVATE`：不进选角候选，也不能设为全局核算智能体；写操作受 `payroll.agent.owner-guard` 约束。

属主写保护（G3，默认 `off`）：

| `payroll.agent.owner-guard` | 行为 |
| --- | --- |
| `off`（默认） | 不检查，与改造前一致 |
| `observe` | 非属主改/删/激活/回滚私有智能体时打 WARN 日志并累加 `payroll.agent.access.denied{mode,action}`，仍放行 |
| `enforce` | 同上并返回 403（`仅属主或管理员可…该私有智能体`）；`ADMIN` 始终放行 |

属主取 `createdBy`（用户名）；历史数据属主为空时按「仅 ADMIN 可改」处理。管理台在 `enforce` 下把非属主私有智能体的卡片标为「仅属主可改」，编辑抽屉只读、写按钮置灰。

MCP 作用域（G1，默认 `global`）：

| `payroll.mcp.scope` | 行为 |
| --- | --- |
| `global`（默认） | 所有 MCP 服务对所有智能体可见，`mcpServers` 声明不生效 |
| `declared` | 只有 `mcpServers` 里声明的服务对该智能体可见；未声明的智能体不加载任何 MCP 工具，内置流水线同样不加载 |

Web 与 runtime 节点都要注入同一份 `PAYROLL_MCP_SERVERS`：runtime 用它建立连接，Web 用它校验声明并提供 `/mcp-servers` 下拉。两处不一致时按各自配置运行，`declared` 下以 runtime 为准。

## 提示词覆盖（G2，默认关闭）

classpath 的 `payroll-agent/src/main/resources/prompts/*.md` 始终是基线与默认值；覆盖只在显式开启后生效：

| 配置 | 取值 | 默认 | 作用 |
| --- | --- | --- | --- |
| `payroll.prompt.override.enabled` | `true` / `false` | `false` | 总开关；关闭时运行期只读 classpath，本页只读 |
| `payroll.prompt.override.rollout` | `off` / `all` / `percent:<0-100>` | `off` | 本实例是否加载覆盖快照；`percent` 按 `hash(实例标识, key)` 稳定落桶，刷新时判定一次 |
| `payroll.prompt.override.tunable-keys` | 逗号分隔的提示词键 | 空 | 唯一档位来源；白名单外的键即使库里有覆盖也不生效，也不允许写 |
| `payroll.prompt.override.instance-id` | 实例标识 | 空（回落主机名） | 灰度落桶输入；多实例部署时每实例应不同 |

数据只存差异：`prompt_definition`（键、基线路径与哈希、当前版本指针、revision）与 `prompt_version`（正文追加、内容哈希、变更备注）。
回滚只前移 `current_version_id` 指针；`baseline_hash` 只在首次创建覆盖时记录，用于检测「代码侧基线已变、库里覆盖还在」的漂移（只告警）。

覆盖正文是**整篇替换**，但必须保留基线里的安全锚点段落（当前为 `common-rules` 的 `## 绝对规则`），缺失则保存被拒。
运行期由 `PromptOverrideRefresher` 复用技能目录轮询间隔（`payroll.skill.invalidation.poll-ms`，默认 15s）检测指纹变化并热替换快照，
提示词指纹同时进入智能体缓存签名，快照变化后无需重启。

接口（均需 `prompt:manage`，写操作审计为 `prompt.save` / `prompt.rollback` / `prompt.clear`）：

- `GET /api/prompts` → 目录、开关、灰度与每键是否覆盖/生效/漂移
- `GET /api/prompts/{key}` → 基线与覆盖正文、安全锚点、revision
- `GET /api/prompts/{key}/versions` → 版本时间线
- `PUT /api/prompts/{key}?revision=` → 保存新版本（body: `{body, changeNote}`）
- `POST /api/prompts/{key}/rollback?versionNo=&revision=` → 回滚指针
- `DELETE /api/prompts/{key}?revision=` → 清除覆盖，恢复基线

管理台「平台治理 / 提示词」页：左侧目录（键、覆盖/生效/漂移标记），右侧基线对照、纯文本编辑器与版本时间线；
入口由 `/api/auth/me` 的 `prompt_enabled` 控制，默认关闭时不显示。revision 冲突返回 409，页面提示刷新。

## 前端结构

- Vue 3.5 生产版已放本地：`static/vendor/vue.global.prod.js`（不依赖外网 CDN）
- `static/agents.js`：单个 Options API 组件，挂载到 `#agents-app`；`initAgentsTab()` 由 `app.js` 的 `showTab('agents')` 调用
- `index.html`：新增 `data-tab="agents" data-permission="agent:manage"` 导航按钮与 `#tab-agents` 容器
- 复用 `app.js` 的全局 `api()` / `toast()` / `showError()`；样式追加在 `style.css` 末尾的"Agent 管理"段

## 调试记录（踩过的坑）

1. **Nacos 发布返回 HTTP 500 `invalid dataId: payroll-agents.json,payroll-agents.json`**
   参数同时出现在 query string 和 form body，Nacos 把重复值合并成逗号串。POST 只放 body，DELETE 才走 query。
2. **Vue 页面不加载数据**
   `createApp(App)` 返回应用实例，不暴露组件方法；必须保存 `createApp(App).mount('#agents-app')` 的返回值再调 `reload()`。
3. **admin 突然缺少 agent:manage**
   本机 8080 端口跑着旧代码实例，与测试实例共用 `./data/payroll` H2 库。旧实例启动时会把内置角色权限回写为旧集合（`PayrollDatabase` 的 builtin 角色同步逻辑）。重启新实例即可恢复；正式环境不存在新旧并存问题。
4. **Nacos 未启动时**
   读路径回退内置列表，写操作返回 400"未启用 Nacos…"，前端保存按钮置灰。
5. **控制台中文乱码**
   Git Bash 默认 GBK 显示，接口返回本身是 UTF-8；排查时用 `python -m json.tool` 或浏览器 network 看。

## 本地验证

```bash
# 启动（需先起 Nacos 8848，账号 nacos/nacos；对话链路另需启动 payroll-agent-runtime.jar）
PAYROLL_NACOS_SERVER=http://127.0.0.1:8848 PAYROLL_NACOS_USERNAME=nacos PAYROLL_NACOS_PASSWORD=nacos \
  PAYROLL_WEB_PORT=8091 java -jar payroll-backend/target/payroll-backend-exec.jar

# 登录拿 cookie
curl -c jar.txt -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' http://127.0.0.1:8091/api/auth/login

curl -b jar.txt http://127.0.0.1:8091/api/admin/agents/meta
```

浏览器：`/` → 登录 admin → "Agent 管理" tab → 新建/编辑/筛选；卡片上的"设为核算智能体"写入 `payroll-agent-settings.json`，聊天页工具栏徽标同步显示。

自动化测试（`mvn test`，154 个）：

- `AgentAdminWebTest`：列表/元信息/技能/当前核算智能体可读 + 名称缺失、未知技能返回 400
- `NacosAgentRegistryTest`：核算智能体默认值、写入持久化、下架/删除回退、非法设置拒绝
- `AgentAdminControllerTest`：`agent.activate` 审计、active 返回值
- `DynamicSkillWiringTest`：多技能过滤与"计算技能决定流水线"

## 后续待办

- 调用量/点赞统计：需要埋点表或会话侧计数，二期
- 按会话/按用户选择智能体：当前为管理员配置的全局设置
- Agent 详情页：展示绑定的技能内容、知识库（当前只有技能维度）
