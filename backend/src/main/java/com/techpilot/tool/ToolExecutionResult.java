package com.techpilot.tool;

import com.techpilot.rag.RetrievedChunk;

import java.util.List;

public record ToolExecutionResult(
        String toolName,
        boolean success,
        String output,
        long latencyMs,
        boolean fallbackUsed,
        boolean ragRefused,
        List<RetrievedChunk> citations
) {
    public static ToolExecutionResult ok(String toolName, String output, long latencyMs) {
        return new ToolExecutionResult(toolName, true, output, latencyMs, false, false, List.of());
    }

    public static ToolExecutionResult okWithCitations(String toolName, String output, long latencyMs, boolean ragRefused, List<RetrievedChunk> citations) {
        return new ToolExecutionResult(toolName, true, output, latencyMs, false, ragRefused, citations);
    }

    public static ToolExecutionResult fallback(String toolName, String output, long latencyMs) {
        return new ToolExecutionResult(toolName, false, output, latencyMs, true, false, List.of());
    }
}
