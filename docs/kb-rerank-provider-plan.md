# 知识库 RerankProvider 接缝实施方案

- 版本：v1.0
- 日期：2026-11-28
- 状态：已实施（默认 heuristic，TEI 未联调）
- 关联：[rag-accuracy-remediation-spec.md](rag-accuracy-remediation-spec.md)、[semantic-routing-remediation-spec.md](semantic-routing-remediation-spec.md)

## 1. 目标与非目标

### 目标

1. 把重排从 `KbRetrievalService` 的私有启发式抽出为可替换接缝 `RerankProvider`。
2. 默认实现保持今天的启发式行为，**逐字节不变**：不开新配置时全量回归与现状一致。
3. 提供本地 cross-encoder 实现（TEI `/rerank`），失败、超时、熔断时自动回退启发式，不阻断检索。
4. 为后续黄金集评测、影子对比提供确定性入口（同一查询、同一候选、同一输出）。

### 非目标（本方案不做）

- 不修分批 `max` 归一化、阈值语义（属检索 P0，另立任务；但开 TEI 前必须先修）。
- 不做 groundedness / 幻觉门禁（bge 不具备该能力）。
- 不做影子/灰度开关、不做黄金集与指标看板（接缝完成后另立）。
- 不改前端检索配置页、不改库级配置契约。

## 2. 现状与证据

| 事实 | 位置 |
|---|---|
| 融合路径在截断前调用重排 | `KbRetrievalService.java:203-205`，结果限制在 `:222-224` |
| 旧路径在阈值过滤后调用重排（灰度回滚用） | `KbRetrievalService.java:336-338` |
| 当前重排是词覆盖率启发式，非 cross-encoder | `KbRetrievalService.java:998-1026`（`0.7*score + 0.3*coverage + 0.05*title`） |
| `rerankModel` 字段无任何读取方 | `KbConfigModels.java:69`，全仓仅定义与前端回显 |
| 库级开关与 topN 已存在且被校验 | `KbConfigModels.java:68-72`、`KbConfigService.java:355-357` |
| 服务级检索参数用 `@Value` + `application-common.yml` | `KbRetrievalSettings.java:37-62`、`application-common.yml:416-427` |
| HTTP 客户端风格：JDK `HttpClient` + `ObjectMapper` | `KbAnswerService.java:49,76-86` |
| 查询期熔断风格：连续 3 次失败暂停 30s | `KbEmbeddingService.java:34-36,145-152` |
| 重排后分数进入引用 DTO 与管理台，须保持 0..1 | `KbRetrievalService.java:1051` |

两个关键约束：

1. `RetrievalHit.score` 是 0..1 的融合分，直接换成 cross-encoder logit 会让管理台/引用展示失真，因此接缝必须定义**分数映射契约**。
2. 现有重排公式依赖 `hit.score()`（融合分），启发式 Provider 的入参必须带基础分，否则无法保持行为一致。

## 3. 关键决策

| 编号 | 决策 | 理由 | 被放弃的方案 |
|---|---|---|---|
| D1 | Provider 只返回**与候选等长的分数数组**，不返回业务对象 | `ScoredHit` 携带 routes/mergedChunks/parent 等元数据，重排只应改分；避免把私有 record 暴露给 Provider | Provider 直接返回排序后的 `List<ScoredHit>`（耦合、无法复用） |
| D2 | 分数契约：输出 0..1 且**单调于原始相关度**；TEI 发 `raw_scores=true`，客户端做 sigmoid；不做阈值化 | 保持 DTO/展示兼容；sigmoid 是单调变换，排序不受影响；cross-encoder 分数不是校准概率，不能当阈值用 | 直接把 logit 写入 `score`（展示为负数）；或对 TEI 分做 min-max（跨查询不可比） |
| D3 | 默认 `provider=heuristic`，公式逐字迁移；未配置时行为与今天一致 | 风险最低，可先合接缝再谈模型 | 默认直连 TEI（无 TEI 环境直接改变行为） |
| D4 | TEI 失败/超时/熔断 → **回退启发式**并标 `degraded=true`，不重试、不抛异常 | 与“关闭重排/现状”等价，可用性优先；重试会放大尾延迟 | 失败返回融合原序（与现状不同，评测基线会漂移） |
| D5 | 只重排前 `max(max-candidates, resultLimit)` 个候选（默认 20，`resultLimit` 现有上限 20） | 控制批次与延迟；结果窗口一定落在重排前缀内，尾部不参与结果 | 全量候选送模型（延迟不可控，且尾部跨尺度混排） |
| D6 | Provider 是服务级 infra 配置；库级仅保留 `rerankEnabled/rerankTopN` | 模型/地址是部署属性，不应按库配置；避免配置矩阵爆炸 | 库级再加 provider/base-url（每库一份，运维不可控） |
| D7 | 候选文本 = `titlePath + "\n" + content` 截断到 `max-chars`；TEI 侧 `truncate=true` | 让 cross-encoder 看到章节语境；双层截断防请求过大；统计截断率 | 只发 content（丢标题语境）；只靠 TEI 截断（请求体仍可能过大） |
| D8 | `rerankModel` 保留但不再选择实现，诊断里输出真实 `model-id` | 不破坏已存量的配置 JSON 与前端回显 | 删除字段（破坏配置版本兼容） |

## 4. 接口与类结构

新增 5 个类，均放在现有 `io.agentscope.examples.payroll.kb` 包（与该包扁平风格一致），仅 Web 侧使用，不下沉 `payroll-common`。

```java
public interface RerankProvider {

    String name();

    /** 纯函数、不抛异常：不可用/超时在实现内转为 SKIPPED/DEGRADED。 */
    Result rerank(String query, List<Candidate> candidates);

    record Candidate(String chunkId, String titlePath, String content, double baseScore) {}

    enum Status { OK, SKIPPED, DEGRADED }

    record Result(double[] scores, Status status, String detail, long tookMs) {}
}
```

```java
/** 启发式：0.7*baseScore + 0.3*词覆盖 + 0.05*标题包含，逐字迁移自现有 rerank()。 */
final class HeuristicRerankProvider implements RerankProvider {
    public static final String NAME = "heuristic";
}

/** TEI /rerank：一次批量请求，raw_scores=true，客户端 sigmoid。 */
final class TeiRerankProvider implements RerankProvider {
    public static final String NAME = "tei";
}
```

```java
/** 选路、截断、熔断、降级与诊断；KbRetrievalService 唯一依赖。 */
@Service
public class KbRerankService {

    record Outcome(
            double[] scores,      // 与输入候选等长；applied=false 时为空数组
            boolean applied,
            boolean degraded,
            String provider,      // heuristic | tei | tei>heuristic | heuristic(breaker)
            String modelId,
            String reason,
            int truncated,
            long tookMs) {}

    public Outcome rerank(String query, List<RerankProvider.Candidate> candidates);

    // 测试用：注入固定 Provider，绕过 HTTP 与真实配置
    KbRerankService(KbRerankSettings settings, RerankProvider primary) { ... }
}
```

```java
@Component
public class KbRerankSettings {
    // 构造器 @Value 绑定，解析失败在启动期抛 IllegalStateException（fail-fast）
}
```

### 切词复用

`HeuristicRerankProvider` 需要与 `KbRetrievalService.tokens()` 完全一致的分词（CJK 单字 + 相邻二元组 + 拉丁词）：

- 将该方法**逐字**迁移为 `LexicalTokens.retrievalTokens(String)`（`payroll-common`，与现有 `terms/asciiTerms` 并列）；
- `KbRetrievalService.tokens()` 改为一行委托，`tokensCached` 不变；
- 新增等价测试：抽取 20 条中英混合样本，断言迁移前后 token 序列完全一致。

不新建第三套分词实现，避免启发式分数漂移。

## 5. 调用链改动

### 5.1 `KbRetrievalService`

1. 构造器新增 `KbRerankService rerankService`（唯一手工构造点在 `KbRetrievalFusionTest:417-426`，同步更新）。
2. 两处调用改为：

```java
// 融合路径（原 203-205）
if (config.rerankEnabled && !hits.isEmpty()) {
    hits = rerank(query, hits, resultLimit, routeDiagnostics);
}
// 旧路径（原 337-338）；legacy() 增加 resultLimit 参数（唯一调用点 :207）
```

3. 私有 `rerank(...)` 重写为适配层，删除原 998-1026 的评分逻辑：

```java
private List<ScoredHit> rerank(
        String query, List<ScoredHit> hits, int resultLimit, Map<String, Object> diagnostics) {
    int count = Math.min(hits.size(), Math.max(rerankService.maxCandidates(), resultLimit));
    List<RerankProvider.Candidate> candidates = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
        ScoredHit hit = hits.get(i);
        candidates.add(new RerankProvider.Candidate(
                String.valueOf(hit.chunk().id()), hit.chunk().titlePath(), hit.content(), hit.score()));
    }
    KbRerankService.Outcome outcome = rerankService.rerank(query, candidates);
    diagnostics.put("rerankProvider", outcome.provider());
    diagnostics.put("rerankModel", outcome.modelId());
    diagnostics.put("rerankTookMs", outcome.tookMs());
    diagnostics.put("rerankCandidates", count);
    diagnostics.put("rerankTruncated", outcome.truncated());
    diagnostics.put("rerankDegraded", outcome.degraded());
    if (outcome.reason() != null) {
        diagnostics.put("rerankReason", outcome.reason());
    }
    if (!outcome.applied()) {
        return hits;
    }
    List<ScoredHit> rescored = new ArrayList<>(hits.size());
    for (int i = 0; i < hits.size(); i++) {
        ScoredHit hit = hits.get(i);
        double score = i < count ? outcome.scores()[i] : hit.score();
        rescored.add(new ScoredHit(
                hit.chunk(), score, hit.vectorScore(), hit.keywordScore(),
                hit.content(), hit.routes(), hit.routeRanks(), hit.mergedChunks()));
    }
    // 只对重排前缀排序；尾部（i >= count）不会进入结果窗口
    List<ScoredHit> reordered =
            new ArrayList<>(rescored.subList(0, count).stream()
                    .sorted(Comparator.comparingDouble(ScoredHit::score).reversed())
                    .toList());
    reordered.addAll(rescored.subList(count, rescored.size()));
    return reordered;
}
```

4. 原 `rerankModel` 诊断值（如有）改为 `outcome.modelId()`；`diagnostics.put("rerank", config.rerankEnabled)` 保留。
5. `KbRerankService` 暴露 `maxCandidates()`，避免检索层重复读配置。

### 5.2 时序

```
search()
  └─ fuse() ──> hits(融合分, 已按分降序)
       └─ rerankEnabled? ──> KbRerankService.rerank(top N)
            ├─ provider=heuristic ──> HeuristicRerankProvider（纯 CPU）
            ├─ provider=tei ──> TeiRerankProvider ──HTTP──> TEI /rerank
            │        └─ 失败/超时/熔断 ──> HeuristicRerankProvider（degraded）
            └─ 返回分数 ──> 前缀重排 + 尾部拼接
       └─ limit(resultLimit) ──> citations() ──> 注入/回答
```

## 6. 配置

`application-common.yml` 的 `payroll.kb.retrieval` 下新增：

```yaml
      rerank:
        provider: "${PAYROLL_KB_RERANK_PROVIDER:heuristic}"          # heuristic | tei
        base-url: "${PAYROLL_KB_RERANK_URL:http://127.0.0.1:8081}"
        model-id: "${PAYROLL_KB_RERANK_MODEL:BAAI/bge-reranker-v2-m3}"
        timeout-ms: "${PAYROLL_KB_RERANK_TIMEOUT_MS:500}"
        connect-timeout-ms: "${PAYROLL_KB_RERANK_CONNECT_TIMEOUT_MS:200}"
        max-chars: "${PAYROLL_KB_RERANK_MAX_CHARS:1200}"
        max-candidates: "${PAYROLL_KB_RERANK_MAX_CANDIDATES:20}"
        breaker-failures: "${PAYROLL_KB_RERANK_BREAKER_FAILURES:3}"
        breaker-cooldown-seconds: "${PAYROLL_KB_RERANK_BREAKER_COOLDOWN:30}"
```

启动期 fail-fast（`KbRerankSettings` 构造器）：

| 项 | 规则 |
|---|---|
| `provider` | 仅接受 `heuristic` / `tei`（忽略大小写），其它值启动失败 |
| `base-url` | `provider=tei` 时不得为空 |
| `timeout-ms` | `[100, 5000]` |
| `connect-timeout-ms` | `[50, 2000]`，且不大于 `timeout-ms` |
| `max-chars` | `[200, 8000]` |
| `max-candidates` | `[1, 100]` |
| `breaker-failures` | `>= 1` |
| `breaker-cooldown-seconds` | `>= 1` |

`provider=heuristic` 不解析 `base-url`，也不创建 HTTP 客户端。

## 7. TEI 请求契约

```http
POST {base-url}/rerank
Content-Type: application/json

{"query":"年假有多少天","texts":["标题路径\n正文…","…"],"truncate":true,"raw_scores":true}
```

```json
[{"index":0,"score":4.21},{"index":1,"score":-2.08}]
```

- 一次请求包含全部候选，不逐条调用。
- 响应校验：数组、`index` 覆盖 `[0, n)` 且不重复、`score` 为有限数；任一不满足按 `DEGRADED` 处理。
- `raw_scores=true` 取 logit，客户端 `sigmoid(x)` 映射到 0..1（单调，不做阈值）。
- 不重试；`HttpRequest.timeout(timeout-ms)`；`HttpClient` 连接超时 `connect-timeout-ms`。
- 请求体文本：`titlePath`（非空时）+ `\n` + `content`，客户端截断到 `max-chars`，统计截断条数。
- 首次加载模型有冷启动（秒级），**不在应用启动时探活**；部署后先手工 warmup 一次再切流。

## 8. 失败与降级矩阵

| 场景 | 行为 | `provider` 诊断 | `degraded` | 日志 |
|---|---|---|---|---|
| `provider=heuristic` | 启发式打分 | `heuristic` | false | 无额外日志 |
| TEI 正常 | TEI 打分 | `tei` | false | DEBUG 耗时 |
| HTTP 非 2xx | 回启发式 | `tei>heuristic` | true | WARN（熔断计数） |
| 连接失败 / 超时 | 回启发式 | `tei>heuristic` | true | WARN |
| 响应畸形（缺 index/重复/NaN） | 回启发式 | `tei>heuristic` | true | WARN |
| 连续失败达阈值 | 打开熔断 30s；期间直接启发式 | `heuristic(breaker)` | true | WARN（仅状态切换时） |
| 候选为空 | 不调用 | `heuristic` | false | 无 |
| `rerankEnabled=false` | 不进入接缝 | 不写 provider | — | 无 |

任何分支都不得向 `search()` 抛异常。

## 9. 可观测性

诊断字段（随 `RetrievalResult.diagnostics` 返回，管理台检索测试可见）：

`rerankProvider`、`rerankModel`、`rerankTookMs`、`rerankCandidates`、`rerankTruncated`、`rerankDegraded`、`rerankReason`。

现有 INFO 检索完成日志追加 `provider` 与 `rerankTookMs`，不新增每请求日志行。熔断打开/关闭各记一条 WARN。

## 10. 测试计划

新增 `payroll-tests/src/test/java/io/agentscope/examples/payroll/kb/KbRerankServiceTest.java`，用 JDK `com.sun.net.httpserver.HttpServer` 起本地桩（不引新依赖）：

| 用例 | 断言 |
|---|---|
| 启发式公式等价 | 固定候选的分数等于 `min(1, 0.7*base + 0.3*coverage + 0.05*title)`，排序与旧实现一致 |
| 切词迁移等价 | 20 条中英样本迁移前后 token 序列完全相同 |
| TEI 正常 | 返回乱序 logit → 输出按 sigmoid 降序，分数 ∈ (0,1) |
| 请求体 | 一次请求、候选数正确、文本含标题路径、`raw_scores=true` |
| 超时 | 桩 sleep > timeout → `degraded=true`，总耗时不显著超过 timeout，结果仍有序 |
| 500 | 回启发式，`provider=tei>heuristic` |
| 畸形响应 | 缺 index / 重复 index / NaN → 回启发式 |
| 熔断 | 连续 3 次失败后第 4 次不发起 HTTP（桩计数不变），`provider=heuristic(breaker)` |
| 截断 | 超长正文 → 请求文本长度 ≤ `max-chars`，`truncated` 计数正确 |
| 库级开关 | `rerankEnabled=false` 时不调用 Provider、不写 provider 诊断 |
| 集成 | `KbRetrievalFusionTest` 注入反转顺序的桩 Provider → 引用顺序反转、诊断字段齐全 |

`KbRetrievalFusionTest.runSearch` 改为构造真实 `KbRerankService`（heuristic 配置），现有断言不变，作为“默认行为等价”回归。

## 11. 任务拆分

| 任务 | 内容 | 依赖 | 验收 | 人日 |
|---|---|---|---|---|
| T1 | 切词迁移到 `LexicalTokens.retrievalTokens` + 等价测试 | — | 旧测试全绿，token 对拍通过 | 0.25 |
| T2 | `RerankProvider`、`HeuristicRerankProvider`、`KbRerankSettings`、`KbRerankService`（选路/截断/熔断/降级） | T1 | 单测覆盖公式、降级、熔断 | 0.75 |
| T3 | `TeiRerankProvider`（HTTP、校验、sigmoid、截断） | T2 | 桩服务器用例全绿 | 0.75 |
| T4 | `KbRetrievalService` 接线 + 诊断 + legacy 路径 | T2/T3 | `provider=heuristic` 全量回归无差异 | 0.5 |
| T5 | 集成测试与全量回归 | T4 | 全量测试通过，默认路径无行为变化 | 0.5 |
| T6 | 配置模板、运维说明（warmup/回滚）、规格回写 | T5 | 文档评审通过 | 0.25 |
| 合计 | | | | **3.0** |

## 12. DoD

- [x] 未设置新环境变量时，全量测试与基线一致；检索排序、分数、诊断与今天相同。
- [x] `provider=tei` 且 TEI 不可达时，检索在 `timeout-ms` 内返回，`degraded=true`，无异常日志堆栈。
- [x] TEI 正常时，引用顺序与模型分一致，`score ∈ (0,1)`，诊断含 `rerankProvider/rerankModel/rerankTookMs/rerankTruncated`。
- [x] 连续失败触发熔断后不再发起 HTTP，恢复冷却后自动重试。
- [x] 应用启动不依赖 TEI；无 TEI 环境可正常启动与检索。
- [x] 配置非法（未知 provider、越界 timeout、tei 缺 base-url）启动失败并给出字段名。
- [x] 文档回写：本方案、配置表、回滚步骤。

> 说明：以上“TEI 正常/超时/5xx/畸形响应/熔断”均由 JDK `HttpServer` 桩验证，**未接真实 TEI 服务**；
> 真实镜像字段兼容性、CUDA 11.7、本机延迟与中文效果仍待联调。

## 13. 回滚

- 运行时回滚：`PAYROLL_KB_RERANK_PROVIDER=heuristic` 并重启（`@Value` 启动期绑定，无热更新）。
- 无库表、无索引、无数据迁移；回滚不影响已入库内容。
- TEI 故障时熔断自动兜底，无需人工介入；若需彻底摘除，停掉 sidecar 即可。

## 14. 风险与待验证

| 风险 | 影响 | 缓解 |
|---|---|---|
| TEI 镜像与 CUDA 11.7 驱动不兼容 | 无法起 GPU 服务 | 实施前先跑通镜像；否则用 CPU INT8，或升级 NVIDIA 驱动 |
| 冷启动首查超时 | 首查降级、可能误开熔断 | 部署后手工 warmup，再切流量 |
| 并发请求排队 | P95 翻倍 | 单卡队列 + 500ms 超时 + 熔断 + 候选上限 20；压测后再调 |
| cross-encoder 对薪酬术语/表格块效果未知 | 排序未必优于启发式 | 先过 200 条黄金集再开；未过线保持 heuristic |
| 截断丢失 chunk 尾部答案 | 召回正确但重排低分 | `max-chars=1200` + 监控 `rerankTruncated`；后续评估按句窗口取最大分 |
| 与 P0 归一化缺陷叠加 | 评测结论失真 | **先修 P0 再做 TEI 评测**；接缝本身可先合入 |
| `rerankModel` 字段语义漂移 | 运维误以为可切换实现 | 诊断输出真实 `model-id`；前端文案后续单独改 |

## 15. 后续（不在本方案）

1. 200 条黄金集与评测 harness（nDCG@10 / MRR@5 / Hit@5 / wrong-drop / P95）。
2. 影子模式：只记录 rerank 结果，不影响注入，用于对比启发式与模型。
3. 分数校准与是否引入 rerank 阈值（需独立校准集，不能复用 sigmoid）。
4. groundedness 校验（本地 judge 或 Jev，另行评估）。

## 16. 实施记录（2026-11-28）

### 16.1 落地范围

| 任务 | 结果 |
|---|---|
| T1 切词迁移 | `LexicalTokens.retrievalTokens` 新增；`KbRetrievalService.tokens` 改为委托；新增 `LexicalTokensTest` |
| T2 接缝核心 | 新增 `RerankProvider`、`HeuristicRerankProvider`、`KbRerankSettings`、`KbRerankService` |
| T3 TEI 客户端 | 新增 `TeiRerankProvider`（一次批量、响应全量校验、sigmoid、截断计数） |
| T4 检索接线 | `KbRetrievalService` 构造器注入；融合/legacy 统一在分支后重排；新增 7 个诊断字段 |
| T5 测试 | 新增 10 个 `KbRerankServiceTest`、1 个切词对拍、1 个融合集成用例 |
| T6 配置/文档 | `application-common.yml` 新增 `payroll.kb.retrieval.rerank.*`；本方案回写 |

### 16.2 测试结果

- 定向：`KbRerankServiceTest` 10 个、`KbRetrievalFusionTest` 11 个、`LexicalTokensTest` 1 个，全部通过。
- 全量：`mvn -o test` → **1641 tests, 0 failures, 0 errors, 8 skipped, BUILD SUCCESS**（基线 1629，净增 12）。

### 16.3 与方案的偏差

1. `max-chars` 校验下限保持 200；截断测试改用 200/300 字符，未放宽生产校验。
2. `KbRerankService` 公共构造器显式标注 `@Autowired`，包内构造器仅用于测试注入 Provider。
3. 失败回退采用启发式评分而非融合原序，与“关闭/现状等价”一致，避免评测基线漂移。
4. 候选文本截断只取头部；未实现按句窗口取最大分（列入后续）。

### 16.4 未验证项（不得当作已完成）

- 真实 TEI 服务的 `raw_scores`/`truncate` 字段兼容性、模型冷启动与并发排队。
- GTX 1650 / CUDA 11.7 与 TEI 镜像的兼容性、实际 P50/P95。
- 中文薪酬语料上的排序收益与截断影响（需 200 条黄金集）。
- 启用 TEI 的前置 P0：分批归一化与阈值语义修复。