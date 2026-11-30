package com.caellab.aiplayer.agent;

import com.google.gson.JsonObject;
import com.caellab.aiplayer.tools.ToolSpec;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Agent 和具体游戏版本之间的边界。1.20.1 / 26.3 各自实现一份。
 */
public interface AgentHost {
    String botName();

    /** 当前世界的简短状态，每轮拼进 system prompt。 */
    String worldState();

    List<ToolSpec> toolSpecs();

    /** 必须切回游戏主线程执行。 */
    CompletableFuture<String> runTool(String name, JsonObject args);

    /** 把 AI 的最终回复发到聊天栏，同样要切回游戏线程。 */
    void onReply(String text);

    /** 当前时间标签，拼在每条对话/工具结果前面，例如「18:03:22 · 第12天 08:33」。 */
    default String clockTag() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
    }

    Executor gameExecutor();

    boolean isBusy();

    /** 等若干个游戏 tick。用来给连续动作之间留间隔，默认不等待。 */
    default CompletableFuture<Void> delayTicks(int ticks) {
        return CompletableFuture.completedFuture(null);
    }
}
