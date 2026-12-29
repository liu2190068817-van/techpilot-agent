package com.techpilot.controller;

import com.techpilot.agent.AgentOrchestrator;
import com.techpilot.agent.AgentRunResult;
import com.techpilot.agent.AgentStepEvent;
import com.techpilot.memory.ConversationMemoryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * 对话与 SSE 全链路流式推送控制器：
 * 使用独立 `llmExecutor` 异步线程池执行 Agent 编排与流式推送，释放 Tomcat Servlet 主线程。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final AgentOrchestrator orchestrator;
    private final ConversationMemoryService memoryService;
    private final Executor llmExecutor;

    public ChatController(
            AgentOrchestrator orchestrator,
            ConversationMemoryService memoryService,
            @Qualifier("llmExecutor") Executor llmExecutor
    ) {
        this.orchestrator = orchestrator;
        this.memoryService = memoryService;
        this.llmExecutor = llmExecutor;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(@Valid @RequestBody ChatRequest request) {
        SseEmitter emitter = new SseEmitter(180_000L);
        String sessionId = (request.sessionId() == null || request.sessionId().isBlank())
                ? "sess-" + UUID.randomUUID().toString().substring(0, 8)
                : request.sessionId();
        String department = (request.department() == null || request.department().isBlank())
                ? "all"
                : request.department();

        llmExecutor.execute(() -> {
            try {
                orchestrator.runAgent(sessionId, request.message(), department, true, event -> {
                    try {
                        emitter.send(SseEmitter.event()
                                .name(event.type())
                                .data(event));
                    } catch (IOException ioEx) {
                        log.debug("SSE client disconnected during stream: {}", ioEx.getMessage());
                    }
                });
                emitter.complete();
            } catch (Exception e) {
                log.error("SSE agent execution failed: {}", e.getMessage(), e);
                try {
                    emitter.send(SseEmitter.event()
                            .name("error")
                            .data(AgentStepEvent.of("error", "执行异常", e.getMessage(), null)));
                } catch (IOException ignored) {
                }
                emitter.complete();
            }
        });

        return emitter;
    }

    @PostMapping("/sync")
    public AgentRunResult syncChat(@Valid @RequestBody ChatRequest request) {
        String sessionId = (request.sessionId() == null || request.sessionId().isBlank())
                ? "sess-" + UUID.randomUUID().toString().substring(0, 8)
                : request.sessionId();
        String department = (request.department() == null || request.department().isBlank())
                ? "all"
                : request.department();
        return orchestrator.runAgent(sessionId, request.message(), department, true, null);
    }

    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, Object> clearSession(@PathVariable String sessionId) {
        memoryService.clearSession(sessionId);
        return Map.of("cleared", true, "sessionId", sessionId);
    }

    public record ChatRequest(
            String sessionId,
            @NotBlank(message = "问题内容不能为空") String message,
            String department
    ) {}
}
