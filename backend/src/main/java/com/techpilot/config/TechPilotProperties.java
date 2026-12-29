package com.techpilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "techpilot")
public record TechPilotProperties(
        Llm llm,
        Rag rag,
        Agent agent,
        Memory memory,
        Executor executor
) {
    public record Llm(
            String baseUrl,
            String apiKey,
            String chatModel,
            String embeddingModel,
            int embeddingDimensions,
            int timeoutSeconds
    ) {}

    public record Rag(
            int chunkSize,
            int chunkOverlap,
            int vectorTopK,
            int ftsTopK,
            int finalTopK,
            int rrfK,
            double minVectorSimilarity,
            double minRrfScore
    ) {}

    public record Agent(
            int maxSteps,
            int toolTimeoutSeconds
    ) {}

    public record Memory(
            int windowMessages,
            int summaryTriggerMessages,
            int ttlHours,
            int maxSummaryChars
    ) {}

    public record Executor(
            int llmCorePoolSize,
            int llmMaxPoolSize,
            int llmQueueCapacity,
            int toolCorePoolSize,
            int toolMaxPoolSize
    ) {}
}
