package io.agentscope.examples.payroll.domain;

import java.time.LocalDateTime;
import java.util.List;

/** 会话检索结果：会话元数据、标题命中标记与最多两条正文片段。 */
public record ChatSearchResult(
        long id,
        String title,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        int messageCount,
        int matchCount,
        boolean titleMatched,
        List<ChatSearchMatch> matches) {

    public ChatSearchResult {
        matches = matches == null ? List.of() : List.copyOf(matches);
    }
}
