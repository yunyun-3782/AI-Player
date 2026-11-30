package com.caellab.aiplayer.llm;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.tools.ToolSpec;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 模型请求层。默认 OpenAI 兼容（/chat/completions），wire=anthropic 的走 Messages API。
 * 和 XCE 一样：供应商差异是数据，请求体用纯函数拼，流式工具参数不做（这里是一次性返回）。
 */
public final class LlmClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("aiplayer");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Supplier<AiConfig> config;

    public LlmClient(Supplier<AiConfig> config) {
        this.config = config;
    }

    public CompletableFuture<LlmResponse> chat(String systemPrompt, List<ChatMessage> history, List<ToolSpec> tools) {
        return chat(systemPrompt, history, tools, null);
    }

    /**
     * thinking 为 null 时按配置（auto 视为开），TRUE/FALSE 强制开/关。
     * 只有 DeepSeek 系接口认这个参数，别的供应商原样跳过。
     */
    public CompletableFuture<LlmResponse> chat(String systemPrompt, List<ChatMessage> history, List<ToolSpec> tools,
                                               Boolean thinking) {
        return chat(systemPrompt, history, tools, thinking, List.of());
    }

    /**
     * tail 是只在这一次请求里追加的消息（实时状态、截图）：不写进历史，
     * 历史前缀才能保持逐字节一致，供应商的前缀缓存才有机会命中。
     */
    public CompletableFuture<LlmResponse> chat(String systemPrompt, List<ChatMessage> history, List<ToolSpec> tools,
                                               Boolean thinking, List<ChatMessage> tail) {
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
        String key = cfg.effectiveApiKey();
        if (key.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("还没有设置 API Key"));
        }

        boolean anthropic = "anthropic".equalsIgnoreCase(cfg.wire);
        boolean think = resolveThinking(cfg, thinking);
        List<ChatMessage> messages;
        if (tail == null || tail.isEmpty()) {
            messages = List.copyOf(history);
        } else {
            List<ChatMessage> merged = new ArrayList<>(history.size() + tail.size());
            merged.addAll(history);
            merged.addAll(tail);
            messages = List.copyOf(merged);
        }
        int tailSize = tail == null ? 0 : tail.size();
        JsonObject body = anthropic
                ? buildAnthropicBody(cfg, systemPrompt, messages, tools, think, tailSize)
                : buildOpenAiBody(cfg, systemPrompt, messages, tools, think);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint(cfg)))
                .timeout(Duration.ofSeconds(Math.max(20, Math.min(300, cfg.requestTimeoutSeconds))))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("User-Agent", "aiplayer/0.1")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        if (anthropic) {
            builder.header("x-api-key", key);
            builder.header("anthropic-version", "2023-06-01");
        } else {
            builder.header("Authorization", "Bearer " + key);
        }

        return HTTP.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> {
                    String text = response.body() == null ? "" : response.body();
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new IllegalStateException("HTTP " + response.statusCode() + "："
                                + excerpt(text));
                    }
                    return anthropic ? parseAnthropic(text) : parseOpenAi(text);
                });
    }

    /** DeepSeek 的思考开关；别的供应商不认，直接不开。 */
    private static boolean resolveThinking(AiConfig cfg, Boolean thinking) {
        if (!supportsThinking(cfg)) {
            return false;
        }
        if (thinking != null) {
            return thinking;
        }
        String mode = cfg.thinking == null ? "auto" : cfg.thinking.trim().toLowerCase(java.util.Locale.ROOT);
        return !"off".equals(mode);
    }

    private static boolean supportsThinking(AiConfig cfg) {
        String provider = cfg.provider == null ? "" : cfg.provider.toLowerCase(java.util.Locale.ROOT);
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.toLowerCase(java.util.Locale.ROOT);
        return provider.contains("deepseek") || base.contains("deepseek");
    }

    private static String effort(AiConfig cfg) {
        return "max".equalsIgnoreCase(cfg.reasoningEffort == null ? "" : cfg.reasoningEffort.trim()) ? "max" : "high";
    }

    private static String endpoint(AiConfig cfg) {
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if ("anthropic".equalsIgnoreCase(cfg.wire)) {
            if (base.endsWith("/v1/messages")) return base;
            if (base.endsWith("/v1")) return base + "/messages";
            return base + "/v1/messages";
        }
        if (base.endsWith("/chat/completions")) return base;
        return base + "/chat/completions";
    }

    // ------------------------------------------------------------------
    // OpenAI 兼容
    // ------------------------------------------------------------------

    private static JsonObject buildOpenAiBody(AiConfig cfg, String systemPrompt, List<ChatMessage> history,
                                              List<ToolSpec> tools, boolean think) {
        JsonArray messages = new JsonArray();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            JsonObject system = new JsonObject();
            system.addProperty("role", "system");
            system.addProperty("content", systemPrompt);
            messages.add(system);
        }
        for (ChatMessage message : history) {
            switch (message.role) {
                case USER -> {
                    JsonObject json = new JsonObject();
                    json.addProperty("role", "user");
                    if (message.images.isEmpty()) {
                        json.addProperty("content", message.text);
                    } else {
                        JsonArray content = new JsonArray();
                        if (!message.text.isBlank()) {
                            JsonObject text = new JsonObject();
                            text.addProperty("type", "text");
                            text.addProperty("text", message.text);
                            content.add(text);
                        }
                        for (String image : message.images) {
                            JsonObject imageUrl = new JsonObject();
                            imageUrl.addProperty("url", dataUrl(image));
                            JsonObject part = new JsonObject();
                            part.addProperty("type", "image_url");
                            part.add("image_url", imageUrl);
                            content.add(part);
                        }
                        json.add("content", content);
                    }
                    messages.add(json);
                }
                case ASSISTANT -> {
                    JsonObject json = new JsonObject();
                    json.addProperty("role", "assistant");
                    if (message.text.isBlank()) {
                        json.add("content", JsonNull.INSTANCE);
                    } else {
                        json.addProperty("content", message.text);
                    }
                    // 带 tools 的请求要求把历史思维链回传，不然上下文会断开
                    if (!message.reasoning.isBlank()) {
                        json.addProperty("reasoning_content", message.reasoning);
                    }
                    if (!message.toolCalls.isEmpty()) {
                        JsonArray calls = new JsonArray();
                        for (ToolCall call : message.toolCalls) {
                            JsonObject function = new JsonObject();
                            function.addProperty("name", call.name());
                            function.addProperty("arguments", call.arguments());
                            JsonObject callJson = new JsonObject();
                            callJson.addProperty("id", call.id());
                            callJson.addProperty("type", "function");
                            callJson.add("function", function);
                            calls.add(callJson);
                        }
                        json.add("tool_calls", calls);
                    }
                    messages.add(json);
                }
                case TOOL -> {
                    JsonObject json = new JsonObject();
                    json.addProperty("role", "tool");
                    json.addProperty("tool_call_id", message.toolCallId);
                    json.addProperty("content", message.text);
                    messages.add(json);
                }
            }
        }

        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.model);
        body.add("messages", messages);
        body.addProperty("temperature", clamp(cfg.temperature, 0.0, 2.0));
        // 思考模式的思维链也算在 max_tokens 里，给太小会把正常回答挤没
        body.addProperty("max_tokens", think ? Math.max(cfg.maxTokens, 8192) : cfg.maxTokens);
        body.addProperty("stream", false);
        if (supportsThinking(cfg)) {
            // none 关闭思考模式；thinking 模式下 temperature 不生效，留着也无害
            body.addProperty("reasoning_effort", think ? effort(cfg) : "none");
        }
        if (!tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            for (ToolSpec tool : tools) {
                toolArray.add(tool.toOpenAiTool());
            }
            body.add("tools", toolArray);
            body.addProperty("tool_choice", "auto");
        }
        return body;
    }

    private static LlmResponse parseOpenAi(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        checkApiError(root);
        logCacheUsage(root, false);
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new IllegalStateException("模型没有返回 choices：" + excerpt(body));
        }
        JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        if (message == null) {
            throw new IllegalStateException("模型返回里没有 message：" + excerpt(body));
        }
        String text = readContent(message.get("content"));
        List<ToolCall> calls = new ArrayList<>();
        JsonArray toolCalls = message.getAsJsonArray("tool_calls");
        if (toolCalls != null) {
            for (JsonElement element : toolCalls) {
                JsonObject call = element.getAsJsonObject();
                JsonObject function = call.getAsJsonObject("function");
                if (function == null) continue;
                String id = call.has("id") ? call.get("id").getAsString() : "call_" + calls.size();
                String name = function.has("name") ? function.get("name").getAsString() : "";
                String arguments = function.has("arguments") ? function.get("arguments").getAsString() : "{}";
                calls.add(new ToolCall(id, name, arguments));
            }
        }
        return new LlmResponse(text, calls, readReasoning(message));
    }

    private static String readReasoning(JsonObject message) {
        JsonElement reasoning = message.get("reasoning_content");
        return reasoning == null || reasoning.isJsonNull() ? "" : reasoning.getAsString();
    }

    private static String readContent(JsonElement content) {
        if (content == null || content.isJsonNull()) return "";
        if (content.isJsonPrimitive()) return content.getAsString();
        if (content.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement element : content.getAsJsonArray()) {
                if (element.isJsonObject()) {
                    JsonObject part = element.getAsJsonObject();
                    if (part.has("text")) {
                        sb.append(part.get("text").getAsString());
                    }
                }
            }
            return sb.toString();
        }
        return "";
    }

    // ------------------------------------------------------------------
    // Anthropic Messages
    // ------------------------------------------------------------------

    private static JsonObject buildAnthropicBody(AiConfig cfg, String systemPrompt, List<ChatMessage> history,
                                                 List<ToolSpec> tools, boolean think, int tailSize) {
        JsonArray messages = new JsonArray();
        // 历史部分先拼，末尾打一个缓存断点：下一轮请求能从这里接着命中
        int cachedEnd = Math.max(0, history.size() - Math.max(0, tailSize));
        for (int i = 0; i < cachedEnd; i++) {
            appendAnthropicMessage(messages, history.get(i));
        }
        markCacheable(messages);
        for (int i = cachedEnd; i < history.size(); i++) {
            appendAnthropicMessage(messages, history.get(i));
        }

        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.model);
        body.addProperty("max_tokens", cfg.maxTokens);
        body.addProperty("temperature", clamp(cfg.temperature, 0.0, 1.0));
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            JsonObject block = textBlock(systemPrompt);
            block.add("cache_control", ephemeralCache());
            JsonArray system = new JsonArray();
            system.add(block);
            body.add("system", system);
        }
        if (supportsThinking(cfg)) {
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", think ? effort(cfg) : "none");
            body.add("reasoning", reasoning);
        }
        body.add("messages", messages);
        if (!tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            for (int i = 0; i < tools.size(); i++) {
                JsonObject tool = tools.get(i).toAnthropicTool();
                // 断点打在最后一个工具上，整个工具块一起进缓存
                if (i == tools.size() - 1) {
                    tool.add("cache_control", ephemeralCache());
                }
                toolArray.add(tool);
            }
            body.add("tools", toolArray);
        }
        return body;
    }

    private static JsonObject ephemeralCache() {
        JsonObject cache = new JsonObject();
        cache.addProperty("type", "ephemeral");
        return cache;
    }

    private static void markCacheable(JsonArray messages) {
        if (messages.isEmpty()) {
            return;
        }
        JsonArray content = messages.get(messages.size() - 1).getAsJsonObject().getAsJsonArray("content");
        if (content == null || content.isEmpty()) {
            return;
        }
        JsonElement last = content.get(content.size() - 1);
        if (last.isJsonObject()) {
            last.getAsJsonObject().add("cache_control", ephemeralCache());
        }
    }

    private static void appendAnthropicMessage(JsonArray messages, ChatMessage message) {
        switch (message.role) {
            case USER -> {
                JsonObject json = new JsonObject();
                json.addProperty("role", "user");
                JsonArray content = new JsonArray();
                if (!message.text.isBlank()) {
                    content.add(textBlock(message.text));
                }
                for (String image : message.images) {
                    JsonObject source = new JsonObject();
                    source.addProperty("type", "base64");
                    source.addProperty("media_type", "image/png");
                    source.addProperty("data", rawBase64(image));
                    JsonObject block = new JsonObject();
                    block.addProperty("type", "image");
                    block.add("source", source);
                    content.add(block);
                }
                if (content.isEmpty()) {
                    content.add(textBlock(""));
                }
                json.add("content", content);
                appendMerged(messages, json);
            }
            case ASSISTANT -> {
                JsonObject json = new JsonObject();
                json.addProperty("role", "assistant");
                JsonArray content = new JsonArray();
                if (!message.text.isBlank()) {
                    content.add(textBlock(message.text));
                }
                for (ToolCall call : message.toolCalls) {
                    JsonObject use = new JsonObject();
                    use.addProperty("type", "tool_use");
                    use.addProperty("id", call.id());
                    use.addProperty("name", call.name());
                    use.add("input", parseInput(call.arguments()));
                    content.add(use);
                }
                json.add("content", content);
                appendMerged(messages, json);
            }
            case TOOL -> {
                JsonObject result = new JsonObject();
                result.addProperty("type", "tool_result");
                result.addProperty("tool_use_id", message.toolCallId);
                result.addProperty("content", message.text);
                JsonObject json = new JsonObject();
                json.addProperty("role", "user");
                JsonArray content = new JsonArray();
                content.add(result);
                json.add("content", content);
                appendMerged(messages, json);
            }
        }
    }

    private static void appendMerged(JsonArray messages, JsonObject message) {
        if (!messages.isEmpty()) {
            JsonObject last = messages.get(messages.size() - 1).getAsJsonObject();
            if (last.get("role").getAsString().equals(message.get("role").getAsString())) {
                JsonArray merged = last.getAsJsonArray("content");
                for (JsonElement element : message.getAsJsonArray("content")) {
                    merged.add(element);
                }
                return;
            }
        }
        messages.add(message);
    }

    private static JsonObject textBlock(String text) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text == null ? "" : text);
        return block;
    }

    private static String dataUrl(String image) {
        return image.startsWith("data:") ? image : "data:image/png;base64," + image;
    }

    private static String rawBase64(String image) {
        if (image.startsWith("data:")) {
            int comma = image.indexOf(',');
            if (comma >= 0) {
                return image.substring(comma + 1);
            }
        }
        return image;
    }

    private static JsonObject parseInput(String arguments) {
        try {
            JsonElement parsed = JsonParser.parseString(arguments == null || arguments.isBlank() ? "{}" : arguments);
            if (parsed.isJsonObject()) {
                return parsed.getAsJsonObject();
            }
        } catch (RuntimeException ignored) {
            // 参数坏了就当空对象，模型下一轮会看到工具报错
        }
        return new JsonObject();
    }

    private static LlmResponse parseAnthropic(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        checkApiError(root);
        logCacheUsage(root, true);
        JsonArray content = root.getAsJsonArray("content");
        if (content == null) {
            throw new IllegalStateException("模型返回里没有 content：" + excerpt(body));
        }
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        for (JsonElement element : content) {
            if (!element.isJsonObject()) continue;
            JsonObject block = element.getAsJsonObject();
            String type = block.has("type") ? block.get("type").getAsString() : "";
            if ("text".equals(type) && block.has("text")) {
                text.append(block.get("text").getAsString());
            } else if ("tool_use".equals(type)) {
                String id = block.has("id") ? block.get("id").getAsString() : "tool_" + calls.size();
                String name = block.has("name") ? block.get("name").getAsString() : "";
                JsonElement input = block.get("input");
                String arguments = input == null || input.isJsonNull() ? "{}" : input.toString();
                calls.add(new ToolCall(id, name, arguments));
            }
        }
        StringBuilder reasoning = new StringBuilder();
        for (JsonElement element : content) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject block = element.getAsJsonObject();
            String type = block.has("type") ? block.get("type").getAsString() : "";
            if (("thinking".equals(type) || "reasoning".equals(type)) && block.has("thinking")) {
                reasoning.append(block.get("thinking").getAsString());
            }
        }
        return new LlmResponse(text.toString(), calls, reasoning.toString());
    }

    // ------------------------------------------------------------------

    /** 把这次的缓存命中情况打进日志，方便直接看命中率是不是正常（理想 >95%）。 */
    private static void logCacheUsage(JsonObject root, boolean anthropic) {
        try {
            JsonObject usage = root.getAsJsonObject("usage");
            if (usage == null) {
                return;
            }
            long hit = -1;
            long miss = -1;
            if (anthropic) {
                hit = longValue(usage, "cache_read_input_tokens");
                miss = longValue(usage, "cache_creation_input_tokens");
            } else {
                hit = longValue(usage, "prompt_cache_hit_tokens");
                JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
                if (hit < 0 && details != null) {
                    hit = longValue(details, "cached_tokens");
                }
                long total = longValue(usage, "prompt_tokens");
                if (hit >= 0 && total > hit) {
                    miss = total - hit;
                }
                if (miss < 0) {
                    miss = longValue(usage, "prompt_cache_miss_tokens");
                }
            }
            if (hit < 0 && miss < 0) {
                return;
            }
            long cached = Math.max(0, hit);
            long sum = cached + Math.max(0, miss);
            String rate = sum > 0 ? String.format(java.util.Locale.ROOT, "%.1f%%", cached * 100.0 / sum) : "-";
            LOGGER.info("上下文缓存：命中 {} / {} tokens（{}）", cached, sum, rate);
        } catch (Throwable ignored) {
            // usage 字段各家不一样，读不出来就算了
        }
    }

    private static long longValue(JsonObject json, String key) {
        JsonElement element = json.get(key);
        return element == null || element.isJsonNull() ? -1 : element.getAsLong();
    }

    private static void checkApiError(JsonObject root) {
        if (root.has("error")) {
            JsonElement error = root.get("error");
            String message = error.isJsonObject() && error.getAsJsonObject().has("message")
                    ? error.getAsJsonObject().get("message").getAsString()
                    : error.toString();
            throw new IllegalStateException("接口报错：" + message);
        }
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String excerpt(String text) {
        if (text == null) return "";
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() <= 500 ? oneLine : oneLine.substring(0, 500) + "...";
    }
}
