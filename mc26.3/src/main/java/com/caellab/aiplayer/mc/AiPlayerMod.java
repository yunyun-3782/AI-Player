package com.caellab.aiplayer.mc;

import com.caellab.aiplayer.agent.AgentHost;
import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.bridge.BridgeServer;
import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.LlmClient;
import com.caellab.aiplayer.mc.bot.AiPlayerEntity;
import com.caellab.aiplayer.mc.bot.BotController;
import com.caellab.aiplayer.mc.bot.McTools;
import com.caellab.aiplayer.mc.command.AiPlayerCommand;
import com.caellab.aiplayer.mc.net.ScreenshotBridge;
import com.caellab.aiplayer.tools.ToolRegistry;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

public final class AiPlayerMod implements ModInitializer {
    public static final String MOD_ID = "aiplayer";

    public static MinecraftServer SERVER;
    public static AiPlayerEntity BOT;
    public static BotController CONTROLLER;
    public static ToolRegistry TOOLS;
    public static AiAgent AGENT;
    public static BridgeServer BRIDGE;

    private static long nextAutonomyTick;
    private static int deadTicks;

    @Override
    public void onInitialize() {
        AiConfig.init(FabricLoader.getInstance().getConfigDir());
        ScreenshotBridge.register();
        AiPlayerCommand.register();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            SERVER = server;
            TOOLS = McTools.create();
            AGENT = new AiAgent(new LlmClient(AiConfig::get), new Host(server), AiConfig::get);
            BRIDGE = new BridgeServer(AiConfig::get, TOOLS, AiPlayerMod::worldState,
                    server::execute, () -> AGENT != null && AGENT.isBusy());
            BRIDGE.start();
            nextAutonomyTick = server.getTickCount()
                    + 20L * Math.max(10, AiConfig.get().autonomyIntervalSeconds);
            if (AiConfig.get().autoSpawn) {
                spawnBot(server, server.overworld(), server.overworld().getRespawnData().pos());
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (CONTROLLER != null) {
                CONTROLLER.tick();
            }
            tickDeadBot(server);
            tickAutonomy(server);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (BRIDGE != null) {
                BRIDGE.stop();
            }
            if (CONTROLLER != null) {
                CONTROLLER.shutdown();
            }
            BOT = null;
            CONTROLLER = null;
            AGENT = null;
            TOOLS = null;
            BRIDGE = null;
            SERVER = null;
            deadTicks = 0;
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (sender == null || sender == BOT) {
                return;
            }
            String text = message.signedContent();
            if (BRIDGE != null) {
                BRIDGE.broadcastChat(sender.getName().getString(), text);
            }
            AiAgent agent = AGENT;
            if (agent == null || BOT == null || !AiConfig.get().autoRespond || text.isBlank()) {
                return;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            String botName = AiConfig.get().botName.toLowerCase(Locale.ROOT);
            boolean mentioned = lower.startsWith("ai ")
                    || lower.startsWith("ai:")
                    || lower.startsWith("ai，")
                    || lower.startsWith("@" + botName)
                    || lower.startsWith(botName + " ")
                    || lower.startsWith(botName + "，");
            if (mentioned) {
                agent.ask(sender.getName().getString() + " 说：" + text);
            }
        });
    }

    public static String worldState() {
        return CONTROLLER == null ? "AI 玩家还没生成（默认会自动生成，也可以 /aiplayer spawn）" : CONTROLLER.status();
    }

    /** 没人说话时也自己活动一下；有 API Key 才跑，避免刷失败日志。 */
    private static void tickAutonomy(MinecraftServer server) {
        AiConfig config = AiConfig.get();
        AiAgent agent = AGENT;
        if (!config.autonomy || agent == null || BOT == null || BOT.isDeadOrDying() || BOT.isRemoved()) {
            return;
        }
        if (config.effectiveApiKey().isEmpty() || agent.isBusy()) {
            return;
        }
        long now = server.getTickCount();
        if (now < nextAutonomyTick) {
            return;
        }
        nextAutonomyTick = now + 20L * Math.max(10, config.autonomyIntervalSeconds);
        agent.ask("（自主行动）现在没有玩家指令。先看状态和周围环境，挑一件安全、有意义的小事做，"
                + "最多两三步，然后简短说一句你在做什么。不要破坏玩家建筑，不要攻击玩家。");
    }

    /** 不无敌时万一死了，过 5 秒自动收尸并按需重新生成。 */
    private static void tickDeadBot(MinecraftServer server) {
        AiPlayerEntity bot = BOT;
        if (bot == null || !bot.isDeadOrDying()) {
            deadTicks = 0;
            return;
        }
        if (CONTROLLER != null) {
            CONTROLLER.shutdown();
        }
        deadTicks++;
        if (deadTicks < 100) {
            return;
        }
        deadTicks = 0;
        boolean respawn = AiConfig.get().autoSpawn;
        removeBot();
        if (respawn) {
            spawnBot(server, server.overworld(), server.overworld().getRespawnData().pos());
        }
    }

    public static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base) {
        if (BOT != null && !BOT.isRemoved() && !BOT.isDeadOrDying()) {
            return "AI 玩家已经在世界里了";
        }
        if (BOT != null) {
            removeBot();
        }
        BlockPos surface = findSafeSpawn(level, base.getX(), base.getZ());
        Vec3 pos = new Vec3(surface.getX() + 0.5, surface.getY(), surface.getZ() + 0.5);
        AiPlayerEntity bot = AiPlayerEntity.create(server, level, AiConfig.get().botName, pos, 0f);
        bot.setPermanentlyInvulnerable(AiConfig.get().invulnerable);
        BOT = bot;
        CONTROLLER = new BotController(server, bot);
        return "已生成 AI 玩家 " + AiConfig.get().botName;
    }

    /** 26.3 的高度图在超平坦下会给出基岩层，直接往上找两格空气 + 脚下实心。 */
    private static BlockPos findSafeSpawn(ServerLevel level, int x, int z) {
        for (int y = level.getMinY(); y < level.getMaxY() - 2; y++) {
            BlockPos feet = new BlockPos(x, y, z);
            if (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()) {
                continue;
            }
            if (!level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()) {
                continue;
            }
            if (level.getBlockState(feet.below()).getCollisionShape(level, feet.below()).isEmpty()) {
                continue;
            }
            return feet;
        }
        return new BlockPos(x, level.getMinY() + 2, z);
    }

    public static String removeBot() {
        if (BOT == null) {
            return "还没有 AI 玩家";
        }
        AiPlayerEntity bot = BOT;
        BOT = null;
        if (CONTROLLER != null) {
            CONTROLLER.shutdown();
            CONTROLLER = null;
        }
        if (AGENT != null) {
            AGENT.reset();
        }
        bot.level().getServer().getPlayerList().remove(bot);
        bot.discard();
        return "已移除 AI 玩家";
    }

    public static void ask(String text) {
        AiAgent agent = AGENT;
        if (agent == null) {
            return;
        }
        agent.ask(text);
    }

    public static String settingsSummary() {
        AiConfig config = AiConfig.get();
        StringBuilder sb = new StringBuilder();
        sb.append("供应商 ").append(config.provider)
                .append("（").append(config.wire).append("）")
                .append("，模型 ").append(config.model)
                .append("，Key ").append(config.maskedKey());
        sb.append("\nBot：").append(BOT == null ? "未生成" : "在线（").append(BOT == null ? "" : BOT.getName().getString());
        if (BOT != null) sb.append("）");
        sb.append("\n自主行动：").append(config.autonomy
                        ? "开（每 " + config.autonomyIntervalSeconds + " 秒）" : "关")
                .append("，无敌：").append(config.invulnerable ? "开" : "关");
        sb.append("\n外部通道：");
        if (BRIDGE != null && BRIDGE.isRunning()) {
            sb.append("http://").append(BRIDGE.address()).append("/tools?token=").append(BRIDGE.token());
            sb.append("\nMCP：http://").append(BRIDGE.address()).append("/mcp");
            sb.append("\nWebSocket：ws://").append(BRIDGE.address()).append("/ws");
        } else {
            sb.append("未启动");
        }
        return sb.toString();
    }

    private record Host(MinecraftServer server) implements AgentHost {
        @Override
        public String botName() {
            return AiConfig.get().botName;
        }

        @Override
        public String worldState() {
            return AiPlayerMod.worldState();
        }

        @Override
        public java.util.List<com.caellab.aiplayer.tools.ToolSpec> toolSpecs() {
            return TOOLS == null ? java.util.List.of() : TOOLS.specs();
        }

        @Override
        public CompletableFuture<String> runTool(String name, JsonObject args) {
            CompletableFuture<String> result = new CompletableFuture<>();
            try {
                server.execute(() -> {
                    if (TOOLS == null) {
                        result.completeExceptionally(new IllegalStateException("工具还没准备好"));
                        return;
                    }
                    try {
                        TOOLS.call(name, args).whenComplete((value, error) -> {
                            if (error != null) {
                                result.completeExceptionally(error);
                            } else {
                                result.complete(value);
                            }
                        });
                    } catch (Throwable t) {
                        result.completeExceptionally(t);
                    }
                });
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
            return result;
        }

        @Override
        public void onReply(String text) {
            if (text == null || text.isBlank()) {
                return;
            }
            server.getPlayerList().broadcastSystemMessage(
                    Component.literal("<" + AiConfig.get().botName + "> ").withStyle(ChatFormatting.AQUA)
                            .append(Component.literal(text).withStyle(ChatFormatting.WHITE)),
                    false);
        }

        @Override
        public Executor gameExecutor() {
            return server::execute;
        }

        @Override
        public boolean isBusy() {
            return AGENT != null && AGENT.isBusy();
        }
    }
}
