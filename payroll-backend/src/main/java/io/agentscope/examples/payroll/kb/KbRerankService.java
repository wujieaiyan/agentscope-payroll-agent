package io.agentscope.examples.payroll.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 重排选路：按服务级配置选择启发式或 TEI，失败时回退启发式并记录降级原因。
 *
 * <p>默认 provider=heuristic，行为与历史实现一致；TEI 不可用不阻断检索，
 * 连续失败打开熔断，冷却后自动重试。
 */
@Service
public class KbRerankService {

    private static final Logger log = LoggerFactory.getLogger(KbRerankService.class);
    private static final String PROVIDER_HEURISTIC = HeuristicRerankProvider.NAME;
    private static final String PROVIDER_BREAKER = "heuristic(breaker)";

    private final KbRerankSettings settings;
    private final RerankProvider heuristic;
    private final RerankProvider primary;
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicLong openUntil = new AtomicLong();

    @Autowired
    public KbRerankService(KbRerankSettings settings, ObjectMapper objectMapper) {
        this(settings, primary(settings, objectMapper), new HeuristicRerankProvider());
    }

    /** 测试注入：绕过 HTTP 与真实配置。 */
    KbRerankService(KbRerankSettings settings, RerankProvider primary) {
        this(settings, primary, new HeuristicRerankProvider());
    }

    private KbRerankService(
            KbRerankSettings settings, RerankProvider primary, RerankProvider heuristic) {
        this.settings = settings;
        this.primary = primary;
        this.heuristic = heuristic;
    }

    public record Outcome(
            double[] scores,
            boolean applied,
            boolean degraded,
            String provider,
            String modelId,
            String reason,
            int truncated,
            long tookMs) {}

    public int maxCandidates() {
        return settings.maxCandidates();
    }

    public Outcome rerank(String query, List<RerankProvider.Candidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return new Outcome(new double[0], false, false, "", "", "无候选", 0, 0);
        }
        if (primary == null) {
            return heuristic(
                    query,
                    candidates,
                    false,
                    PROVIDER_HEURISTIC,
                    HeuristicRerankProvider.MODEL_ID,
                    null,
                    0);
        }
        if (System.currentTimeMillis() < openUntil.get()) {
            return heuristic(
                    query,
                    candidates,
                    true,
                    PROVIDER_BREAKER,
                    settings.modelId(),
                    "熔断中",
                    0);
        }
        RerankProvider.Result result;
        try {
            result = primary.rerank(query, candidates);
        } catch (RuntimeException e) {
            result = RerankProvider.Result.degraded(rootMessage(e), 0, 0);
        }
        if (result.status() == RerankProvider.Status.OK
                && result.scores().length == candidates.size()) {
            failures.set(0);
            return new Outcome(
                    result.scores(),
                    true,
                    false,
                    primary.name(),
                    settings.modelId(),
                    null,
                    result.truncated(),
                    result.tookMs());
        }
        String detail = result.detail() == null ? "未就绪" : result.detail();
        recordFailure(detail);
        return heuristic(
                query,
                candidates,
                true,
                primary.name() + ">heuristic",
                settings.modelId(),
                detail,
                result.tookMs());
    }

    private Outcome heuristic(
            String query,
            List<RerankProvider.Candidate> candidates,
            boolean degraded,
            String provider,
            String modelId,
            String reason,
            long elapsedMs) {
        RerankProvider.Result result = heuristic.rerank(query, candidates);
        return new Outcome(
                result.scores(),
                true,
                degraded,
                provider,
                modelId,
                reason,
                result.truncated(),
                elapsedMs + result.tookMs());
    }

    private void recordFailure(String detail) {
        int count = failures.incrementAndGet();
        if (count >= settings.breakerFailures()) {
            failures.set(0);
            openUntil.set(
                    System.currentTimeMillis() + settings.breakerCooldownSeconds() * 1000L);
            log.warn(
                    "[知识库][重排] TEI 连续失败，熔断 {}s：{}",
                    settings.breakerCooldownSeconds(),
                    detail);
            return;
        }
        log.warn("[知识库][重排] TEI 重排失败，回退启发式：{}", detail);
    }

    private static RerankProvider primary(
            KbRerankSettings settings, ObjectMapper objectMapper) {
        if (!settings.tei()) {
            return null;
        }
        return new TeiRerankProvider(
                objectMapper,
                settings.baseUrl(),
                settings.timeoutMs(),
                settings.connectTimeoutMs(),
                settings.maxChars());
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}