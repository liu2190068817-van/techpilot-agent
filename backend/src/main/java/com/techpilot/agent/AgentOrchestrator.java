package com.techpilot.agent;

import com.techpilot.config.TechPilotProperties;
import com.techpilot.llm.LlmChatResponse;
import com.techpilot.llm.LlmClient;
import com.techpilot.llm.LlmMessage;
import com.techpilot.llm.ToolDefinition;
import com.techpilot.memory.ConversationMemoryService;
import com.techpilot.rag.HybridRagService;
import com.techpilot.rag.HybridSearchResult;
import com.techpilot.rag.RetrievedChunk;
import com.techpilot.tool.ToolContext;
import com.techpilot.tool.ToolExecutionResult;
import com.techpilot.tool.ToolRegistryAndExecutor;
import com.techpilot.trace.AgentTraceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * ReAct 多步工具编排引擎：
 * - 支持自主多步 Tool Calling（查知识库 -> 查实时服务指标 -> 创建运维工单）；
 * - 内置最大步数上限（maxSteps）防死循环烧 Token；
 * - 集成 Redis 滑动窗口 + 摘要记忆、部门级权限 Pre-filtering、流式 SSE 推送与全链路 Trace 落库；
 * - 同时提供 `direct` / `vector_rag` / `hybrid_rag` 三种评测模式，用于离线量化对比。
 */
@Service
public class AgentOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(AgentOrchestrator.class);

    private static final String SYSTEM_PROMPT = """
            你是 TechPilot，面向研发与运维团队的企业级技术知识库与工具编排 AI 助手。
            请严格遵守以下工程规范：
            1. 回答企业内部技术规范、错误码、排障 SOP、发布流程等问题时，必须优先调用 `search_knowledge_base` 工具检索，禁止凭记忆编造内部规范。
            2. 回答微服务实时状态、错误率、P99 延迟、活动告警时，必须调用 `query_service_metrics` 工具查询实时数据。
            3. 当用户要求创建故障工单/待办，或在排查出严重告警后需要跟进时，调用 `create_ops_ticket` 工具建单，并在最终回复中给出工单编号。
            4. 如果知识库工具返回 `[RAG_REFUSED]`，说明知识库没有可靠依据或超出当前部门权限，请直接礼貌拒答，明确说明“当前知识库未收录该内容或无权访问”，严禁编造答案。
            5. 引用知识库切片回答时，请在对应句子末尾标注引用编号，如 [1]、[2]。
            6. 回复简洁、结构化（善用 Markdown 列表与代码块），体现资深 SRE/后端工程师的专业度。
            """;

    private final LlmClient llmClient;
    private final ToolRegistryAndExecutor toolExecutor;
    private final HybridRagService hybridRagService;
    private final ConversationMemoryService memoryService;
    private final AgentTraceRepository traceRepository;
    private final TechPilotProperties properties;

    public AgentOrchestrator(
            LlmClient llmClient,
            ToolRegistryAndExecutor toolExecutor,
            HybridRagService hybridRagService,
            ConversationMemoryService memoryService,
            AgentTraceRepository traceRepository,
            TechPilotProperties properties
    ) {
        this.llmClient = llmClient;
        this.toolExecutor = toolExecutor;
        this.hybridRagService = hybridRagService;
        this.memoryService = memoryService;
        this.traceRepository = traceRepository;
        this.properties = properties;
    }

    /**
     * 完整 Agent 模式（支持 SSE 事件流式回调）。
     */
    public AgentRunResult runAgent(
            String sessionId,
            String userQuery,
            String department,
            boolean saveMemory,
            Consumer<AgentStepEvent> eventConsumer
    ) {
        long startTime = System.currentTimeMillis();
        AtomicLong ttftMs = new AtomicLong(-1);
        String safeDept = StringUtils.hasText(department) ? department.trim().toLowerCase() : "all";
        List<AgentStepEvent> recordedSteps = new ArrayList<>();
        List<String> toolsUsed = new ArrayList<>();
        Map<Long, RetrievedChunk> citationMap = new LinkedHashMap<>();
        boolean ragRefused = false;
        int totalTokens = 0;

        Consumer<AgentStepEvent> emit = evt -> {
            recordedSteps.add(evt);
            if (eventConsumer != null) {
                eventConsumer.accept(evt);
            }
        };

        // 1. 加载 Redis 会话记忆（摘要 + 滑动窗口）
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.system(SYSTEM_PROMPT + "\n当前用户所属部门权限范围：" + safeDept));
        if (saveMemory && StringUtils.hasText(sessionId)) {
            ConversationMemoryService.MemorySnapshot mem = memoryService.loadContext(sessionId);
            if (StringUtils.hasText(mem.summary())) {
                messages.add(LlmMessage.system("【历史对话压缩摘要】\n" + mem.summary()));
            }
            messages.addAll(mem.recentMessages());
        }
        messages.add(LlmMessage.user(userQuery));

        List<ToolDefinition> toolDefs = toolExecutor.getToolDefinitions();
        ToolContext toolContext = new ToolContext(sessionId, safeDept);
        int maxSteps = properties.agent().maxSteps();
        int stepCount = 0;
        String finalAnswer = "";

        emit.accept(AgentStepEvent.of("thought", "分析意图与规划步骤", "正在判断是否需要检索知识库或调用业务工具...", null));

        // 2. ReAct 多步规划与工具调用循环（受 maxSteps 护栏保护）
        boolean needFinalStream = false;
        for (int step = 1; step <= maxSteps; step++) {
            stepCount = step;
            LlmChatResponse resp = llmClient.chat(messages, toolDefs, 0.2);
            totalTokens += resp.totalTokens();

            if (!resp.hasToolCalls()) {
                // 没有工具调用，直接输出本轮回答
                finalAnswer = resp.content();
                if (ttftMs.get() < 0) {
                    ttftMs.set(System.currentTimeMillis() - startTime);
                }
                if (eventConsumer != null && StringUtils.hasText(finalAnswer)) {
                    // 分片推送给前端，保持流式打字机体验
                    streamTextGradually(finalAnswer, eventConsumer);
                }
                needFinalStream = false;
                break;
            }

            // 记录助手发出的 tool_calls
            messages.add(LlmMessage.assistantToolCalls(resp.content(), resp.toolCalls()));

            for (LlmMessage.ToolCall tc : resp.toolCalls()) {
                toolsUsed.add(tc.name());
                emit.accept(AgentStepEvent.of(
                        "tool_call",
                        "调用工具：" + tc.name(),
                        tc.argumentsJson(),
                        Map.of("tool", tc.name(), "args", tc.argumentsJson(), "step", step)
                ));

                ToolExecutionResult execResult = toolExecutor.executeSafely(tc.name(), tc.argumentsJson(), toolContext);
                if (execResult.ragRefused()) {
                    ragRefused = true;
                }
                if (execResult.citations() != null && !execResult.citations().isEmpty()) {
                    for (RetrievedChunk c : execResult.citations()) {
                        citationMap.putIfAbsent(c.chunkId(), c);
                    }
                    emit.accept(AgentStepEvent.of(
                            "citations",
                            "命中 " + citationMap.size() + " 条知识库原文切片",
                            null,
                            new ArrayList<>(citationMap.values())
                    ));
                }

                emit.accept(AgentStepEvent.of(
                        "tool_result",
                        String.format("工具 %s 完成（%dms%s）", tc.name(), execResult.latencyMs(), execResult.fallbackUsed() ? "，已触发降级" : ""),
                        abbreviate(execResult.output(), 280),
                        Map.of(
                                "tool", tc.name(),
                                "success", execResult.success(),
                                "fallbackUsed", execResult.fallbackUsed(),
                                "latencyMs", execResult.latencyMs()
                        )
                ));

                messages.add(LlmMessage.toolResult(tc.id(), tc.name(), execResult.output()));
            }

            if (step == maxSteps) {
                emit.accept(AgentStepEvent.of(
                        "thought",
                        "触发最大步数护栏（" + maxSteps + " 步）",
                        "为防止死循环消耗 Token，已收敛工具调用并生成最终答复。",
                        null
                ));
                messages.add(LlmMessage.system("已达到最大工具调用步数上限，请立即基于目前收集到的信息给出清晰、诚实的最终答复，不要再调用工具。"));
                needFinalStream = true;
            } else {
                // 如果已收集到足够工具结果，下一轮让模型自主决定继续调工具还是收敛；
                // 但如果最后一轮需要流式输出，下面统一用 streamChat 输出
                needFinalStream = false;
            }
        }

        if (needFinalStream || finalAnswer.isBlank()) {
            LlmChatResponse streamResp = llmClient.streamChat(messages, 0.2, token -> {
                if (ttftMs.get() < 0) {
                    ttftMs.set(System.currentTimeMillis() - startTime);
                }
                if (eventConsumer != null) {
                    eventConsumer.accept(AgentStepEvent.of("token", null, token, null));
                }
            });
            finalAnswer = streamResp.content();
            totalTokens += streamResp.totalTokens();
        }

        long totalLatency = System.currentTimeMillis() - startTime;
        long finalTtft = ttftMs.get() < 0 ? totalLatency : ttftMs.get();
        List<RetrievedChunk> finalCitations = new ArrayList<>(citationMap.values());

        if (saveMemory && StringUtils.hasText(sessionId)) {
            memoryService.appendTurn(sessionId, userQuery, finalAnswer);
        }

        traceRepository.save(
                StringUtils.hasText(sessionId) ? sessionId : "ephemeral",
                userQuery,
                "hybrid_agent",
                safeDept,
                finalTtft,
                totalLatency,
                stepCount,
                toolsUsed,
                ragRefused,
                totalTokens
        );

        AgentRunResult result = new AgentRunResult(
                sessionId,
                "hybrid_agent",
                finalAnswer,
                ragRefused,
                finalTtft,
                totalLatency,
                stepCount,
                toolsUsed,
                totalTokens,
                finalCitations,
                recordedSteps
        );
        if (eventConsumer != null) {
            eventConsumer.accept(AgentStepEvent.of("done", "完成", null, Map.of(
                    "ttftMs", finalTtft,
                    "totalLatencyMs", totalLatency,
                    "stepCount", stepCount,
                    "refused", ragRefused,
                    "toolsUsed", toolsUsed,
                    "estimatedTokens", totalTokens
            )));
        }
        return result;
    }

    /**
     * 离线评测专用统一入口：支持对比 direct（纯大模型直出）、vector_rag（单路向量）、hybrid_rag（混合+RRF+拒答）。
     */
    public AgentRunResult runForEvaluation(String mode, String query, String department) {
        long start = System.currentTimeMillis();
        AtomicLong ttft = new AtomicLong(-1);
        String safeDept = StringUtils.hasText(department) ? department.trim().toLowerCase() : "all";

        if ("hybrid_agent".equalsIgnoreCase(mode)) {
            return runAgent("eval-" + System.nanoTime(), query, safeDept, false, null);
        }

        if ("direct".equalsIgnoreCase(mode)) {
            List<LlmMessage> msgs = List.of(
                    LlmMessage.system("你是企业技术助手，请直接回答用户问题。"),
                    LlmMessage.user(query)
            );
            LlmChatResponse resp = llmClient.streamChat(msgs, 0.2, tok -> ttft.compareAndSet(-1, System.currentTimeMillis() - start));
            long total = System.currentTimeMillis() - start;
            return new AgentRunResult("eval", "direct", resp.content(), false, ttft.get() < 0 ? total : ttft.get(), total, 1, List.of(), resp.totalTokens(), List.of(), List.of());
        }

        if ("vector_rag".equalsIgnoreCase(mode)) {
            List<RetrievedChunk> hits = hybridRagService.vectorSearchOnly(query, safeDept, properties.rag().finalTopK());
            String context = formatChunksAsContext(hits);
            List<LlmMessage> msgs = List.of(
                    LlmMessage.system("你是企业技术助手，请结合以下参考片段回答问题。\n\n" + context),
                    LlmMessage.user(query)
            );
            LlmChatResponse resp = llmClient.streamChat(msgs, 0.2, tok -> ttft.compareAndSet(-1, System.currentTimeMillis() - start));
            long total = System.currentTimeMillis() - start;
            return new AgentRunResult("eval", "vector_rag", resp.content(), false, ttft.get() < 0 ? total : ttft.get(), total, 1, List.of("vector_search"), resp.totalTokens(), hits, List.of());
        }

        // hybrid_rag：双路召回 + RRF + 拒答阈值
        HybridSearchResult search = hybridRagService.hybridSearch(query, safeDept);
        if (search.refused()) {
            long total = System.currentTimeMillis() - start;
            String refusal = "抱歉，当前企业知识库中未检索到与该问题高相关的可靠依据（" + search.refusalReason() + "），为避免幻觉我无法给出确切答案。";
            return new AgentRunResult("eval", "hybrid_rag", refusal, true, total, total, 1, List.of("hybrid_search"), 0, List.of(), List.of());
        }
        String context = formatChunksAsContext(search.chunks());
        List<LlmMessage> msgs = List.of(
                LlmMessage.system("你是严谨的企业技术助手。只能严格依据以下知识库切片回答，并在句末用 [1][2] 标注引用来源；若切片无法回答则明确拒答。\n\n" + context),
                LlmMessage.user(query)
        );
        LlmChatResponse resp = llmClient.streamChat(msgs, 0.2, tok -> ttft.compareAndSet(-1, System.currentTimeMillis() - start));
        long total = System.currentTimeMillis() - start;
        return new AgentRunResult("eval", "hybrid_rag", resp.content(), false, ttft.get() < 0 ? total : ttft.get(), total, 1, List.of("hybrid_search"), resp.totalTokens(), search.chunks(), List.of());
    }

    private String formatChunksAsContext(List<RetrievedChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "（无检索结果）";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk c = chunks.get(i);
            sb.append(String.format("[%d] 《%s》- %s:\n%s\n\n", i + 1, c.documentTitle(), c.sectionTitle(), c.content()));
        }
        return sb.toString();
    }

    private void streamTextGradually(String text, Consumer<AgentStepEvent> eventConsumer) {
        int step = 8;
        for (int i = 0; i < text.length(); i += step) {
            String piece = text.substring(i, Math.min(text.length(), i + step));
            eventConsumer.accept(AgentStepEvent.of("token", null, piece, null));
        }
    }

    private String abbreviate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
