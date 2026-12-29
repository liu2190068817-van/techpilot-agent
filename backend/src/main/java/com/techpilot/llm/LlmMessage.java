package com.techpilot.llm;

import java.util.List;

public record LlmMessage(
        String role,
        String content,
        List<ToolCall> toolCalls,
        String toolCallId,
        String name
) {
    public record ToolCall(String id, String name, String argumentsJson) {}

    public static LlmMessage system(String content) {
        return new LlmMessage("system", content, null, null, null);
    }

    public static LlmMessage user(String content) {
        return new LlmMessage("user", content, null, null, null);
    }

    public static LlmMessage assistant(String content) {
        return new LlmMessage("assistant", content, null, null, null);
    }

    public static LlmMessage assistantToolCalls(String content, List<ToolCall> toolCalls) {
        return new LlmMessage("assistant", content, toolCalls, null, null);
    }

    public static LlmMessage toolResult(String toolCallId, String toolName, String content) {
        return new LlmMessage("tool", content, null, toolCallId, toolName);
    }
}
