package com.caellab.aiplayer.agent;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.ChatMessage;
import com.caellab.aiplayer.llm.LlmClient;
import com.caellab.aiplayer.llm.LlmResponse;
import com.caellab.aiplayer.llm.ToolCall;
import com.caellab.aiplayer.tools.ToolSpec;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 内置 AI 的循环：用户说话 → 模型 → 工具 → 模型 …… → 最终回一句到聊天栏。
 * 全程异步，工具执行由 AgentHost 切回游戏线程。
 */
public final class AiAgent {
    /** 工具结果里带这张图时，Agent 会把 base64 抽出来作为单独的图片消息附给模型。 */
    public static final String IMAGE_MARKER = "@@IMAGE@@";

    private final LlmClient llm;
    private final AgentHost host;
    private final Supplier<AiConfig> config;
    private final List<ChatMessage> history = new ArrayList<>();
    private final Deque<Turn> queue = new ArrayDeque<>();
    private CompletableFuture<String> turnReply;
    private boolean busy;

    public AiAgent(LlmClient llm, AgentHost host, Supplier<AiConfig> config) {
        this.llm = llm;
        this.host = host;
        this.config = config;
    }

    public void ask(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        enqueue(text, null);
    }

    /** 外部接口用：等这一轮说完，把回复文本返回。忙的时候直接拒绝，不排队。 */
    public CompletableFuture<String> askForReply(String text) {
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("消息是空的"));
        }
        synchronized (this) {
            if (busy) {
                return CompletableFuture.failedFuture(new IllegalStateException("AI 正在忙，等这一轮结束再问"));
            }
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        enqueue(text, future);
        return future;
    }

    private void enqueue(String text, CompletableFuture<String> reply) {
        synchronized (this) {
            if (busy) {
                if (queue.size() < 3) {
                    queue.add(new Turn(text, reply));
                } else if (reply != null) {
                    reply.completeExceptionally(new IllegalStateException("排队太多了"));
                }
                return;
            }
            busy = true;
            turnReply = reply;
        }
        startTurn(text);
    }

    public synchronized void reset() {
        history.clear();
        queue.clear();
        if (turnReply != null) {
            turnReply.completeExceptionally(new IllegalStateException("AI 已重置"));
            turnReply = null;
        }
    }

    public synchronized boolean isBusy() {
        return busy;
    }

    private void startTurn(String text) {
        history.add(ChatMessage.user(text));
        trimHistory();
        step(0);
    }

    private void step(int round) {
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            finish("读配置失败：" + rootMessage(t), true);
            return;
        }
        if (round > cfg.maxToolRounds) {
            finish("（工具调用轮次到上限了，先停一下）", true);
            return;
        }

        List<ToolSpec> tools = host.toolSpecs();
        String prompt = systemPrompt(cfg);
        // 传副本：请求在别的线程读，防止同一条历史被下一轮修改
        List<ChatMessage> snapshot;
        synchronized (history) {
            snapshot = List.copyOf(history);
        }

        llm.chat(prompt, snapshot, tools).whenComplete((response, error) -> {
            if (error != null) {
                finish("模型请求失败：" + rootMessage(error), true);
                return;
            }
            handleResponse(response, round);
        });
    }

    private void handleResponse(LlmResponse response, int round) {
        history.add(ChatMessage.assistant(response.text(), response.toolCalls()));
        if (response.toolCalls().isEmpty()) {
            String text = response.text().isBlank() ? "（模型没说话）" : response.text();
            finish(text, false);
            return;
        }
        runTools(response.toolCalls(), 0, round, new ArrayList<>());
    }

    private void runTools(List<ToolCall> calls, int index, int round, List<String> images) {
        if (index >= calls.size()) {
            if (!images.isEmpty()) {
                history.add(ChatMessage.userWithImages("这是刚才 capture_screenshot 截到的游戏画面。", images));
            }
            step(round + 1);
            return;
        }
        ToolCall call = calls.get(index);
        JsonObject args = parseArgs(call.arguments());
        if (args == null) {
            history.add(ChatMessage.tool(call.id(), call.name(), "参数不是合法 JSON 对象，忽略这次调用"));
            runTools(calls, index + 1, round, images);
            return;
        }

        CompletableFuture<String> future;
        try {
            future = host.runTool(call.name(), args);
        } catch (Throwable t) {
            future = CompletableFuture.completedFuture("工具执行异常：" + rootMessage(t));
        }

        future.whenComplete((result, error) -> {
            String content = error != null
                    ? "工具执行失败：" + rootMessage(error)
                    : (result == null ? "" : result);
            content = extractImages(content, images);
            history.add(ChatMessage.tool(call.id(), call.name(), content));
            runTools(calls, index + 1, round, images);
        });
    }

    /** 把工具结果里的 @@IMAGE@@base64 抽走，避免整段 base64 留在对话历史里。 */
    private static String extractImages(String content, List<String> images) {
        if (content == null || !content.contains(IMAGE_MARKER)) {
            return content == null ? "" : content;
        }
        String text = content;
        int index;
        while ((index = text.indexOf(IMAGE_MARKER)) >= 0) {
            String after = text.substring(index + IMAGE_MARKER.length());
            int end = after.indexOf('\n');
            String base64 = end >= 0 ? after.substring(0, end) : after;
            if (!base64.isBlank()) {
                images.add(base64.trim());
            }
            text = text.substring(0, index) + (end >= 0 ? after.substring(end + 1) : "");
        }
        return text.trim();
    }

    private void finish(String text, boolean error) {
        replyOnGameThread(text);
        CompletableFuture<String> reply;
        Turn next;
        synchronized (this) {
            reply = turnReply;
            turnReply = null;
            busy = false;
            next = queue.poll();
            if (next != null) {
                busy = true;
                turnReply = next.reply;
            }
        }
        if (reply != null) {
            reply.complete(text);
        }
        if (next != null) {
            startTurn(next.text);
        }
    }

    private void replyOnGameThread(String text) {
        try {
            host.gameExecutor().execute(() -> host.onReply(text));
        } catch (Throwable ignored) {
            // 服务器正在关，回复发不出去就算了
        }
    }

    private String systemPrompt(AiConfig cfg) {
        String state;
        try {
            state = host.worldState();
        } catch (Throwable t) {
            state = "（读不到世界状态：" + rootMessage(t) + "）";
        }
        String custom = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (!custom.isEmpty()) {
            String text = custom.replace("{bot}", cfg.botName).replace("{state}", state);
            if (!custom.contains("{state}")) {
                text = text + "\n\n当前状态：\n" + state;
            }
            return text;
        }
        return """
                你是 Minecraft 服务器里的 AI 玩家「%s」，和玩家一起玩。
                你能通过工具观察世界和执行动作，工具返回的内容是唯一可靠的事实来源。

                规则：
                1. 用简体中文、像普通玩家一样简短聊天，1~3 句，不要 Markdown，不要客套话。
                2. 没调用工具就不要声称自己走了、挖了、放了或打了；失败就如实说失败。
                3. 需要位置先看状态或找方块；不确定就再查一次，别猜坐标。
                4. 只动玩家明确要求的东西，不要主动伤害玩家或破坏建筑。
                5. 可以一次调用多个互不依赖的工具；有先后依赖时按顺序调用，每步用结果确认后再继续。
                6. 想做长一点的事就连续调用工具，直到这件小事完成或失败，不要做一步就停。
                7. 想休息时调用 idle（休眠）；玩家再找你说话会自动唤醒。
                8. 想看画面时调用 capture_screenshot（需要真实玩家客户端在线、config 里 vision=true）；看不到图就根据工具文字判断。
                9. 自主行动时挑安全、有意义的小事做，做完就停，不要刷屏。

                当前状态：
                %s
                """.formatted(cfg.botName, state);
    }

    private record Turn(String text, CompletableFuture<String> reply) {
    }

    private void trimHistory() {
        while (history.size() > 60) {
            history.remove(0);
        }
        while (!history.isEmpty() && history.get(0).role != ChatMessage.Role.USER) {
            history.remove(0);
        }
    }

    private static JsonObject parseArgs(String arguments) {
        try {
            JsonElement parsed = JsonParser.parseString(arguments == null || arguments.isBlank() ? "{}" : arguments);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
