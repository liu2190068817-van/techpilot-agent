package com.techpilot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.techpilot.config.TechPilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 基于 Java 21 HttpClient 手写的标准 OpenAI 兼容协议客户端。
 * 零框架黑盒，完整掌控 Function Calling 报文、SSE 流式解析、超时控制与 Embedding 批量分片。
 */
@Component
public class OpenAiCompatibleClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);
    private static final int MAX_EMBED_BATCH_SIZE = 10; // DashScope text-embedding-v3 单次最大 10 条

    private final TechPilotProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public OpenAiCompatibleClient(TechPilotProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    @Override
    public boolean isConfigured() {
        String key = properties.llm().apiKey();
        return StringUtils.hasText(key) && !key.contains("your-dashscope-api-key");
    }

    @Override
    public LlmChatResponse chat(List<LlmMessage> messages, List<ToolDefinition> tools, double temperature) {
        ensureConfigured();
        try {
            ObjectNode payload = buildChatPayload(messages, tools, temperature, false);
            HttpRequest request = buildJsonPost("/chat/completions", payload);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("LLM chat HTTP " + response.statusCode() + ": " + response.body());
            }
            return parseChatResponse(response.body());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("LLM chat request failed: " + e.getMessage(), e);
        }
    }

    @Override
    public LlmChatResponse streamChat(List<LlmMessage> messages, double temperature, Consumer<String> onToken) {
        ensureConfigured();
        try {
            ObjectNode payload = buildChatPayload(messages, null, temperature, true);
            HttpRequest request = buildJsonPost("/chat/completions", payload);
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                throw new IllegalStateException("LLM stream HTTP " + response.statusCode() + ": " + errBody);
            }

            StringBuilder fullContent = new StringBuilder();
            int promptTokens = 0;
            int completionTokens = 0;
            String finishReason = "stop";

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if (data.isEmpty()) {
                        continue;
                    }
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    JsonNode chunk = objectMapper.readTree(data);
                    JsonNode usage = chunk.path("usage");
                    if (!usage.isMissingNode() && usage.isObject()) {
                        promptTokens = usage.path("prompt_tokens").asInt(promptTokens);
                        completionTokens = usage.path("completion_tokens").asInt(completionTokens);
                    }
                    JsonNode choices = chunk.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        JsonNode choice0 = choices.get(0);
                        String fr = choice0.path("finish_reason").asText(null);
                        if (StringUtils.hasText(fr) && !"null".equals(fr)) {
                            finishReason = fr;
                        }
                        JsonNode delta = choice0.path("delta");
                        String token = delta.path("content").asText(null);
                        if (token != null && !token.isEmpty()) {
                            fullContent.append(token);
                            if (onToken != null) {
                                onToken.accept(token);
                            }
                        }
                    }
                }
            }

            if (completionTokens == 0) {
                completionTokens = estimateTokens(fullContent.toString());
            }
            return new LlmChatResponse(fullContent.toString(), List.of(), promptTokens, completionTokens, finishReason);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("LLM streamChat failed: " + e.getMessage(), e);
        }
    }

    @Override
    public float[] embed(String text) {
        List<float[]> results = embedBatch(List.of(text));
        return results.get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        ensureConfigured();
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> allVectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += MAX_EMBED_BATCH_SIZE) {
            int end = Math.min(start + MAX_EMBED_BATCH_SIZE, texts.size());
            List<String> batch = texts.subList(start, end);
            allVectors.addAll(callEmbeddingApi(batch));
        }
        return allVectors;
    }

    private List<float[]> callEmbeddingApi(List<String> batch) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("model", properties.llm().embeddingModel());
            payload.put("dimensions", properties.llm().embeddingDimensions());
            ArrayNode inputArr = payload.putArray("input");
            for (String text : batch) {
                inputArr.add(text == null ? "" : text);
            }

            HttpRequest request = buildJsonPost("/embeddings", payload);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Embedding HTTP " + response.statusCode() + ": " + response.body());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode dataArr = root.path("data");
            List<float[]> vectors = new ArrayList<>(batch.size());
            for (JsonNode item : dataArr) {
                JsonNode emb = item.path("embedding");
                float[] vec = new float[emb.size()];
                for (int i = 0; i < emb.size(); i++) {
                    vec[i] = (float) emb.get(i).asDouble();
                }
                vectors.add(vec);
            }
            return vectors;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Embedding request failed: " + e.getMessage(), e);
        }
    }

    private ObjectNode buildChatPayload(List<LlmMessage> messages, List<ToolDefinition> tools, double temperature, boolean stream) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", properties.llm().chatModel());
        payload.put("temperature", temperature);
        payload.put("stream", stream);
        if (stream) {
            ObjectNode streamOptions = payload.putObject("stream_options");
            streamOptions.put("include_usage", true);
        }

        ArrayNode msgArr = payload.putArray("messages");
        for (LlmMessage msg : messages) {
            ObjectNode m = msgArr.addObject();
            m.put("role", msg.role());
            if (msg.content() != null) {
                m.put("content", msg.content());
            } else {
                m.put("content", "");
            }
            if (msg.toolCallId() != null) {
                m.put("tool_call_id", msg.toolCallId());
            }
            if (msg.name() != null) {
                m.put("name", msg.name());
            }
            if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                ArrayNode tcArr = m.putArray("tool_calls");
                for (LlmMessage.ToolCall tc : msg.toolCalls()) {
                    ObjectNode tcNode = tcArr.addObject();
                    tcNode.put("id", tc.id());
                    tcNode.put("type", "function");
                    ObjectNode fnNode = tcNode.putObject("function");
                    fnNode.put("name", tc.name());
                    fnNode.put("arguments", tc.argumentsJson() == null ? "{}" : tc.argumentsJson());
                }
            }
        }

        if (tools != null && !tools.isEmpty()) {
            ArrayNode toolsArr = payload.putArray("tools");
            for (ToolDefinition tool : tools) {
                ObjectNode tNode = toolsArr.addObject();
                tNode.put("type", "function");
                ObjectNode fnNode = tNode.putObject("function");
                fnNode.put("name", tool.name());
                fnNode.put("description", tool.description());
                fnNode.set("parameters", tool.parametersSchema());
            }
            payload.put("tool_choice", "auto");
        }
        return payload;
    }

    private LlmChatResponse parseChatResponse(String body) throws IOException {
        JsonNode root = objectMapper.readTree(body);
        JsonNode choice = root.path("choices").get(0);
        JsonNode message = choice.path("message");
        String content = message.path("content").isNull() ? "" : message.path("content").asText("");
        String finishReason = choice.path("finish_reason").asText("stop");

        List<LlmMessage.ToolCall> toolCalls = new ArrayList<>();
        JsonNode tcArr = message.path("tool_calls");
        if (tcArr.isArray()) {
            for (JsonNode tc : tcArr) {
                String id = tc.path("id").asText();
                JsonNode fn = tc.path("function");
                String name = fn.path("name").asText();
                String args = fn.path("arguments").asText("{}");
                toolCalls.add(new LlmMessage.ToolCall(id, name, args));
            }
        }

        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(0);
        int completionTokens = usage.path("completion_tokens").asInt(0);
        return new LlmChatResponse(content, toolCalls, promptTokens, completionTokens, finishReason);
    }

    private HttpRequest buildJsonPost(String path, ObjectNode payload) throws IOException {
        String baseUrl = properties.llm().baseUrl().replaceAll("/+$", "");
        String json = objectMapper.writeValueAsString(payload);
        return HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(properties.llm().timeoutSeconds()))
                .header("Authorization", "Bearer " + properties.llm().apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
    }

    private void ensureConfigured() {
        if (!isConfigured()) {
            throw new IllegalStateException("尚未配置有效的大模型 API Key，请在 application-local.yml 或环境变量 LLM_API_KEY 中配置。");
        }
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return Math.max(1, text.length() / 2);
    }
}
