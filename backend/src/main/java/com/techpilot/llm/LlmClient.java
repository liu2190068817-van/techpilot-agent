package com.techpilot.llm;

import java.util.List;
import java.util.function.Consumer;

/**
 * 大模型调用抽象接口（支持 OpenAI 兼容协议：阿里云百炼、DeepSeek、智谱、OpenAI 等）。
 */
public interface LlmClient {

    /**
     * 同步对话（支持 Function Calling / Tools）。
     */
    LlmChatResponse chat(List<LlmMessage> messages, List<ToolDefinition> tools, double temperature);

    /**
     * 流式对话（用于最终回复的打字机输出，实时回调每个增量 token）。
     */
    LlmChatResponse streamChat(List<LlmMessage> messages, double temperature, Consumer<String> onToken);

    /**
     * 文本向量化（返回 float[] 向量）。
     */
    float[] embed(String text);

    /**
     * 批量文本向量化。
     */
    List<float[]> embedBatch(List<String> texts);

    /**
     * 是否已配置有效 API Key。
     */
    boolean isConfigured();
}
