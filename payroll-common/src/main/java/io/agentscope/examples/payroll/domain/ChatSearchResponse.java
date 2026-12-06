package io.agentscope.examples.payroll.domain;

import java.util.List;

/** 会话检索结果：has_more 表示超出 limit 后仍有未返回的会话。 */
public record ChatSearchResponse(List<ChatSearchResult> items, boolean hasMore) {

    public ChatSearchResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
