package com.techpilot.trace;

import java.time.LocalDateTime;

public record AgentTrace(
        long id,
        String sessionId,
        String userQuery,
        String mode,
        String department,
        long ttftMs,
        long totalLatencyMs,
        int stepCount,
        String toolsUsed,
        boolean refused,
        int estimatedTokens,
        LocalDateTime createdAt
) {}
