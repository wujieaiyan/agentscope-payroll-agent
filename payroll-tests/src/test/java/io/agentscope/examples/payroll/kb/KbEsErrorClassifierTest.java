package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.kb.KbEsErrorClassifier.Classification;
import io.agentscope.examples.payroll.kb.KbEsErrorClassifier.Kind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KbEsErrorClassifierTest {

    @Test
    @DisplayName("整体不可用错误按 error.type 归为全局瞬时故障")
    void globalErrorTypesAreTransientGlobal() {
        for (String type :
                new String[] {
                    "cluster_block_exception",
                    "unavailable_shards_exception",
                    "no_shard_available_action_exception",
                    "master_not_discovered_exception",
                    "node_not_connected_exception",
                    "connect_transport_exception",
                    "receive_timeout_exception",
                    "timeout_exception",
                    "process_cluster_event_timeout_exception"
                }) {
            Classification classification = KbEsErrorClassifier.classify(503, type);
            assertEquals(Kind.TRANSIENT_GLOBAL, classification.kind(), type);
            assertEquals(type, classification.code());
            RuntimeException error = KbEsErrorClassifier.exception(503, type);
            KbEsTransientException transientError =
                    assertInstanceOf(KbEsTransientException.class, error);
            assertTrue(transientError.global(), type);
        }
    }

    @Test
    @DisplayName("映射/参数类错误归为永久失败")
    void mappingAndArgumentErrorsArePermanent() {
        for (String type :
                new String[] {
                    "mapper_parsing_exception",
                    "illegal_argument_exception",
                    "document_parsing_exception",
                    "strict_dynamic_mapping_exception",
                    "parsing_exception",
                    "invalid_index_name_exception",
                    "resource_already_exists_exception"
                }) {
            Classification classification = KbEsErrorClassifier.classify(400, type);
            assertEquals(Kind.PERMANENT, classification.kind(), type);
            KbEsPermanentException error =
                    assertInstanceOf(
                            KbEsPermanentException.class,
                            KbEsErrorClassifier.exception(400, type));
            assertEquals(type, error.code());
        }
    }

    @Test
    @DisplayName("版本冲突归为过期执行，不按瞬时或永久处理")
    void versionConflictIsConflict() {
        Classification classification =
                KbEsErrorClassifier.classify(409, "version_conflict_engine_exception");
        assertEquals(Kind.CONFLICT, classification.kind());
        KbEsStaleExecutionException error =
                assertInstanceOf(
                        KbEsStaleExecutionException.class,
                        KbEsErrorClassifier.exception(409, "VERSION_CONFLICT_ENGINE_EXCEPTION"));
        assertEquals("version_conflict_engine_exception", error.code());
    }

    @Test
    @DisplayName("未知错误类型按 HTTP 状态码归类，code 为 HTTP_<status>")
    void unknownTypesFallBackToStatusCode() {
        Classification throttled = KbEsErrorClassifier.classify(429, null);
        assertEquals(Kind.TRANSIENT_LOCAL, throttled.kind());
        assertEquals("HTTP_429", throttled.code());

        Classification serverError = KbEsErrorClassifier.classify(502, "");
        assertEquals(Kind.TRANSIENT_LOCAL, serverError.kind());
        assertEquals("HTTP_502", serverError.code());
        KbEsTransientException transientError =
                assertInstanceOf(
                        KbEsTransientException.class, KbEsErrorClassifier.exception(502, ""));
        assertFalse(transientError.global());

        Classification clientError = KbEsErrorClassifier.classify(404, "not_found");
        assertEquals(Kind.PERMANENT, clientError.kind());
        assertEquals("not_found", clientError.code());

        Classification success = KbEsErrorClassifier.classify(200, null);
        assertEquals(Kind.TRANSIENT_LOCAL, success.kind());
        assertEquals("HTTP_200", success.code());
    }
}
