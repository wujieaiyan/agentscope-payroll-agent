package io.agentscope.examples.payroll.kb;

import java.util.Locale;
import java.util.Set;

/**
 * ES 错误分型：只依据 HTTP 状态与响应中的 {@code error.type}（或批量项 error.type）判定，
 * 不匹配 message 文本。
 */
public final class KbEsErrorClassifier {

    public enum Kind {
        TRANSIENT_GLOBAL,
        TRANSIENT_LOCAL,
        PERMANENT,
        CONFLICT
    }

    public record Classification(Kind kind, String code) {}

    static final String VERSION_CONFLICT = "version_conflict_engine_exception";

    private static final Set<String> GLOBAL_TYPES =
            Set.of(
                    "cluster_block_exception",
                    "unavailable_shards_exception",
                    "no_shard_available_action_exception",
                    "master_not_discovered_exception",
                    "node_not_connected_exception",
                    "connect_transport_exception",
                    "receive_timeout_exception",
                    "timeout_exception",
                    "process_cluster_event_timeout_exception");

    private static final Set<String> PERMANENT_TYPES =
            Set.of(
                    "mapper_parsing_exception",
                    "illegal_argument_exception",
                    "document_parsing_exception",
                    "strict_dynamic_mapping_exception",
                    "parsing_exception",
                    "invalid_index_name_exception",
                    "resource_already_exists_exception");

    private KbEsErrorClassifier() {}

    public static Classification classify(int status, String errorType) {
        String type = normalize(errorType);
        String code = type.isEmpty() ? "HTTP_" + status : type;
        if (VERSION_CONFLICT.equals(type)) {
            return new Classification(Kind.CONFLICT, code);
        }
        if (GLOBAL_TYPES.contains(type)) {
            return new Classification(Kind.TRANSIENT_GLOBAL, code);
        }
        if (PERMANENT_TYPES.contains(type)) {
            return new Classification(Kind.PERMANENT, code);
        }
        if (status == 429) {
            return new Classification(Kind.TRANSIENT_LOCAL, code);
        }
        if (status >= 500) {
            return new Classification(Kind.TRANSIENT_LOCAL, code);
        }
        if (status >= 400) {
            return new Classification(Kind.PERMANENT, code);
        }
        return new Classification(Kind.TRANSIENT_LOCAL, code);
    }

    public static RuntimeException exception(int status, String errorType) {
        Classification classification = classify(status, errorType);
        return switch (classification.kind()) {
            case TRANSIENT_GLOBAL ->
                    new KbEsTransientException(classification.code(), true);
            case TRANSIENT_LOCAL -> new KbEsTransientException(classification.code(), false);
            case PERMANENT -> new KbEsPermanentException(classification.code());
            case CONFLICT -> new KbEsStaleExecutionException(classification.code());
        };
    }

    public static String normalize(String errorType) {
        return errorType == null ? "" : errorType.trim().toLowerCase(Locale.ROOT);
    }
}
