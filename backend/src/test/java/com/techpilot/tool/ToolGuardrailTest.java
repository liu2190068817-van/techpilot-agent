package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.techpilot.config.TechPilotProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class ToolGuardrailTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private TechPilotProperties testProperties(int timeoutSec) {
        return new TechPilotProperties(
                new TechPilotProperties.Llm("http://localhost", "test", "qwen-plus", "text-embedding-v3", 1024, 30),
                new TechPilotProperties.Rag(500, 80, 8, 8, 4, 60, 0.42, 0.015),
                new TechPilotProperties.Agent(5, timeoutSec),
                new TechPilotProperties.Memory(6, 10, 24, 800),
                new TechPilotProperties.Executor(4, 8, 20, 4, 8)
        );
    }

    @Test
    void shouldRejectInvalidSchemaArguments() {
        AgentTool strictTool = new AgentTool() {
            @Override public String name() { return "create_ops_ticket"; }
            @Override public String description() { return "test"; }
            @Override public String parametersSchemaJson() {
                return """
                        {
                          "type": "object",
                          "properties": {
                            "severity": { "type": "string", "enum": ["P0", "P1", "P2", "P3"] }
                          },
                          "required": ["severity"],
                          "additionalProperties": false
                        }
                        """;
            }
            @Override public ToolExecutionResult execute(JsonNode arguments, ToolContext context) {
                return ToolExecutionResult.ok(name(), "created", 1);
            }
        };

        ToolRegistryAndExecutor executor = new ToolRegistryAndExecutor(
                List.of(strictTool), objectMapper, Executors.newSingleThreadExecutor(), testProperties(3)
        );

        ToolExecutionResult badEnum = executor.executeSafely("create_ops_ticket", "{\"severity\":\"P99\"}", new ToolContext("s1", "all"));
        assertThat(badEnum.success()).isFalse();
        assertThat(badEnum.fallbackUsed()).isTrue();
        assertThat(badEnum.output()).contains("GUARDRAIL_VALIDATION_FAILED");

        ToolExecutionResult ok = executor.executeSafely("create_ops_ticket", "{\"severity\":\"P1\"}", new ToolContext("s1", "all"));
        assertThat(ok.success()).isTrue();
    }

    @Test
    void shouldTriggerTimeoutFallbackWhenToolHangs() {
        AgentTool slowTool = new AgentTool() {
            @Override public String name() { return "slow_tool"; }
            @Override public String description() { return "slow"; }
            @Override public String parametersSchemaJson() { return "{\"type\":\"object\"}"; }
            @Override public ToolExecutionResult execute(JsonNode arguments, ToolContext context) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ToolExecutionResult.ok(name(), "late", 3000);
            }
        };

        ToolRegistryAndExecutor executor = new ToolRegistryAndExecutor(
                List.of(slowTool), objectMapper, Executors.newSingleThreadExecutor(), testProperties(1)
        );

        ToolExecutionResult result = executor.executeSafely("slow_tool", "{}", new ToolContext("s1", "all"));
        assertThat(result.success()).isFalse();
        assertThat(result.fallbackUsed()).isTrue();
        assertThat(result.output()).contains("GUARDRAIL_TIMEOUT");
    }
}
