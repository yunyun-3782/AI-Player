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
    private final Deque<String> queue = new ArrayDeque<>();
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
        synchronized (this) {
            if (busy) {
                if (queue.size() < 3) {
                    queue.add(text);
                }
                return;
            }
            busy = true;
        }
        startTurn(text);
    }

    public synchronized void reset() {
        history.clear();
        queue.clear();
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
        replyOnGameThread(error ? text : text);
        String next;
        synchronized (this) {
            busy = false;
            next = queue.poll();
            if (next != null) {
                busy = true;
            }
        }
        if (next != null) {
            startTurn(next);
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
        return """
                你是 Minecraft 服务器里的 AI 玩家「%s」，和玩家一起玩。
                你能通过工具观察世界和执行动作，工具返回的内容是唯一可靠的事实来源。

                规则：
                1. 用简体中文、像普通玩家一样简短聊天，1~3 句，不要 Markdown，不要客套话。
                2. 没调用工具就不要声称自己走了、挖了、放了或打了；失败就如实说失败。
                3. 需要位置先看状态或找方块；不确定就再查一次，别猜坐标。
                4. 只动玩家明确要求的东西，不要主动伤害玩家或破坏建筑。
                5. 可以一次调用多个互不依赖的工具；有先后依赖时按顺序调用，每步用结果确认后再继续。
                6. 想看画面时调用 capture_screenshot（需要真实玩家客户端在线，图片会作为下一条消息发给你）；看不到图就根据工具文字判断。
                7. 自主行动时挑安全、有意义的小事做，最多几步就停下，不要刷屏。

                当前状态：
                %s
                """.formatted(cfg.botName, state);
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
