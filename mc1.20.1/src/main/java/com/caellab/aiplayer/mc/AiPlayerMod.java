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
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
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
    private static long idleUntilTick;
    private static int deadTicks;

    @Override
    public void onInitialize() {
        AiConfig.init(FabricLoader.getInstance().getConfigDir());
        AiPlayerCommand.register();
        ServerPlayNetworking.registerGlobalReceiver(ScreenshotBridge.CHUNK, (server, player, handler, buf, sender) -> {
            int id = buf.readVarInt();
            int index = buf.readVarInt();
            int total = buf.readVarInt();
            int width = buf.readVarInt();
            int height = buf.readVarInt();
            byte[] data = buf.readByteArray();
            ScreenshotBridge.handleChunk(id, index, total, width, height, data);
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            SERVER = server;
            TOOLS = McTools.create();
            AGENT = new AiAgent(new LlmClient(AiConfig::get), new Host(server), AiConfig::get);
            BRIDGE = new BridgeServer(AiConfig::get, TOOLS, AiPlayerMod::worldState,
                    server::execute, () -> AGENT != null && AGENT.isBusy(), text -> {
                        AiAgent agent = AGENT;
                        if (agent == null) {
                            return CompletableFuture.failedFuture(new IllegalStateException("AI 还没准备好"));
                        }
                        wake();
                        return agent.askForReply(text);
                    });
            BRIDGE.start();
            nextAutonomyTick = server.getTickCount()
                    + 20L * Math.max(5, AiConfig.get().autonomyIntervalSeconds);
            if (AiConfig.get().autoSpawn) {
                spawnBot(server, server.overworld(), server.overworld().getSharedSpawnPos());
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (CONTROLLER != null) {
                CONTROLLER.tick();
            }
            tickDeadBot(server);
            syncBotName();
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
            idleUntilTick = 0;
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
            boolean named = !"ai".equals(botName) && lower.contains(botName);
            boolean mentioned = lower.startsWith("ai ")
                    || lower.startsWith("ai:")
                    || lower.startsWith("ai，")
                    || lower.startsWith("@" + botName)
                    || lower.contains("@" + botName)
                    || lower.startsWith(botName + " ")
                    || lower.startsWith(botName + "，")
                    || named;
            if (mentioned) {
                wake();
                agent.ask(sender.getName().getString() + " 说：" + text);
            }
        });
    }

    public static String worldState() {
        if (CONTROLLER == null) {
            return "AI 玩家还没生成（默认会自动生成，也可以 /aiplayer spawn）";
        }
        StringBuilder sb = new StringBuilder(CONTROLLER.status());
        if (isResting()) {
            sb.append("\n状态：休眠中（还剩 ").append(restRemainingSeconds()).append(" 秒），玩家说话会唤醒");
        } else if (AiConfig.get().autonomy) {
            sb.append("\n状态：自主行动中");
        }
        return sb.toString();
    }

    /** 让 AI 自己休息一段时间，期间不做自主行动。 */
    public static void rest(int minutes) {
        if (SERVER == null) {
            return;
        }
        int clamped = Math.max(1, Math.min(120, minutes));
        idleUntilTick = SERVER.getTickCount() + clamped * 1200L;
    }

    /** 玩家找它说话时唤醒。 */
    public static void wake() {
        if (SERVER != null) {
            idleUntilTick = 0;
            nextAutonomyTick = SERVER.getTickCount()
                    + 20L * Math.max(5, AiConfig.get().autonomyIntervalSeconds);
        }
    }

    public static boolean isResting() {
        return SERVER != null && SERVER.getTickCount() < idleUntilTick;
    }

    public static long restRemainingSeconds() {
        if (SERVER == null || !isResting()) {
            return 0;
        }
        return Math.max(0, (idleUntilTick - SERVER.getTickCount()) / 20L);
    }

    /** 没人说话时也自己活动一下；有 API Key 才跑，避免刷失败日志。 */
    private static void tickAutonomy(MinecraftServer server) {
        AiConfig config = AiConfig.get();
        AiAgent agent = AGENT;
        if (!config.autonomy || agent == null || BOT == null || BOT.isDeadOrDying() || BOT.isRemoved()) {
            return;
        }
        if (isResting() || config.effectiveApiKey().isEmpty() || agent.isBusy()) {
            return;
        }
        long now = server.getTickCount();
        if (now < nextAutonomyTick) {
            return;
        }
        nextAutonomyTick = now + 20L * Math.max(5, config.autonomyIntervalSeconds);
        agent.ask("（自主行动）现在没有玩家指令。先看状态和周围环境，挑一件安全、有意义的小事做，"
                + "可以连续做几步直到这件小事完成，然后简短说一句你在做什么。"
                + "不要破坏玩家建筑，不要攻击玩家；做完就停下，想休息就调用 idle。");
    }

    /** 配置里的名字被改了就同步重建实体。 */
    private static void syncBotName() {
        AiPlayerEntity bot = BOT;
        AiConfig config = AiConfig.get();
        if (bot == null || bot.isRemoved() || bot.isDeadOrDying()) {
            return;
        }
        String name = config.botName == null ? "" : config.botName.trim();
        if (!name.isEmpty() && !name.equals(bot.getName().getString())) {
            renameBot(name);
        }
    }

    public static String renameBot(String name) {
        if (BOT == null) {
            return "还没有 AI 玩家";
        }
        MinecraftServer server = SERVER;
        if (server == null) {
            return "服务器还没启动";
        }
        ServerLevel level = BOT.serverLevel();
        BlockPos at = BOT.blockPosition();
        removeBot();
        String result = spawnBot(server, level, at, 0, 0);
        return "已把 AI 玩家改名为 " + name + "，" + result;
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
            spawnBot(server, server.overworld(), server.overworld().getSharedSpawnPos());
        }
    }

    public static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base) {
        return spawnBot(server, level, base, 6, 16);
    }

    public static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base,
                                  int minDistance, int maxDistance) {
        if (BOT != null && !BOT.isRemoved() && !BOT.isDeadOrDying()) {
            return "AI 玩家已经在世界里了";
        }
        if (BOT != null) {
            removeBot();
        }
        BlockPos surface = findSurfaceSpawn(level, base, Math.max(0, minDistance), Math.max(minDistance, maxDistance));
        Vec3 pos = new Vec3(surface.getX() + 0.5, surface.getY(), surface.getZ() + 0.5);
        AiPlayerEntity bot = AiPlayerEntity.create(server, level, AiConfig.get().botName, pos, 0f);
        bot.setInvulnerable(AiConfig.get().invulnerable);
        BOT = bot;
        CONTROLLER = new BotController(server, bot);
        return "已生成 AI 玩家 " + AiConfig.get().botName
                + " @ (" + surface.getX() + ", " + surface.getY() + ", " + surface.getZ() + ")";
    }

    /** 在参考点周围找一个真正的地表位置，避免钻进洞穴或和玩家重叠。 */
    private static BlockPos findSurfaceSpawn(ServerLevel level, BlockPos base, int minDistance, int maxDistance) {
        for (int radius = Math.max(0, minDistance); radius <= maxDistance; radius++) {
            int steps = radius <= 0 ? 1 : Math.max(12, radius * 8);
            for (int i = 0; i < steps; i++) {
                double angle = 2 * Math.PI * i / steps;
                int x = base.getX() + (int) Math.round(Math.cos(angle) * radius);
                int z = base.getZ() + (int) Math.round(Math.sin(angle) * radius);
                if (base.distSqr(new BlockPos(x, base.getY(), z)) < (double) minDistance * minDistance) {
                    continue;
                }
                BlockPos feet = surfaceAt(level, x, z);
                if (feet != null) {
                    return feet;
                }
            }
        }
        BlockPos fallback = surfaceAt(level, base.getX(), base.getZ());
        if (fallback != null) {
            return fallback;
        }
        return new BlockPos(base.getX(),
                level.getHeight(Heightmap.Types.WORLD_SURFACE, base.getX(), base.getZ()),
                base.getZ());
    }

    /** 用高度图找地表，再从地表附近上下试探可站立的位置。 */
    private static BlockPos surfaceAt(ServerLevel level, int x, int z) {
        int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        for (int offset = 0; offset <= 4; offset++) {
            BlockPos feet = new BlockPos(x, top + offset, z);
            if (isStandable(level, feet)) {
                return feet;
            }
        }
        for (int offset = 1; offset <= 4; offset++) {
            BlockPos feet = new BlockPos(x, top - offset, z);
            if (isStandable(level, feet)) {
                return feet;
            }
        }
        return null;
    }

    private static boolean isStandable(ServerLevel level, BlockPos feet) {
        if (!level.getFluidState(feet).isEmpty() || !level.getFluidState(feet.above()).isEmpty()) {
            return false;
        }
        if (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()) {
            return false;
        }
        if (!level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()) {
            return false;
        }
        return !level.getBlockState(feet.below()).getCollisionShape(level, feet.below()).isEmpty();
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
        bot.getServer().getPlayerList().remove(bot);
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
                .append("，无敌：").append(config.invulnerable ? "开" : "关")
                .append("，图片输入：").append(config.vision ? "开" : "关");
        sb.append("\n提示词：").append(config.systemPrompt == null || config.systemPrompt.isBlank()
                ? "内置默认" : "自定义（" + config.systemPrompt.length() + " 字）");
        if (isResting()) {
            sb.append("，休眠中（还剩 ").append(restRemainingSeconds()).append(" 秒）");
        }
        sb.append("\n外部通道：");
        if (BRIDGE != null && BRIDGE.isRunning()) {
            sb.append("http://").append(BRIDGE.address()).append("/tools（token 用 /aiplayer bridge token 查看）");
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
