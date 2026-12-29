package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.techpilot.config.TechPilotProperties;
import com.techpilot.llm.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 工具注册中心与安全护栏执行器：
 * 1. JSON Schema 严格参数校验（拦截大模型幻觉出的非法字段、缺参、越界枚举值）；
 * 2. 独立工具线程池 + 单次超时熔断（默认 8 秒）；
 * 3. 异常与超时降级兜底（返回结构化降级提示，避免整条 Agent 链路崩溃）。
 */
@Component
public class ToolRegistryAndExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistryAndExecutor.class);

    private final Map<String, RegisteredTool> tools = new LinkedHashMap<>();
    private final ObjectMapper objectMapper;
    private final Executor toolExecutor;
    private final TechPilotProperties properties;

    public ToolRegistryAndExecutor(
            List<AgentTool> agentTools,
            ObjectMapper objectMapper,
            @Qualifier("toolExecutor") Executor toolExecutor,
            TechPilotProperties properties
    ) {
        this.objectMapper = objectMapper;
        this.toolExecutor = toolExecutor;
        this.properties = properties;

        JsonSchemaFactory schemaFactory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        for (AgentTool tool : agentTools) {
            try {
                JsonNode schemaNode = objectMapper.readTree(tool.parametersSchemaJson());
                JsonSchema compiledSchema = schemaFactory.getSchema(schemaNode);
                tools.put(tool.name(), new RegisteredTool(tool, schemaNode, compiledSchema));
            } catch (Exception e) {
                throw new IllegalStateException("Failed to register tool " + tool.name(), e);
            }
        }
    }

    public List<ToolDefinition> getToolDefinitions() {
        List<ToolDefinition> defs = new ArrayList<>(tools.size());
        for (RegisteredTool rt : tools.values()) {
            defs.add(new ToolDefinition(rt.tool.name(), rt.tool.description(), rt.schemaNode));
        }
        return defs;
    }

    public ToolExecutionResult executeSafely(String toolName, String rawArgsJson, ToolContext context) {
        long start = System.currentTimeMillis();
        RegisteredTool registered = tools.get(toolName);
        if (registered == null) {
            return ToolExecutionResult.fallback(
                    toolName,
                    "[GUARDRAIL_BLOCKED] 工具 '" + toolName + "' 未注册，请仅使用已声明的工具。",
                    System.currentTimeMillis() - start
            );
        }

        // 护栏 1：JSON 解析与 JSON Schema 强校验
        JsonNode argsNode;
        try {
            String safeJson = (rawArgsJson == null || rawArgsJson.isBlank()) ? "{}" : rawArgsJson;
            argsNode = objectMapper.readTree(safeJson);
        } catch (Exception e) {
            return ToolExecutionResult.fallback(
                    toolName,
                    "[GUARDRAIL_VALIDATION_FAILED] 工具参数不是合法 JSON：" + e.getMessage(),
                    System.currentTimeMillis() - start
            );
        }

        Set<ValidationMessage> errors = registered.schema.validate(argsNode);
        if (!errors.isEmpty()) {
            String msg = errors.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("; "));
            log.warn("Tool {} blocked by JSON Schema guardrail: {}", toolName, msg);
            return ToolExecutionResult.fallback(
                    toolName,
                    "[GUARDRAIL_VALIDATION_FAILED] 工具参数校验未通过：" + msg + "。请修正参数后重试或直接回复用户。",
                    System.currentTimeMillis() - start
            );
        }

        // 护栏 2：独立线程池异步执行 + 超时熔断 + 异常降级
        int timeoutSec = properties.agent().toolTimeoutSeconds();
        try {
            return CompletableFuture
                    .supplyAsync(() -> registered.tool.execute(argsNode, context), toolExecutor)
                    .orTimeout(timeoutSec, TimeUnit.SECONDS)
                    .join();
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof TimeoutException) {
                log.warn("Tool {} timed out after {}s", toolName, timeoutSec);
                return ToolExecutionResult.fallback(
                        toolName,
                        "[GUARDRAIL_TIMEOUT] 工具 " + toolName + " 执行超过 " + timeoutSec + " 秒已触发超时降级，请基于已有信息回复并提示用户稍后重试。",
                        latency
                );
            }
            log.error("Tool {} execution error: {}", toolName, cause.getMessage(), cause);
            return ToolExecutionResult.fallback(
                    toolName,
                    "[GUARDRAIL_FALLBACK] 工具 " + toolName + " 执行异常并已降级：" + cause.getMessage(),
                    latency
            );
        }
    }

    private record RegisteredTool(AgentTool tool, JsonNode schemaNode, JsonSchema schema) {}
}
