package io.agentscope.examples.payroll.domain;

import java.time.LocalDateTime;

/** 会话检索命中片段：仅来自 USER/ASSISTANT 正文。 */
public record ChatSearchMatch(
        long messageId, String role, String snippet, LocalDateTime createdAt) {}
