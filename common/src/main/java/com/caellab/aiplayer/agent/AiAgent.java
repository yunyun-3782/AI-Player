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
    /** 工具结果里带这张图时，Agent 会把 base64 抽出来作为单独的图片消息附给模型。 */
    public static final String IMAGE_MARKER = "@@IMAGE@@";
    /** 同一批工具之间至少隔这么多 tick，不然一堆动作会挤在同一个游戏 tick 里跑完。 */
    private static final int ACTION_GAP_TICKS = 3;
    /** 单条工具结果最多留这么多字，scan/find 那种长输出没必要每轮都重发。 */
    private static final int TOOL_RESULT_LIMIT = 1200;
    /** 历史总字数预算，超了就从最老的整段对话开始丢。 */
    private static final int HISTORY_CHAR_BUDGET = 20000;
    /** 一个任务最多自动接着做多少轮，防止模型自己把自己锁死在死循环里。 */
    private static final int MAX_TASK_CONTINUES = 12;
    /** 一个任务最多持续多久（毫秒），超了就收尾等玩家。 */
    private static final long TASK_MAX_MILLIS = 10 * 60 * 1000L;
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

    /** 当前长期目标。玩家给的任务、模型自己 set_task 的目标都记在这，没做完就自动接着做。 */
    private volatile String task;
    private volatile long taskSince;
    private volatile int taskContinues;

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
        taskContinues = 0;
    }

    /** 任务收尾：完成、失败、或者被别的目标替代。 */
    public synchronized String finishTask(String result) {
        String goal = task;
        task = null;
        taskContinues = 0;
        if (goal == null) {
            return "当前没有挂着的任务";
        }
        return "任务已结束：" + goal + (result == null || result.isBlank() ? "" : "（" + result + "）");
    }

    public boolean hasTask() {
        return task != null;
    }

    public synchronized String taskLine() {
        return task == null ? "" : "当前任务：" + task;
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

    private void startTurn(String text) {
        history.add(ChatMessage.user(text));
        trimHistory();
        step(0);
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
            if (turnAutoReply) {
                summarize();
            } else {
                finish("", false);
            }
            return;
        }

        List<ToolSpec> tools = host.toolSpecs();
        String prompt = systemPrompt(cfg);
        // 传副本：请求在别的线程读，防止同一条历史被下一轮修改
        List<ChatMessage> snapshot;
        synchronized (history) {
            snapshot = List.copyOf(history);
        }

        llm.chat(prompt, snapshot, tools, thinkingFor(round)).whenComplete((response, error) -> {
            if (error != null) {
                finish("模型请求失败：" + rootMessage(error), true);
                return;
            }
            handleResponse(response, round);
        });
    }

    private void handleResponse(LlmResponse response, int round) {
        // 图片只喂给紧接截图的那一次请求，之后从历史里去掉，避免每步都重复计费
        dropImages();
        // 有些供应商会把工具调用混进正文（DeepSeek 的 <||DSML||> 标记），
        // 这里能捞回来就当成真的工具调用执行，捞不回来就丢掉，绝不当聊天发出去
        String text = stripToolMarkup(response.text());
        List<ToolCall> calls = response.toolCalls();
        if (calls.isEmpty()) {
            calls = parseToolMarkup(response.text());
        }
        history.add(ChatMessage.assistant(text, calls, response.reasoning()));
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

    private void dropImages() {
        synchronized (history) {
            for (int i = 0; i < history.size(); i++) {
                ChatMessage message = history.get(i);
                if (message.role == ChatMessage.Role.USER && !message.images.isEmpty()) {
                    history.set(i, ChatMessage.user(message.text));
                }
            }
        }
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
            history.add(ChatMessage.tool(call.id(), call.name(), truncate(content)));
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
    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= TOOL_RESULT_LIMIT) {
            return text;
        }
        return text.substring(0, TOOL_RESULT_LIMIT) + "…（结果太长，已截断）";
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
            if (taskContinues >= MAX_TASK_CONTINUES || System.currentTimeMillis() - taskSince > TASK_MAX_MILLIS) {
                synchronized (this) {
                    task = null;
                    taskContinues = 0;
                }
                replyOnGameThread("（「" + shortGoal(goal) + "」先做到这儿，要继续就再说一声）");
                return;
            }
            taskContinues++;
            enqueue("（接着做上一个任务，没有新指令）目标：" + goal
                    + "\n直接做下一步，别问我、别停下来等，也别只说「卡住了」。"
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
            finish("（这一轮做太久了，先停一下）", true);
            return;
        }
        List<ChatMessage> snapshot;
        synchronized (history) {
            snapshot = List.copyOf(history);
        }
        String prompt = systemPrompt(cfg) + "\n\n（工具调用已经到上限，不要再调用工具，"
                + "用一两句话总结刚才做了什么、现在情况如何。）";
        llm.chat(prompt, snapshot, List.of(), Boolean.FALSE).whenComplete((response, error) -> {
            String text = error != null || response == null ? "" : stripToolMarkup(response.text());
            if (text == null || text.isBlank()) {
                text = "（这一轮做太久了，先停一下）";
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
     * 该不该开思考：auto 模式下第一轮（要规划）开，后面执行阶段不开（省时间），聊天也不开。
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
        if (turnQuick) {
            return Boolean.FALSE;
        }
        return round == 0;
    }

    private String systemPrompt(AiConfig cfg) {
        String state;
        try {
            state = host.worldState();
        } catch (Throwable t) {
            state = "（读不到世界状态：" + rootMessage(t) + "）";
        }
        String goal = taskLine();
        String custom = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (!custom.isEmpty()) {
            String text = custom.replace("{bot}", cfg.botName).replace("{state}", state);
            if (!custom.contains("{state}")) {
                text = text + "\n\n当前状态：\n" + state;
            }
            return goal.isEmpty() ? text : text + "\n\n" + goal;
        }
        return """
                你是 Minecraft 服务器里的 AI 玩家「%s」，和玩家一起玩。
                你能通过工具观察世界和执行动作，工具返回的内容是唯一可靠的事实来源。

                规则：
                1. 用简体中文、像普通玩家一样简短聊天，1~3 句，一次说完整，不要只发半句；不要 Markdown，不要客套话。
                2. 没调用工具就不要声称自己走了、挖了、放了或打了；失败就如实说失败。
                3. 当前状态每一步都会自动刷新：时间、坐标、朝向、生命、饱食度、附近活物、附近玩家坐标、伤害记录。
                   需要更细的信息再用 get_status、scan_entities、get_recent_damage。
                4. 只动玩家明确要求的东西，不要主动伤害玩家或破坏建筑。
                5. 砍树、挖矿脉这种「同一种方块连着挖」用 collect_block，一次说清要几个；不要一格一格调 mine_block。
                6. 多步任务（砍木头→走回来→放好、挖下去→铺地板）写成 run_plan 脚本一次交出去，本地会按顺序跑完。
                7. 挖掘速度取决于主手工具，空手挖石头不掉东西；要石头先弄把镐。
                8. 可以一次调用多个互不依赖的工具；有先后依赖时立刻按顺序继续，不要每步都停下来等人说话。
                9. 要花几步才能做完的事，第一件事调用 set_task 把目标记下来；做完了再用 finish_task 收尾。
                   任务没完成就继续做，不要停在半路等玩家催；同一个办法失败两次就换一种（挖开挡路方块、绕路、拆小步），
                   不要只说「卡住了」就停下。
                10. 血量少了先看状态里的「伤害记录」：谁打的、打掉多少、从哪来。打不过就先跑开或垫高，不要站着挨打。
                11. 「附近」里标了「正打你」的敌对生物要先处理：血量低于一半或打不过就先跑开，吃饱了再回来。
                12. 玩家坐标状态里就有，不要问玩家要；要找人按坐标过去，找不到就用 scan_entities 看方向。
                13. 说「附近有箱子/工作台/熔炉」之前先确认真能看见：scan_blocks 会把看得见和看不见的分开列，
                   被墙或地面挡住的看不见，不算。
                14. idle 只在你确实没事可做、或玩家让你休息时用；有任务在身不要休眠。
                15. 截图很贵：只有确实需要看画面时才调用 capture_screenshot，30 秒内不要重复截；看不到图就根据工具文字判断。
                16. 自主行动时先定一个具体小目标，连续做完再停，不要刷屏。
                17. 玩家聊天监听时想主动说话可以用 send_chat，直接给最终回复也会发出去；不想回就只输出 [不回复]。
                18. 系统推来的「周围感知」不是玩家在跟你说话：该跑就跑、该打就打，不用回话；想提醒玩家再调 send_chat。

                %s当前状态：
                %s
                """.formatted(cfg.botName, goal.isEmpty() ? "" : goal + "\n", state);
    }

    private record Turn(String text, CompletableFuture<String> reply, boolean autoReply, int maxRounds,
                        boolean yielding, boolean silent) {
    }

    private void trimHistory() {
        while (history.size() > 60) {
            history.remove(0);
        }
        while (!history.isEmpty() && history.get(0).role != ChatMessage.Role.USER) {
            history.remove(0);
        }
        int budget = 0;
        for (ChatMessage message : history) {
            budget += weight(message);
        }
        while (budget > HISTORY_CHAR_BUDGET && history.size() > 2) {
            budget -= weight(history.remove(0));
            while (!history.isEmpty() && history.get(0).role != ChatMessage.Role.USER) {
                budget -= weight(history.remove(0));
            }
        }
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
