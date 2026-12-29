package com.techpilot.controller;

import com.techpilot.agent.AgentOrchestrator;
import com.techpilot.agent.AgentRunResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 离线评测专用接口：支持在 direct / vector_rag / hybrid_rag / hybrid_agent 四种模式间切换跑分。
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final AgentOrchestrator orchestrator;

    public EvalController(AgentOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/run")
    public AgentRunResult runSingle(@Valid @RequestBody EvalRequest request) {
        return orchestrator.runForEvaluation(
                request.mode(),
                request.query(),
                request.department() == null ? "all" : request.department()
        );
    }

    public record EvalRequest(
            @NotBlank String mode,
            @NotBlank String query,
            String department
    ) {}
}
