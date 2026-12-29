package com.techpilot.llm;

import java.util.List;

public record LlmChatResponse(
        String content,
        List<LlmMessage.ToolCall> toolCalls,
        int promptTokens,
        int completionTokens,
        String finishReason
) {
    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    public int totalTokens() {
        return promptTokens + completionTokens;
    }
}
