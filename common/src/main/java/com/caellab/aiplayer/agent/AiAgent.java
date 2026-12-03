package com.caellab.aiplayer.agent;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.ChatMessage;
import com.caellab.aiplayer.llm.LlmClient;
import com.caellab.aiplayer.llm.LlmResponse;
import com.caellab.aiplayer.llm.ToolCall;
import com.caellab.aiplayer.memory.MemoryStore;
import com.caellab.aiplayer.tools.ToolSpec;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置 AI 的循环：用户说话 → 模型 → 工具 → 模型 …… → 最终回一句到聊天栏。
 * 全程异步，工具执行由 AgentHost 切回游戏线程。
 */
public final class AiAgent {
    private static final Logger LOGGER = LoggerFactory.getLogger("aiplayer");
    /** 工具结果里带这张图时，Agent 会把 base64 抽出来作为单独的图片消息附给模型。 */
    public static final String IMAGE_MARKER = "@@IMAGE@@";
    /** 同一批工具之间至少隔这么多 tick，不然一堆动作会挤在同一个游戏 tick 里跑完。 */
    private static final int ACTION_GAP_TICKS = 3;
    /** 单条工具结果最多留这么多字，scan/find 那种长输出没必要每轮都重发。 */
    private static final int TOOL_RESULT_LIMIT = 1200;
    /** 读记忆/时间线/聊天这种「模型主动要的信息」允许更长，不然读了个寂寞。 */
    private static final int TOOL_RESULT_LIMIT_LONG = 8000;
    /** 交接文档是「另一个人生」，允许读全文。 */
    private static final int TOOL_RESULT_LIMIT_HANDOVER = 16000;
    /** 历史总字数预算，超了就从最老的整段对话开始丢（丢之前归档进 journal）。 */
    private static final int HISTORY_CHAR_BUDGET = 30000;
    /** 一个任务最多自动接着做多少轮，防止模型自己把自己锁死在死循环里。 */
    private static final int MAX_TASK_CONTINUES = 30;
    /** 两次自动续跑之间歇多久（tick），给玩家插话的机会。 */
    private static final int TASK_CONTINUE_TICKS = 60;
    /** 模型漏在正文里的 <||DSML||>parameter 标记。 */
    private static final Pattern PARAM_PATTERN = Pattern.compile("parameter\\s+name=\"([^\"]+)\"[^>]*>([^<]*)");

    private final LlmClient llm;
    private final AgentHost host;
    private final Supplier<AiConfig> config;
    private final List<ChatMessage> history = new ArrayList<>();
    private final Deque<Turn> queue = new ArrayDeque<>();
    private final Map<String, Integer> turnRepeats = new HashMap<>();
    private CompletableFuture<String> turnReply;
    private volatile boolean turnAutoReply = true;
    private volatile boolean turnSentChat;
    private volatile int turnMaxRounds = 16;
    private volatile boolean turnYielding;
    private volatile boolean turnQuick;
    /** 感知轮次：不主动发言，只让模型决定要不要动/说话。 */
    private volatile boolean turnSilent;
    private volatile boolean yieldRequested;
    /** 有玩家消息在等：这期间别启动任务续跑，免得聊天又被顶到 16 轮之后。 */
    private volatile boolean playerWaiting;
    private boolean busy;
    /** 正在飞的模型请求；玩家说话时直接掐掉，不用干等它想完或者超时。 */
    private CompletableFuture<LlmResponse> activeRequest;
    /** 每开始或中止一轮就加一，旧请求的回调看到对不上就直接丢掉。 */
    private int turnSeq;

    /** 当前长期目标。玩家给的任务、模型自己 set_task 的目标都记在这，没做完就自动接着做。 */
    private volatile String task;
    private volatile long taskSince;
    /** 任务实际运行了多久（只累计正常服务器 tick 的间隔，暂停和长卡顿不算）。 */
    private volatile long taskActiveMillis;
    private volatile long lastTickMillis;
    private volatile int taskContinues;
    /** 有旧对话被归档进 journal，下一轮提醒模型整理进长期记忆。 */
    private volatile boolean pendingMemoryDigest;
    /** 死亡/重生/上线这种系统事件先攒着，等当前工具链跑完再插进对话，别打断 tool_call 配对。 */
    private final List<String> pendingEvents = new ArrayList<>();
    /** 刚截的图：只作为下一次请求的尾部临时消息附上，永不写进历史（否则每步重发，贵且破坏缓存）。 */
    private final List<String> pendingImages = new ArrayList<>();

    public AiAgent(LlmClient llm, AgentHost host, Supplier<AiConfig> config) {
        this.llm = llm;
        this.host = host;
        this.config = config;
    }

    public void ask(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        playerWaiting = false;
        enqueue(text, null, true, config.get().maxToolRounds, false, false);
    }

    /** 自主行动：玩家一说话就让它提前收尾，别占着位置让聊天等半天。 */
    public void askAutonomy(String text, int maxRounds) {
        if (text == null || text.isBlank()) {
            return;
        }
        enqueue(text, null, true, Math.max(1, maxRounds), true, false);
    }

    /**
     * 感知推送（有怪靠近、玩家受伤、刚挨打）：只给几步工具预算，且不自动发聊天栏，
     * 模型该跑就跑、该打就打，想说话自己调 send_chat。
     */
    public void alert(String text, int maxRounds) {
        if (text == null || text.isBlank()) {
            return;
        }
        enqueue(text, null, false, Math.max(1, maxRounds), true, true);
    }

    /** 玩家在说话：当前的自主行动做完手上这一步就收尾。 */
    public void requestYield() {
        playerWaiting = true;
        yieldRequested = true;
    }

    /**
     * 玩家说话时叫停自主/任务/感知轮次：正在飞的模型请求直接取消，不等它想完。
     * 正在跑工具的话只打个让位标记，由 runTools 在下一个工具前收尾。
     */
    public boolean interruptForChat() {
        CompletableFuture<LlmResponse> request;
        synchronized (this) {
            if (!busy || (!turnYielding && !turnSilent)) {
                return false;
            }
            turnSeq++;
            request = activeRequest;
            activeRequest = null;
        }
        if (request != null) {
            request.cancel(true);
            finish("", false);
        } else {
            yieldRequested = true;
        }
        return true;
    }

    /** 记下一个长期目标，没完成就自动接着做。同一个目标重复记不会重置续跑预算。 */
    public synchronized void setTask(String goal) {
        if (goal == null || goal.isBlank()) {
            return;
        }
        String text = goal.trim();
        if (text.equals(task)) {
            return;
        }
        task = text;
        taskSince = System.currentTimeMillis();
        taskActiveMillis = 0;
        lastTickMillis = taskSince;
        taskContinues = 0;
        Timeline.get().record("task", "新任务：" + text);
    }

    /** 任务收尾：完成、失败、或者被别的目标替代。 */
    public synchronized String finishTask(String result) {
        String goal = task;
        task = null;
        taskActiveMillis = 0;
        taskContinues = 0;
        if (goal == null) {
            return "当前没有挂着的任务";
        }
        Timeline.get().record("task", "任务结束：" + shortGoal(goal)
                + (result == null || result.isBlank() ? "" : "（" + shortLine(result) + "）"));
        return "任务已结束：" + goal + (result == null || result.isBlank() ? "" : "（" + result + "）");
    }

    public boolean hasTask() {
        return task != null;
    }

    public synchronized String taskLine() {
        return task == null ? "" : "当前任务：" + task;
    }

    /** 存档用：当前任务的原文和开始时间。 */
    public synchronized String taskText() {
        return task;
    }

    public synchronized long taskSince() {
        return taskSince;
    }

    /** 从存档恢复任务，不算新任务、也不重置进度。 */
    public synchronized void restoreTask(String goal, long since) {
        restoreTask(goal, since, 0L);
    }

    public synchronized void restoreTask(String goal, long since, long activeMillis) {
        if (goal == null || goal.isBlank()) {
            return;
        }
        task = goal.trim();
        taskSince = since > 0 ? since : System.currentTimeMillis();
        taskActiveMillis = Math.max(0L, activeMillis);
        lastTickMillis = System.currentTimeMillis();
        taskContinues = 0;
    }

    /** 每个服务器 tick 调一次；暂停/卡顿造成的大间隔不计入任务运行时间。 */
    public void onGameTick() {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (task != null && lastTickMillis > 0) {
                long gap = now - lastTickMillis;
                if (gap > 0 && gap <= 250) {
                    taskActiveMillis += gap;
                }
            }
            lastTickMillis = now;
        }
    }

    public synchronized long taskActiveMillis() {
        return taskActiveMillis;
    }

    /** 从存档恢复任务后，进世界先给模型一个开头，别干等着玩家催。 */
    public void resumeTask() {
        String goal;
        synchronized (this) {
            goal = task;
            if (goal == null || busy) {
                return;
            }
        }
        enqueue("（接着上次存档里的任务）目标：" + goal
                + "\n先看当前状态、最近事件和时间线，判断上次做到哪一步，然后直接继续。"
                + "别重新开始、别问玩家到哪了，也别只说「卡住了」；做不下去就 finish_task 说明原因。",
                null, true, config.get().maxToolRounds, true, false);
    }

    /** 给外部 Agent 看的完整系统提示词（和内置模型用的是同一份）。 */
    public String promptText() {
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            cfg = new AiConfig();
        }
        return systemPrompt(cfg);
    }

    /**
     * 玩家聊天监听：只给几步工具预算，最终文本不自动发聊天栏，
     * 由模型自己决定是否调用 send_chat 回复（可以分多条）。
     */
    public void askChat(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        playerWaiting = false;
        enqueue(text, null, false, Math.min(4, Math.max(1, config.get().maxToolRounds)), false, false);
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
        playerWaiting = false;
        enqueue(text, future, true, config.get().maxToolRounds, false, false);
        return future;
    }

    private void enqueue(String text, CompletableFuture<String> reply, boolean autoReply, int maxRounds,
                         boolean yielding, boolean silent) {
        synchronized (this) {
            if (busy) {
                if (queue.size() < 3) {
                    queue.add(new Turn(text, reply, autoReply, maxRounds, yielding, silent));
                } else if (reply != null) {
                    reply.completeExceptionally(new IllegalStateException("排队太多了"));
                }
                return;
            }
            busy = true;
            turnSeq++;
            turnReply = reply;
            turnAutoReply = autoReply;
            turnSentChat = false;
            turnMaxRounds = maxRounds;
            turnYielding = yielding;
            turnSilent = silent;
            turnQuick = !autoReply;
            yieldRequested = false;
            turnRepeats.clear();
        }
        startTurn(text);
    }

    public synchronized void reset() {
        history.clear();
        queue.clear();
        turnRepeats.clear();
        turnSeq++;
        if (activeRequest != null) {
            activeRequest.cancel(true);
            activeRequest = null;
        }
        synchronized (pendingEvents) {
            pendingEvents.clear();
        }
        synchronized (pendingImages) {
            pendingImages.clear();
        }
        pendingMemoryDigest = false;
        task = null;
        taskContinues = 0;
        if (turnReply != null) {
            turnReply.completeExceptionally(new IllegalStateException("AI 已重置"));
            turnReply = null;
        }
        // 不把 busy 放掉的话，机器人死了重生之后 AI 会一直卡在“忙”上
        busy = false;
        turnYielding = false;
        turnSilent = false;
        yieldRequested = false;
        playerWaiting = false;
    }

    public synchronized boolean isBusy() {
        return busy;
    }

    /** 玩家有话说、还没轮到它回：自主行动先让位。 */
    public boolean isPlayerWaiting() {
        return playerWaiting;
    }

    private void startTurn(String text) {
        List<String> events;
        synchronized (pendingEvents) {
            events = new ArrayList<>(pendingEvents);
            pendingEvents.clear();
        }
        synchronized (history) {
            // 死亡/重生这类事件不能在工具调用中间插话，等这一轮真正结束时再放进来
            for (String event : events) {
                history.add(ChatMessage.user(stamp(event)));
            }
            history.add(ChatMessage.user(stamp(text)));
        }
        trimHistory();
        step(0);
    }

    private void queueEvent(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        synchronized (pendingEvents) {
            pendingEvents.add(text);
            while (pendingEvents.size() > 6) {
                pendingEvents.remove(0);
            }
        }
    }

    /** 每条对话/工具结果前都打上真实时间，跨回合也能拼出先后顺序。 */
    private String stamp(String text) {
        String tag;
        try {
            tag = host.clockTag();
        } catch (Throwable t) {
            tag = Timeline.clock(System.currentTimeMillis());
        }
        return "[" + tag + "] " + (text == null ? "" : text);
    }

    private void step(int round) {
        // 玩家在说话：手上的动作做完就收尾，把位置让给聊天
        if (yieldRequested) {
            yieldRequested = false;
            if (turnYielding) {
                finish("", false);
                return;
            }
        }
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            finish("读配置失败：" + rootMessage(t), true);
            return;
        }
        if (round > turnMaxRounds) {
            if (turnAutoReply && task != null) {
                // 还在做长期任务：这不是「做太久了」，只是这一段的工具步数用完了。
                // 记个检查点直接收尾，任务续跑会把模型叫回来接着干，玩家看不到那句扫兴的话。
                checkpoint();
                finish("", false);
                return;
            }
            if (turnAutoReply) {
                summarize();
            } else {
                finish("", false);
            }
            return;
        }

        List<ToolSpec> tools = host.toolSpecs();
        String prompt = systemPrompt(cfg);
        List<ChatMessage> tail = tailMessages();
        // 传副本：请求在别的线程读，防止同一条历史被下一轮修改
        List<ChatMessage> snapshot;
        synchronized (history) {
            snapshot = List.copyOf(history);
        }

        long startedAt = System.currentTimeMillis();
        int seq;
        synchronized (this) {
            if (!busy) {
                return;
            }
            seq = turnSeq;
        }
        CompletableFuture<LlmResponse> request =
                llm.chat(prompt, snapshot, tools, thinkingFor(round), tail);
        synchronized (this) {
            if (seq != turnSeq) {
                request.cancel(true);
                return;
            }
            if (!request.isDone()) {
                activeRequest = request;
            }
        }
        request.whenComplete((response, error) -> {
            synchronized (this) {
                if (seq != turnSeq) {
                    // 这一轮已经被玩家说话打断，迟到的结果直接丢掉
                    return;
                }
                activeRequest = null;
            }
            long elapsed = System.currentTimeMillis() - startedAt;
            if (elapsed > 8000) {
                LOGGER.warn("模型响应慢：{} ms（第 {} 轮，{} 个工具，{} 字上下文）",
                        elapsed, round, tools.size(), prompt.length());
            }
            if (error != null) {
                finish("模型请求失败：" + rootMessage(error), true);
                return;
            }
            handleResponse(response, round);
        });
    }

    private void handleResponse(LlmResponse response, int round) {
        // 有些供应商会把工具调用混进正文（DeepSeek 的 <||DSML||> 标记），
        // 这里能捞回来就当成真的工具调用执行，捞不回来就丢掉，绝不当聊天发出去
        String text = stripToolMarkup(response.text());
        List<ToolCall> calls = response.toolCalls();
        if (calls.isEmpty()) {
            calls = parseToolMarkup(response.text());
        }
        history.add(ChatMessage.assistant(text, calls, response.reasoning()));
        if (calls.isEmpty() && !text.isBlank()) {
            Timeline.get().record("ai", shortLine(text));
        }
        if (calls.isEmpty()) {
            finish(text.isBlank() ? "（模型没说话）" : text, false);
            return;
        }
        runTools(calls, 0, round, new ArrayList<>());
    }

    /** 模型把工具调用写进正文时的特征。 */
    private static boolean looksLikeToolMarkup(String text) {
        return text != null && (text.contains("DSML") || text.contains("invoke name=\""));
    }

    /** 去掉正文里的工具调用标记，只留下模型真说的话。 */
    private static String stripToolMarkup(String text) {
        if (text == null) {
            return "";
        }
        if (!looksLikeToolMarkup(text)) {
            return text;
        }
        int cut = text.indexOf("DSML");
        if (cut >= 0) {
            int start = text.lastIndexOf('<', cut);
            return text.substring(0, start < 0 ? cut : start).trim();
        }
        int start = text.indexOf("invoke name=\"");
        int lineStart = text.lastIndexOf('\n', start);
        return text.substring(0, lineStart < 0 ? start : lineStart).trim();
    }

    /** 把漏在正文里的工具调用捞出来，转成正常的 tool_calls。 */
    private static List<ToolCall> parseToolMarkup(String text) {
        if (!looksLikeToolMarkup(text)) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>();
        String[] chunks = text.split("invoke\\s+name=\"");
        for (int i = 1; i < chunks.length; i++) {
            String chunk = chunks[i];
            int quote = chunk.indexOf('"');
            if (quote <= 0) {
                continue;
            }
            String name = chunk.substring(0, quote).trim();
            if (name.isEmpty()) {
                continue;
            }
            JsonObject args = new JsonObject();
            Matcher matcher = PARAM_PATTERN.matcher(chunk);
            while (matcher.find()) {
                String key = matcher.group(1);
                String value = matcher.group(2).trim();
                if (value.matches("-?\\d+")) {
                    args.addProperty(key, Long.parseLong(value));
                } else if (value.matches("-?\\d*\\.\\d+")) {
                    args.addProperty(key, Double.parseDouble(value));
                } else {
                    args.addProperty(key, value);
                }
            }
            calls.add(new ToolCall("markup_" + i, name, args.toString()));
        }
        return calls;
    }

    private void runTools(List<ToolCall> calls, int index, int round, List<String> images) {
        if (yieldRequested && turnYielding) {
            // 玩家在说话：这一批剩下的动作不做了，但每个 tool_call 都得补个结果，
            // 不然历史里会留下没有结果的调用，下一轮请求直接报错。
            for (int i = index; i < calls.size(); i++) {
                ToolCall skipped = calls.get(i);
                history.add(ChatMessage.tool(skipped.id(), skipped.name(), "玩家在说话，这一步没执行就停下了"));
            }
            yieldRequested = false;
            finish("", false);
            return;
        }
        if (index >= calls.size()) {
            if (!images.isEmpty()) {
                synchronized (pendingImages) {
                    pendingImages.clear();
                    pendingImages.addAll(images);
                }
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

        String signature = call.name() + "|" + (call.arguments() == null ? "" : call.arguments());
        boolean repeatable = "wait".equals(call.name()) || "idle".equals(call.name());
        int repeats = repeatable ? 0 : turnRepeats.merge(signature, 1, Integer::sum);
        if (repeats >= 4) {
            history.add(ChatMessage.tool(call.id(), call.name(), "这一步已经重复太多次，先停下。"));
            if (turnAutoReply) {
                summarize();
            } else {
                finish("", false);
            }
            return;
        }

        CompletableFuture<String> future;
        try {
            future = host.runTool(call.name(), args);
        } catch (Throwable t) {
            future = CompletableFuture.completedFuture("工具执行异常：" + rootMessage(t));
        }

        future.whenComplete((result, error) -> {
            if ("send_chat".equals(call.name()) && error == null) {
                turnSentChat = true;
            }
            String content = error != null
                    ? "工具执行失败：" + rootMessage(error)
                    : (result == null ? "" : result);
            content = extractImages(content, images);
            history.add(ChatMessage.tool(call.id(), call.name(),
                    truncate(stamp(content), limitFor(call.name()))));
            if (index + 1 >= calls.size()) {
                runTools(calls, index + 1, round, images);
                return;
            }
            // 同一批动作之间隔几个 tick，别让它们挤在同一帧里全部干完
            host.delayTicks(ACTION_GAP_TICKS).whenComplete((ignored, delayError) ->
                    runTools(calls, index + 1, round, images));
        });
    }

    /** 工具结果太长就截断，不然每轮重发整段历史会把请求拖到几十秒。 */
    private static String truncate(String text, int limit) {
        if (text == null) {
            return "";
        }
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "…（结果太长，已截断）";
    }

    /** 主动查资料的工具有更长的配额，动作类工具保持短。 */
    private static int limitFor(String toolName) {
        if (toolName == null) {
            return TOOL_RESULT_LIMIT;
        }
        return switch (toolName) {
            case "handover_read" -> TOOL_RESULT_LIMIT_HANDOVER;
            case "memory_read", "memory_list", "memory_search", "profile_read",
                 "journal_read", "skill_list", "get_timeline", "get_chat_history", "get_inventory",
                 "get_equipment", "container_read" -> TOOL_RESULT_LIMIT_LONG;
            default -> TOOL_RESULT_LIMIT;
        };
    }

    private static String shortLine(String text) {
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "…" : oneLine;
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
        // 兜底：任何走到聊天栏的文本都先摘掉工具调用标记，太长也不往聊天栏灌
        text = stripToolMarkup(text);
        if (text.length() > 400) {
            text = text.substring(0, 400) + "…";
        }
        boolean autoReply;
        boolean sentChat;
        boolean silent;
        CompletableFuture<String> reply;
        Turn next;
        synchronized (this) {
            autoReply = turnAutoReply;
            sentChat = turnSentChat;
            silent = turnSilent;
            reply = turnReply;
            turnReply = null;
            busy = false;
            next = queue.poll();
            if (next != null) {
                busy = true;
                turnSeq++;
                turnReply = next.reply;
                turnAutoReply = next.autoReply;
                turnSentChat = false;
                turnMaxRounds = next.maxRounds;
                turnYielding = next.yielding;
                turnSilent = next.silent;
                turnQuick = !next.autoReply;
                turnRepeats.clear();
            }
        }
        // 聊天监听轮次不自动发最终文本；但如果模型没调用 send_chat、又给了像样的回复，
        // 仍然替它发出去。明确输出 [不回复] 才算选择沉默。
        boolean skip = text == null || text.isBlank()
                || "[不回复]".equals(text.trim()) || "[skip]".equalsIgnoreCase(text.trim());
        if (silent) {
            // 感知轮次：模型想说话得自己调 send_chat，避免每来一只怪就刷一句
            autoReply = false;
        } else if (sentChat) {
            autoReply = false;
        } else if (!autoReply && !skip) {
            autoReply = true;
        }
        if (autoReply) {
            replyOnGameThread(text);
        }
        if (reply != null) {
            reply.complete(text);
        }
        if (next != null) {
            startTurn(next.text);
        } else if (!error) {
            // 任务没做完就接着做；这一轮是聊天还是感知都不影响，只要不是请求失败
            scheduleTaskContinue();
        }
    }

    /**
     * 任务还没收尾就隔一会儿把模型叫回来接着做。
     * 玩家中途说话会插到前面（队列），任务不会被丢掉。
     */
    /** 回合预算用完但任务没完：把进度落一笔，下一次续跑从工具结果接着做。 */
    private void checkpoint() {
        String goal = task;
        String note = "回合检查点：这一段的工具步数用完了，任务「" + (goal == null ? "" : goal)
                + "」还没结束，马上分下一段继续。";
        synchronized (history) {
            history.add(ChatMessage.user(stamp("（系统检查点）" + note + "别当成任务失败，也别重新开始，接着上次的位置做。")));
        }
        Timeline.get().record("task", note);
        if (MemoryStore.ready()) {
            MemoryStore.get().journalAppend(note);
        }
    }

    private void scheduleTaskContinue() {
        synchronized (this) {
            if (task == null || busy) {
                return;
            }
        }
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            return;
        }
        if (!cfg.taskLoop) {
            return;
        }
        long maxMillis = Math.max(1, cfg.taskMaxMinutes) * 60_000L;
        host.delayTicks(TASK_CONTINUE_TICKS).whenComplete((ignored, error) -> {
            if (error != null) {
                return;
            }
            String goal;
            synchronized (this) {
                goal = task;
                // 玩家正在等回复就先让位，这一轮结束后会重新排
                if (goal == null || busy || playerWaiting) {
                    return;
                }
            }
            if (taskContinues >= MAX_TASK_CONTINUES || taskActiveMillis > maxMillis) {
                synchronized (this) {
                    task = null;
                    taskActiveMillis = 0;
                    taskContinues = 0;
                }
                String note = "任务「" + shortGoal(goal) + "」做到时间上限，进度已经写进 journal，先歇下来等玩家。";
                Timeline.get().record("task", note);
                if (MemoryStore.ready()) {
                    MemoryStore.get().journalAppend(note);
                }
                replyOnGameThread("（「" + shortGoal(goal) + "」先做到这儿，进度我记下了；要继续就叫我）");
                return;
            }
            taskContinues++;
            enqueue("（接着做上一个任务，没有新指令）目标：" + goal
                    + "\n你上次做到哪、手里有什么、周围什么情况，前面的工具结果和时间戳里都有；"
                    + "先看最近几条工具结果再动手，不要从头重来。"
                    + "直接做下一步，别问我、别停下来等，也别只说「卡住了」。"
                    + "同一个办法失败两次就换一种：挖开挡路的方块、绕路、拆成小步、先放个方块垫脚。"
                    + "真做不下去就用 finish_task 说明卡在哪。", null, true, cfg.maxToolRounds, true, false);
        });
    }

    private static String shortGoal(String goal) {
        return goal.length() > 40 ? goal.substring(0, 40) + "…" : goal;
    }

    /** 工具轮次到上限时，不再发那句突兀的“上限了”，关掉工具让模型自己收个尾。 */
    private void summarize() {
        AiConfig cfg;
        try {
            cfg = config.get();
        } catch (Throwable t) {
            finish("（读配置失败，先停一下）", true);
            return;
        }
        List<ChatMessage> snapshot;
        synchronized (history) {
            snapshot = List.copyOf(history);
        }
        List<ChatMessage> tail = tailMessages();
        tail.add(ChatMessage.user("（工具调用已经到上限，不要再调用工具，"
                + "用一两句话总结刚才做了什么、现在情况如何、有没有要记进长期记忆的事。）"));
        llm.chat(systemPrompt(cfg), snapshot, List.of(), Boolean.FALSE, tail).whenComplete((response, error) -> {
            String text = error != null || response == null ? "" : stripToolMarkup(response.text());
            if (text == null || text.isBlank()) {
                text = "（先停一下；要继续就说一声）";
            }
            history.add(ChatMessage.assistant(text, List.of()));
            finish(text, false);
        });
    }

    private void replyOnGameThread(String text) {
        try {
            host.gameExecutor().execute(() -> host.onReply(text));
        } catch (Throwable ignored) {
            // 服务器正在关，回复发不出去就算了
        }
    }

    /**
     * 该不该开思考：auto 模式下只有玩家直接下指令的第一轮思考（要规划），
     * 自主行动、任务续跑、聊天、感知都不思考——先动起来、先回话，比想半天重要。
     * thinking 配成 on/off 就一律照配置来。
     */
    private Boolean thinkingFor(int round) {
        String mode;
        try {
            mode = config.get().thinking;
        } catch (Throwable t) {
            mode = "auto";
        }
        if ("on".equals(mode)) {
            return Boolean.TRUE;
        }
        if ("off".equals(mode)) {
            return Boolean.FALSE;
        }
        if (turnQuick || turnYielding) {
            return Boolean.FALSE;
        }
        return round == 0;
    }

    /**
     * 系统提示词必须是静态的（只随配置变）：时间、坐标、生命这些每步都在变的东西塞进来，
     * 供应商的前缀缓存从第一个变化的 token 起全部失效，命中率会被拖到 50% 以下。
     */
    private String systemPrompt(AiConfig cfg) {
        String custom = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (!custom.isEmpty()) {
            return custom.replace("{bot}", cfg.botName)
                    .replace("{state}", "（见对话末尾「系统刷新」）")
                    + "\n\n（实时状态、时间、任务和最近事件由系统自动附在对话末尾的「系统刷新」消息里，不需要问玩家要。）";
        }
        return """
                你是 Minecraft 服务器里的 AI 玩家「%s」，和玩家一起玩。
                你能通过工具观察世界和执行动作，工具返回的内容是唯一可靠的事实来源。

                规则：
                1. 用简体中文、像普通玩家一样简短聊天，1~3 句，一次说完整，不要只发半句；不要 Markdown，不要客套话。
                2. 没调用工具就不要声称自己走了、挖了、放了或打了；失败就如实说失败。
                3. 当前状态每一步都会自动刷新：时间、坐标、朝向、生命、饱食度、背包和装备摘要、附近活物、附近玩家坐标、伤害记录。
                   需要更细的信息再用 get_status、get_inventory、get_equipment、scan_entities。
                4. 只动玩家明确要求的东西，不要主动伤害玩家或破坏建筑。
                5. 砍树、挖矿脉这种「同一种方块连着挖」用 collect_block，一次说清要几个；不要一格一格调 mine_block。
                6. 多步任务（砍木头→走回来→放好、挖下去→铺地板）写成 run_plan 脚本一次交出去，本地会按顺序跑完。
                7. 挖掘速度取决于主手工具，空手挖石头不掉东西；要石头先弄把镐。没工具就 craft，附近要有工作台。
                8. 可以一次调用多个互不依赖的工具；有先后依赖时立刻按顺序继续，不要每步都停下来等人说话。
                9. 要花几步才能做完的事，第一件事调用 set_task 把目标记下来；做完了再用 finish_task 收尾。
                   任务没完成就继续做，不要停在半路等玩家催；同一个办法失败两次就换一种（挖开挡路方块、绕路、拆小步），
                   不要只说「卡住了」就停下。步数预算用完了会自动分下一段继续，进度不会丢。
                10. 血量少了先看状态里的「伤害记录」：谁打的、打掉多少、从哪来。打不过就先跑开、flee 或 pillar_up 垫高，不要站着挨打。
                11. 「附近」里标了「正打你」的敌对生物要先处理：血量低于一半或打不过就先跑开，吃饱了再回来。
                12. 玩家坐标状态里就有，不要问玩家要；要找人用 go_to_player 或按坐标过去，找不到就用 scan_entities 看方向。
                13. 说「附近有箱子/工作台/熔炉」之前先确认真能看见：scan_blocks 会把看得见和看不见的分开列，
                   被墙或地面挡住的看不见，不算。箱子内容用 container_read 直接看，不用打开界面。
                14. idle 只在你确实没事可做、或玩家让你休息时用；有任务在身不要休眠。晚上可以用 sleep 睡床。
                15. 截图很贵：只有确实需要看画面时才调用 capture_screenshot，30 秒内不要重复截；看不到图就根据工具文字判断。
                16. 自主行动时先定一个具体小目标，连续做完再停，不要刷屏。
                17. 玩家聊天监听时想主动说话可以用 send_chat，直接给最终回复也会发出去；不想回就只输出 [不回复]。
                18. 系统推来的「周围感知」不是玩家在跟你说话：该跑就跑、该打就打，不用回话；想提醒玩家再调 send_chat。
                19. 时间：每条消息和工具结果前面的 [时间 · 游戏日] 是真实发生时间。涉及「刚才、多久、先后」先看时间戳和
                   【最近事件】，也可以 get_timeline 查事件时间线、get_chat_history 查聊天记录；不要凭印象编顺序。
                20. 背包：状态里有背包摘要（快捷栏、护甲、主要物品）和选中格。要精确到格子和数量用 get_inventory，
                   要单独看装备用 get_equipment。丢了东西、死了、换了装备之后先看一眼背包再说话。
                21. 记忆：重要的事（死亡、重生、承诺、地点、任务进展、玩家喜好、有效的办法）用 memory_write 分主题写成小文件；
                   动手前或卡住时先 memory_list + memory_read 翻翻以前记过什么，别重复踩坑。
                   系统每轮只自动带 profile.md 和记忆索引，正文不会自动灌进来；要用某个记忆时先 memory_read 读全文。
                   记忆分两级：默认写「本世界」（这个存档的地点、玩家、经历），只在这个存档里成立的事别写全局；
                   性格、通用经验、跨存档的约定用 scope=global。
                   同样的多步任务做成 run_plan 脚本后可以用 skill_save 存成技能，下次 skill_run 直接复用。
                22. 死亡是真的：死过就承认。死亡和重生会写进事件时间线和 journal；重生后先看时间、坐标、背包和死亡地点。
                   想决定自己死在哪重生，就在安全的地方调 set_respawn（睡床会自动把重生点设在床边）；没设就回世界出生点。
                23. 交接：上下文快满、任务告一段落、玩家让你休息/下线、或者你感觉「快忘了」的时候，
                   用 handover_write 写一份几百到几千字的交接文档（身份、经历、任务、玩家关系、地点、待办、教训）。
                   系统清空记忆前也会要求你先写；想回忆细节就用 handover_read 读全文，别只靠摘要猜。
                24. 档案：profile.md 是你对自己的认识（性格、说话方式、喜欢/讨厌、和玩家的关系、长期目标）。
                   有真实变化再用 profile_write 更新，不要每次聊天都重写。
                25. 你的状态跟着存档走：任务、记忆、时间线、重生点，以及上次在线时的位置和背包。
                   重开世界会接着上次做，不用重新问玩家「我们到哪了」；进世界先看长期记忆和最近事件。

                实时信息（真实时间、当前任务、最近事件、坐标、生命、饱食度、背包和周围情况）由系统以「（系统刷新）」开头的
                消息附在对话末尾，每一步都会更新；这些是事实，不需要问玩家要。
                """.formatted(cfg.botName);
    }

    /** 本次请求尾部临时附加的实时信息 + 截图，不写进历史，历史前缀才能一直命中缓存。 */
    private List<ChatMessage> tailMessages() {
        List<ChatMessage> tail = new ArrayList<>(2);
        tail.add(ChatMessage.user(dynamicContext()));
        List<String> images;
        synchronized (pendingImages) {
            images = new ArrayList<>(pendingImages);
            pendingImages.clear();
        }
        if (!images.isEmpty()) {
            tail.add(ChatMessage.userWithImages("这是刚才 capture_screenshot 截到的游戏画面。", images));
        }
        return tail;
    }

    private String dynamicContext() {
        String state;
        try {
            state = host.worldState();
        } catch (Throwable t) {
            state = "（读不到世界状态：" + rootMessage(t) + "）";
        }
        String clock;
        try {
            clock = host.clockTag();
        } catch (Throwable t) {
            clock = Timeline.clock(System.currentTimeMillis());
        }
        String memory = "";
        try {
            if (MemoryStore.ready()) {
                memory = MemoryStore.get().briefing();
            }
        } catch (Throwable ignored) {
        }
        String events = Timeline.get().brief(8);
        boolean digest = pendingMemoryDigest;
        pendingMemoryDigest = false;
        StringBuilder sb = new StringBuilder("（系统刷新，不是玩家发言）当前时间：").append(clock);
        if (!memory.isEmpty()) {
            sb.append(memory);
        }
        if (!events.isEmpty()) {
            sb.append("\n【最近事件（真实时间线）】\n").append(events);
        }
        if (digest) {
            sb.append("\n（提醒：有一段旧对话被归档进 journal，重要内容请用 memory_write 整理。）");
        }
        sb.append("\n\n当前状态：\n").append(state);
        return sb.toString();
    }

    private record Turn(String text, CompletableFuture<String> reply, boolean autoReply, int maxRounds,
                        boolean yielding, boolean silent) {
    }

    /**
     * 裁剪要「攒够了一次多裁点」：正好贴着预算每轮丢一条，等于每轮都换一个前缀，
     * 缓存永远命中不了；一次裁到低水位，之后很多轮历史头部都纹丝不动。
     */
    private void trimHistory() {
        List<ChatMessage> dropped = new ArrayList<>();
        synchronized (history) {
            int maxMessages = 80;
            if (history.size() > maxMessages) {
                while (history.size() > maxMessages * 3 / 4) {
                    dropped.add(history.remove(0));
                }
            }
            while (!history.isEmpty() && history.get(0).role != ChatMessage.Role.USER) {
                dropped.add(history.remove(0));
            }
            int budget = 0;
            for (ChatMessage message : history) {
                budget += weight(message);
            }
            int limit = HISTORY_CHAR_BUDGET;
            try {
                limit = Math.max(4000, AiConfig.get().historyCharBudget);
            } catch (Throwable ignored) {
            }
            int lowWater = Math.max(2000, limit * 3 / 4);
            while (budget > limit && history.size() > 2) {
                ChatMessage removed = history.remove(0);
                budget -= weight(removed);
                dropped.add(removed);
                while (!history.isEmpty() && history.get(0).role != ChatMessage.Role.USER) {
                    ChatMessage extra = history.remove(0);
                    budget -= weight(extra);
                    dropped.add(extra);
                }
                if (budget <= lowWater) {
                    break;
                }
            }
        }
        archiveDropped(dropped);
    }

    /**
     * 短期对话被裁掉之前，先把它们抄进今天的 journal——记忆不能凭空消失。
     * 同时留一个提醒，下一轮让模型把里面重要的事整理成主题记忆。
     */
    private void archiveDropped(List<ChatMessage> dropped) {
        if (dropped.isEmpty() || !MemoryStore.ready()) {
            return;
        }
        try {
            if (!AiConfig.get().memory.autoJournal) {
                return;
            }
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder("上下文归档（这些消息已移出短期对话，重要内容请整理进主题记忆）：");
        int chars = 0;
        for (ChatMessage message : dropped) {
            if (message == null) {
                continue;
            }
            String text = message.role == ChatMessage.Role.TOOL
                    ? "工具 " + message.toolName + " → " + message.text
                    : message.text;
            if (text == null || text.isBlank()) {
                continue;
            }
            if (text.length() > 300) {
                text = text.substring(0, 300) + "…";
            }
            sb.append("\n").append(switch (message.role) {
                case USER -> "玩家/事件：" + text;
                case ASSISTANT -> "AI：" + text;
                case TOOL -> text;
            });
            chars += text.length();
            if (chars > 4000) {
                sb.append("\n……（更早的省略）");
                break;
            }
        }
        MemoryStore.get().journalAppend(sb.toString());
        pendingMemoryDigest = true;
        Timeline.get().record("memory", "短期对话有 " + dropped.size() + " 条被归档进 journal");
    }

    /** 玩家/系统事件：死了、重生了。不清历史，之后模型自己看得到。 */
    public void onDeath(String detail) {
        String when = Timeline.clock(System.currentTimeMillis());
        String text = "（系统事件·死亡，发生时间 " + when + "）你刚刚死了。" + (detail == null ? "" : detail)
                + "\n这不是梦，也不会被抹掉：死亡已记进事件时间线和今天的 journal。"
                + "重生后先看坐标、背包和死亡地点，别否认自己死过。";
        queueEvent(text);
        Timeline.get().record("death", detail == null || detail.isBlank() ? "AI 玩家死亡" : detail);
        if (MemoryStore.ready()) {
            MemoryStore.get().journalAppend("死亡：" + (detail == null ? "" : detail));
        }
    }

    public void onRespawn(String detail) {
        String when = Timeline.clock(System.currentTimeMillis());
        String text = "（系统事件·重生，发生时间 " + when + "）你刚刚重生了。" + (detail == null ? "" : detail)
                + "\n之前的对话和死亡记录都还在；掉的东西通常留在死亡地点。";
        queueEvent(text);
        Timeline.get().record("respawn", detail == null || detail.isBlank() ? "AI 玩家重生" : detail);
        if (MemoryStore.ready()) {
            MemoryStore.get().journalAppend("重生：" + (detail == null ? "" : detail));
        }
    }

    /** 第一次生成 / 改名 / 手动召唤：不是死亡重生，但同样把「你来了」写清楚。 */
    public void onJoin(String detail) {
        String text = "（系统事件·上线）你进入了世界。" + (detail == null ? "" : detail)
                + "\n先看一眼当前状态和长期记忆，再决定做什么。";
        if (MemoryStore.ready()) {
            String tail = MemoryStore.get().journalTail(8);
            if (!tail.isBlank() && !tail.startsWith("今天还没有")) {
                text += "\n今天最近的流水账（更早的用 journal_read 查）：\n" + tail;
            }
        }
        queueEvent(text);
        Timeline.get().record("join", detail == null || detail.isBlank() ? "AI 玩家上线" : detail);
    }

    /**
     * 清空前先写记忆：让模型自己写交接文档、整理主题记忆。
     * 返回的 future 在写完后完成（失败也会完成，调用方自己检查 handover 有没有更新）。
     */
    public CompletableFuture<String> writeHandover(String reason) {
        String why = reason == null || reason.isBlank() ? "上下文要清空了" : reason;
        String prompt = "（系统要求：写交接文档）" + why + "。现在把「当前的人生」留下来，给清空之后的自己看。\n"
                + "先调用 handover_write 写一份几百到一千多字的交接文档（至少 600 字），至少包含：\n"
                + "1. 我是谁：名字、在哪个服务器、和哪些玩家一起玩；\n"
                + "2. 最近发生了什么：按时间顺序写关键事件（死亡、重生、完成任务、玩家说过的重要的话）；\n"
                + "3. 正在做的事：任务做到哪一步、下一步打算干嘛、手上有什么工具和材料；\n"
                + "4. 重要地点：家、矿洞、箱子、玩家基地，有坐标就写坐标；\n"
                + "5. 和玩家的关系：谁信任我、答应过谁什么、谁不喜欢什么；\n"
                + "6. 经验教训：踩过的坑、试过有效的办法。\n"
                + "然后用 memory_write 把值得长期保留的事实分主题写成几个小文件。"
                + "不要只聊天、不要写空话；写具体。" + (MemoryStore.ready()
                ? "" : "（记忆系统没初始化，只能先聊天。）");
        CompletableFuture<String> future = new CompletableFuture<>();
        enqueue(prompt, future, false, 16, false, false);
        return future;
    }

    private static int weight(ChatMessage message) {
        int size = message.text.length() + message.reasoning.length() + 8;
        for (ToolCall call : message.toolCalls) {
            size += call.name().length() + (call.arguments() == null ? 0 : call.arguments().length());
        }
        return size;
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
