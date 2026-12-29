package com.techpilot.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.techpilot.config.TechPilotProperties;
import com.techpilot.llm.LlmChatResponse;
import com.techpilot.llm.LlmClient;
import com.techpilot.llm.LlmMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 基于 Redis 的多轮会话记忆与 Token 预算治理服务：
 * - `tp:mem:{sessionId}:msgs` (List)：存储近期原始对话消息；
 * - `tp:mem:{sessionId}:summary` (String)：存储被压缩的历史摘要；
 * - 滑动窗口 + 摘要压缩：当消息总数达到 summaryTriggerMessages 时，
 *   将最早溢出窗口的消息压缩合并进 summary，仅保留最近 windowMessages 条原文，
 *   从根源上防止长对话撑爆上下文窗口与 Token 成本失控。
 */
@Service
public class ConversationMemoryService {

    private static final Logger log = LoggerFactory.getLogger(ConversationMemoryService.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final LlmClient llmClient;
    private final TechPilotProperties properties;

    public ConversationMemoryService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            LlmClient llmClient,
            TechPilotProperties properties
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.llmClient = llmClient;
        this.properties = properties;
    }

    public MemorySnapshot loadContext(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return new MemorySnapshot("", List.of());
        }
        try {
            String summary = redisTemplate.opsForValue().get(summaryKey(sessionId));
            List<String> rawList = redisTemplate.opsForList().range(messagesKey(sessionId), 0, -1);
            List<LlmMessage> messages = new ArrayList<>();
            if (rawList != null) {
                for (String json : rawList) {
                    StoredMessage sm = objectMapper.readValue(json, StoredMessage.class);
                    messages.add(new LlmMessage(sm.role(), sm.content(), null, null, null));
                }
            }
            return new MemorySnapshot(summary == null ? "" : summary, messages);
        } catch (Exception e) {
            log.warn("Redis memory load failed for session {}, falling back to stateless turn: {}", sessionId, e.getMessage());
            return new MemorySnapshot("", List.of());
        }
    }

    public void appendTurn(String sessionId, String userText, String assistantText) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            String msgKey = messagesKey(sessionId);
            Duration ttl = Duration.ofHours(properties.memory().ttlHours());

            redisTemplate.opsForList().rightPush(msgKey, objectMapper.writeValueAsString(new StoredMessage("user", userText)));
            redisTemplate.opsForList().rightPush(msgKey, objectMapper.writeValueAsString(new StoredMessage("assistant", assistantText)));
            redisTemplate.expire(msgKey, ttl);

            Long size = redisTemplate.opsForList().size(msgKey);
            int trigger = properties.memory().summaryTriggerMessages();
            int window = properties.memory().windowMessages();

            if (size != null && size >= trigger && size > window) {
                compressOverflowMessages(sessionId, (int) (size - window), ttl);
            }
        } catch (Exception e) {
            log.warn("Redis memory append failed for session {}: {}", sessionId, e.getMessage());
        }
    }

    public void clearSession(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return;
        }
        try {
            redisTemplate.delete(List.of(messagesKey(sessionId), summaryKey(sessionId)));
        } catch (Exception e) {
            log.warn("Redis memory clear failed for session {}: {}", sessionId, e.getMessage());
        }
    }

    private void compressOverflowMessages(String sessionId, int overflowCount, Duration ttl) {
        String msgKey = messagesKey(sessionId);
        String sumKey = summaryKey(sessionId);

        List<String> overflowRaw = redisTemplate.opsForList().range(msgKey, 0, overflowCount - 1);
        if (overflowRaw == null || overflowRaw.isEmpty()) {
            return;
        }

        String existingSummary = redisTemplate.opsForValue().get(sumKey);
        StringBuilder transcript = new StringBuilder();
        for (String item : overflowRaw) {
            try {
                StoredMessage sm = objectMapper.readValue(item, StoredMessage.class);
                transcript.append(sm.role()).append(": ").append(sm.content()).append("\n");
            } catch (Exception ignored) {
            }
        }

        String newSummary = summarize(existingSummary, transcript.toString());
        redisTemplate.opsForValue().set(sumKey, newSummary, ttl);
        // 仅保留最近 window 条消息
        redisTemplate.opsForList().trim(msgKey, overflowCount, -1);
        redisTemplate.expire(msgKey, ttl);
        log.info("Compressed {} overflow messages into Redis summary for session {}", overflowCount, sessionId);
    }

    private String summarize(String existingSummary, String newTranscript) {
        int maxChars = properties.memory().maxSummaryChars();
        if (llmClient.isConfigured()) {
            try {
                String prompt = """
                        请将以下历史对话摘要与新增对话压缩为一段简洁的中文上下文摘要（不超过 %d 字）。
                        保留关键实体（微服务名、错误码、工单号、已确认的结论与待办），删除客套话。

                        【已有摘要】
                        %s

                        【新增对话】
                        %s
                        """.formatted(maxChars, StringUtils.hasText(existingSummary) ? existingSummary : "无", newTranscript);
                LlmChatResponse resp = llmClient.chat(
                        List.of(LlmMessage.system("你是严谨的技术对话摘要压缩器。"), LlmMessage.user(prompt)),
                        null,
                        0.1
                );
                if (StringUtils.hasText(resp.content())) {
                    return truncate(resp.content().trim(), maxChars);
                }
            } catch (Exception e) {
                log.warn("LLM summary compression failed, using deterministic fallback: {}", e.getMessage());
            }
        }
        // 降级兜底：确定性截断拼接，保证 Redis 窗口始终受控
        String merged = (StringUtils.hasText(existingSummary) ? existingSummary + "\n" : "") + newTranscript;
        return truncate(merged.trim(), maxChars);
    }

    private String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(text.length() - maxChars);
    }

    private String messagesKey(String sessionId) {
        return "tp:mem:" + sessionId + ":msgs";
    }

    private String summaryKey(String sessionId) {
        return "tp:mem:" + sessionId + ":summary";
    }

    public record MemorySnapshot(String summary, List<LlmMessage> recentMessages) {}

    public record StoredMessage(String role, String content) {}
}
