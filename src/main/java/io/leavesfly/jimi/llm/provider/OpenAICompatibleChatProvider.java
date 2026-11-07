package io.leavesfly.jimi.llm.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.leavesfly.jimi.config.info.LLMProviderConfig;
import io.leavesfly.jimi.llm.ChatCompletionChunk;
import io.leavesfly.jimi.llm.ChatCompletionResult;
import io.leavesfly.jimi.llm.ChatProvider;
import io.leavesfly.jimi.llm.RateLimiter;
import io.leavesfly.jimi.llm.message.FunctionCall;
import io.leavesfly.jimi.llm.message.Message;
import io.leavesfly.jimi.llm.message.ToolCall;
import io.leavesfly.jimi.ui.DebugLogger;
import io.netty.resolver.DefaultAddressResolverGroup;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.util.ArrayList;
import java.util.List;

/**
 * OpenAI 兼容 Chat Provider
 * 支持 DeepSeek、Qwen、Ollama 等兼容 OpenAI API 的服务
 */
@Slf4j
public class OpenAICompatibleChatProvider implements ChatProvider {

    private final String modelName;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String providerName;
    private final RateLimiter rateLimiter;  // 限流器

    public OpenAICompatibleChatProvider(
            String modelName,
            LLMProviderConfig providerConfig,
            ObjectMapper objectMapper,
            String providerName
    ) {
        this.modelName = modelName;
        this.objectMapper = objectMapper;
        this.providerName = providerName;

        // 初始化限流器（如果配置了）
        if (providerConfig.getRateLimit() != null) {
            this.rateLimiter = new RateLimiter(providerConfig.getRateLimit());
            log.info("{} ChatProvider rate limiting enabled", providerName);
        } else {
            this.rateLimiter = null;
        }

        // 配置 HttpClient 使用 JVM 的原生 DNS 解析器
        // 这样可以避免 Netty DNS 解析器在某些网络环境(如公司内网)下的问题
        // 使用 DefaultAddressResolverGroup.INSTANCE 强制使用 JVM 的 InetAddress DNS 解析
        HttpClient httpClient = HttpClient.create()
                .resolver(DefaultAddressResolverGroup.INSTANCE);

        // 构建 WebClient
        WebClient.Builder builder = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .baseUrl(providerConfig.getBaseUrl())
                .defaultHeader("Content-Type", "application/json");

        // 添加 API Key（如果有）
        if (providerConfig.getApiKey() != null && !providerConfig.getApiKey().isEmpty()) {
            builder.defaultHeader("Authorization", "Bearer " + providerConfig.getApiKey());
        }

        // 添加自定义请求头
        if (providerConfig.getCustomHeaders() != null) {
            providerConfig.getCustomHeaders().forEach(builder::defaultHeader);
        }

        this.webClient = builder.build();

        log.info("Created {} ChatProvider: model={}, baseUrl={}",
                providerName, modelName, providerConfig.getBaseUrl());
    }

    @Override
    public String getModelName() {
        return modelName;
    }

    @Override
    public Mono<ChatCompletionResult> generate(
            String systemPrompt,
            List<Message> history,
            List<Object> tools
    ) {
        return Mono.defer(() -> {
            try {
                // 应用限流
                applyRateLimit();

                ObjectNode requestBody = buildRequestBody(systemPrompt, history, tools, false);

                // Debug: 记录请求信息
                int messageCount = (systemPrompt != null ? 1 : 0) + history.size();
                int toolCount = tools != null ? tools.size() : 0;
                DebugLogger.logLLMRequest(providerName, modelName, messageCount, toolCount, false);
                if (DebugLogger.isEnabled()) {
                    try {
                        DebugLogger.logLLMRequestBody(objectMapper.writeValueAsString(requestBody));
                    } catch (Exception e) {
                        log.debug("Failed to serialize request body for debug logging", e);
                    }
                }

                return webClient.post()
                        .uri("/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(requestBody)
                        .retrieve()
                        .bodyToMono(JsonNode.class)
                        .map(this::parseResponse)
                        .doOnNext(result -> {
                            // Debug: 记录响应信息
                            int contentLen = result.getMessage() != null && result.getMessage().getTextContent() != null
                                    ? result.getMessage().getTextContent().length() : 0;
                            int tcCount = result.getMessage() != null && result.getMessage().getToolCalls() != null
                                    ? result.getMessage().getToolCalls().size() : 0;
                            int promptTk = result.getUsage() != null ? result.getUsage().getPromptTokens() : 0;
                            int completionTk = result.getUsage() != null ? result.getUsage().getCompletionTokens() : 0;
                            int totalTk = result.getUsage() != null ? result.getUsage().getTotalTokens() : 0;
                            DebugLogger.logLLMResponse(contentLen, tcCount, promptTk, completionTk, totalTk);
                        })
                        .onErrorResume(e -> {
                            if (e instanceof WebClientResponseException) {
                                WebClientResponseException webEx =
                                        (org.springframework.web.reactive.function.client.WebClientResponseException) e;
                                log.error("{} API error: status={}, body={}",
                                        providerName, webEx.getStatusCode(), webEx.getResponseBodyAsString());
                            } else {
                                log.error("{} API error", providerName, e);
                            }
                            return Mono.error(e);
                        });

            } catch (Exception e) {
                log.error("Failed to generate chat completion with {}", providerName, e);
                return Mono.error(new RuntimeException("Failed to generate chat completion", e));
            }
        });
    }

    @Override
    public Flux<ChatCompletionChunk> generateStream(
            String systemPrompt,
            List<Message> history,
            List<Object> tools
    ) {
        return Flux.defer(() -> {
            try {
                // 应用限流
                applyRateLimit();

                // 每次请求创建独立的流式处理器，避免并发流式请求间状态互相污染
                // （主 Agent、SubAgent、Teammate 可能共享同一 provider 实例）
                StreamResponseProcessor streamProcessor =
                        new StreamResponseProcessor(objectMapper, providerName);

                ObjectNode requestBody = buildRequestBody(systemPrompt, history, tools, true);

                // Debug: 记录流式请求信息
                int messageCount = (systemPrompt != null ? 1 : 0) + history.size();
                int toolCount = tools != null ? tools.size() : 0;
                DebugLogger.logLLMRequest(providerName, modelName, messageCount, toolCount, true);
                if (DebugLogger.isEnabled()) {
                    try {
                        DebugLogger.logLLMRequestBody(objectMapper.writeValueAsString(requestBody));
                    } catch (Exception e) {
                        log.debug("Failed to serialize request body for debug logging", e);
                    }
                }

                return webClient.post()
                        .uri("/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(requestBody)
                        .retrieve()
                        .bodyToFlux(String.class)
//                        .doOnNext(line -> log.debug("Received SSE line: {}", line))
                        .filter(line -> {
                            // 支持两种格式：1) data: {json}  2) {json}
                            if (line.trim().isEmpty()) return false;
                            if (line.equals("[DONE]")) return false;
                            if (line.equals("data: [DONE]")) return false;
                            return true;
                        })
                        .map(line -> {
                            // 处理 SSE 格式：如果有 data: 前缀则移除
                            if (line.startsWith("data: ")) {
                                String data = line.substring(6).trim();
                                return data.equals("[DONE]") ? null : data;
                            }
                            return line;
                        })
                        .filter(data -> data != null && !data.isEmpty())
                        .flatMap(data -> {
                            // 检查是否已经发生错误，如果是则跳过所有后续数据
                            if (streamProcessor.hasApiError()) {
                                return Mono.empty();
                            }
                            try {
                                ChatCompletionChunk chunk = streamProcessor.parseChunk(data);
                                return Mono.just(chunk);
                            } catch (Exception e) {
                                return Mono.empty();
                            }
                        })
                        // 关键：遇到DONE类型时立即终止流（包含这个DONE chunk）
                        .takeUntil(chunk -> chunk.getType() == ChatCompletionChunk.ChunkType.DONE)
                        // 错误必须向上传播：伪装成 DONE 会让空响应被当作正常完成（run SUCCEEDED 但用户收不到回复）
                        .onErrorResume(e -> {
                            if (e instanceof WebClientResponseException) {
                                WebClientResponseException webEx = (WebClientResponseException) e;
                                log.error("{} streaming API error: status={}, body={}",
                                        providerName, webEx.getStatusCode(), webEx.getResponseBodyAsString());
                                return Flux.error(new IllegalStateException(
                                        providerName + " 流式 API 错误 " + webEx.getStatusCode() + ": "
                                                + extractApiMessage(webEx.getResponseBodyAsString())));
                            }
                            log.error("{} streaming API error", providerName, e);
                            return Flux.error(e);
                        })
                        // 200 响应体内的 API 错误块（type=error）同样按失败处理
                        .concatWith(Flux.defer(() -> streamProcessor.hasApiError()
                                ? Flux.error(new IllegalStateException(providerName + " API 返回错误响应: "
                                + streamProcessor.getApiErrorMessage()))
                                : Flux.empty()));

            } catch (Exception e) {
                log.error("Failed to generate streaming chat completion with {}", providerName, e);
                return Flux.error(new RuntimeException("Failed to generate streaming chat completion", e));
            }
        });
    }

    /**
     * 从 API 错误体中提取 error.message，失败时回退原文。
     */
    private String extractApiMessage(String body) {
        if (body == null || body.isBlank()) return "unknown error";
        try {
            JsonNode node = objectMapper.readTree(body);
            String message = node.path("error").path("message").asText(null);
            return message == null || message.isBlank() ? body : message;
        } catch (Exception e) {
            return body;
        }
    }

    private ObjectNode buildRequestBody(
            String systemPrompt,
            List<Message> history,
            List<Object> tools,
            boolean stream) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", modelName);
        body.put("stream", stream);

        // 构建消息列表
        ArrayNode messages = objectMapper.createArrayNode();

        // 添加系统提示词
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            ObjectNode systemMsg = objectMapper.createObjectNode();
            systemMsg.put("role", "system");
            systemMsg.put("content", systemPrompt);
            messages.add(systemMsg);
        }

        // 添加历史消息
        for (Message msg : history) {
            messages.add(convertMessage(msg));
        }

        body.set("messages", messages);

        // 添加工具定义（仅当提供商支持时）
        if (tools != null && !tools.isEmpty() && supportsTools()) {
            ArrayNode toolsArray = objectMapper.valueToTree(tools);
            body.set("tools", toolsArray);
        }

        return body;
    }

    /**
     * 检查提供商是否支持工具调用
     * Ollama 部分模型不支持，需要特殊处理
     */
    private boolean supportsTools() {
        // // Ollama 默认不支持工具调用
        // if ("Ollama".equals(providerName)) {
        //     return false;
        // }
        return true;
    }

    private JsonNode convertMessage(Message msg) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("role", msg.getRole().getValue());

        boolean hasContent = false;
        boolean hasToolCalls = false;

        // 处理内容
        if (msg.getContent() instanceof String) {
            String content = (String) msg.getContent();
            if (content != null && !content.isEmpty()) {
                node.put("content", content);
                hasContent = true;
            }
        } else if (msg.getContent() instanceof List) {
            // 直接将 List 转换为 JsonNode，避免类型转换问题
            // Jackson 会自动处理 ContentPart 或 LinkedHashMap
            node.set("content", objectMapper.valueToTree(msg.getContent()));
            hasContent = true;
        }

        // 处理工具调用 - 过滤无效的工具调用
        if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
            // 过滤掉无效的工具调用（id或name为空/null的，或者arguments不是有效JSON的）
            List<ToolCall> validToolCalls = msg.getToolCalls().stream()
                    .filter(tc -> tc != null
                            && tc.getId() != null && !tc.getId().isEmpty()
                            && tc.getFunction() != null
                            && tc.getFunction().getName() != null && !tc.getFunction().getName().isEmpty()
                            && isValidJsonArguments(tc.getFunction().getArguments()))
                    .toList();

            if (!validToolCalls.isEmpty()) {
                node.set("tool_calls", objectMapper.valueToTree(validToolCalls));
                hasToolCalls = true;
            }
        }

        // 对于 assistant 消息，确保至少有 content 或 tool_calls
        // 防止因过滤无效 tool_calls 后导致消息不完整，API 返回 "content field is required" 错误
        if ("assistant".equals(msg.getRole().getValue()) && !hasContent && !hasToolCalls) {
            node.put("content", "");
            log.warn("Assistant message has neither content nor valid tool_calls, adding empty content");
        }

        // 处理工具调用ID
        if (msg.getToolCallId() != null) {
            node.put("tool_call_id", msg.getToolCallId());
        }

        // 处理名称
        if (msg.getName() != null) {
            node.put("name", msg.getName());
        }

        return node;
    }

    private ChatCompletionResult parseResponse(JsonNode response) {
        // 防御：部分网关/代理在异常时返回 200 + 错误体，缺少 choices 会导致 NPE
        JsonNode choices = response.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            String errorInfo = response.has("error") ? response.get("error").toString() : response.toString();
            throw new IllegalStateException(
                    providerName + " response has no valid choices: " + errorInfo);
        }
        JsonNode choice = choices.get(0);
        JsonNode message = choice.get("message");
        if (message == null || message.isNull()) {
            throw new IllegalStateException(providerName + " response choice has no message");
        }

        // 解析消息
        Message msg = parseMessage(message);

        // 解析使用统计
        ChatCompletionResult.Usage usage = null;
        if (response.has("usage")) {
            JsonNode usageNode = response.get("usage");
            usage = ChatCompletionResult.Usage.builder()
                    .promptTokens(usageNode.get("prompt_tokens").asInt())
                    .completionTokens(usageNode.get("completion_tokens").asInt())
                    .totalTokens(usageNode.get("total_tokens").asInt())
                    .build();
        }

        return ChatCompletionResult.builder()
                .message(msg)
                .usage(usage)
                .build();
    }

    private Message parseMessage(JsonNode messageNode) {
        String role = messageNode.has("role") ? messageNode.get("role").asText() : "assistant";

        // 处理推理内容（支持多种字段）和普通内容
        StringBuilder contentBuilder = new StringBuilder();

        // 先添加推理内容（如果有）
        // 支持 reasoning_content (DeepSeek) 和 reasoning (Ollama)
        String reasoningContent = null;
        if (messageNode.has("reasoning_content") && !messageNode.get("reasoning_content").isNull()) {
            reasoningContent = messageNode.get("reasoning_content").asText();
        } else if (messageNode.has("reasoning") && !messageNode.get("reasoning").isNull()) {
            reasoningContent = messageNode.get("reasoning").asText();
        }

        if (reasoningContent != null && !reasoningContent.isEmpty()) {
            contentBuilder.append(reasoningContent);
        }

        // 再添加普通内容（如果有）
        if (messageNode.has("content") && !messageNode.get("content").isNull()) {
            String content = messageNode.get("content").asText();
            if (content != null && !content.isEmpty()) {
                if (contentBuilder.length() > 0) {
                    contentBuilder.append("\n");
                }
                contentBuilder.append(content);
            }
        }

        String finalContent = contentBuilder.length() > 0 ? contentBuilder.toString() : null;

        List<ToolCall> toolCalls = null;
        if (messageNode.has("tool_calls")) {
            toolCalls = new ArrayList<>();
            for (JsonNode tc : messageNode.get("tool_calls")) {
                // 防御：部分 OpenAI 兼容 provider 可能省略 id/function 字段，用 path() 避免 NPE
                JsonNode functionNode = tc.path("function");
                String functionName = functionNode.path("name").asText(null);
                if (functionName == null || functionName.isEmpty()) {
                    log.warn("Skipping tool_call without valid function name: {}", tc);
                    continue;
                }
                ToolCall toolCall = ToolCall.builder()
                        .id(tc.path("id").asText("call_" + toolCalls.size()))
                        .type(tc.path("type").asText("function"))
                        .function(FunctionCall.builder()
                                .name(functionName)
                                .arguments(functionNode.path("arguments").asText(""))
                                .build())
                        .build();
                toolCalls.add(toolCall);
            }
        }

        if (toolCalls != null && !toolCalls.isEmpty()) {
            return Message.assistant(finalContent, toolCalls);
        } else {
            return Message.assistant(finalContent);
        }
    }

    /**
     * 校验 arguments 是否为有效的 JSON 格式
     */
    private boolean isValidJsonArguments(String arguments) {
        if (arguments == null || arguments.trim().isEmpty()) {
            log.warn("ToolCall arguments is null or empty");
            return false;
        }

        try {
            objectMapper.readTree(arguments);
            return true;
        } catch (Exception e) {
            log.warn("Invalid JSON format in ToolCall arguments: {}", arguments, e);
            return false;
        }
    }

    /**
     * 应用限流（如果配置了）
     */
    private void applyRateLimit() {
        if (rateLimiter != null) {
            rateLimiter.acquirePermit();
        }
    }
}
