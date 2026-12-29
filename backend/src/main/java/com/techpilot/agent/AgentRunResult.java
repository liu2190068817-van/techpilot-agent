package com.techpilot.agent;

import com.techpilot.rag.RetrievedChunk;

import java.util.List;

public record AgentRunResult(
        String sessionId,
        String mode,
        String answer,
        boolean refused,
        long ttftMs,
        long totalLatencyMs,
        int stepCount,
        List<String> toolsUsed,
        int estimatedTokens,
        List<RetrievedChunk> citations,
        List<AgentStepEvent> steps
) {}
