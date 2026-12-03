package com.caellab.aiplayer.mc;

import com.caellab.aiplayer.agent.AgentHost;
import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.agent.Timeline;
import com.caellab.aiplayer.bridge.BridgeServer;
import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.llm.LlmClient;
import com.caellab.aiplayer.mc.bot.AiPlayerEntity;
import com.caellab.aiplayer.mc.bot.BotController;
import com.caellab.aiplayer.mc.bot.McTools;
import com.caellab.aiplayer.mc.command.AiPlayerCommand;
import com.caellab.aiplayer.mc.net.ScreenshotBridge;
import com.caellab.aiplayer.memory.MemoryStore;
import com.caellab.aiplayer.memory.WaypointStore;
import com.caellab.aiplayer.tools.ToolRegistry;
import com.caellab.aiplayer.world.WorldState;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

public final class AiPlayerMod implements ModInitializer {
    public static final String MOD_ID = "aiplayer";

    public static MinecraftServer SERVER;
    public static volatile AiPlayerEntity BOT;
    public static BotController CONTROLLER;
    public static ToolRegistry TOOLS;
    public static AiAgent AGENT;
    public static BridgeServer BRIDGE;

    private static long nextAutonomyTick;
    private static long nextPerceptionTick;
    private static long idleUntilTick;
    private static int deadTicks;
    /** 玩家说话后，上一次为了让他先回应而打断动作的 tick。 */
    private static long lastChatInterrupt;
    /** 上一次死亡的现场，重生后交给 AI，别让它装没死过。 */
    private static String lastDeathInfo;
    /** 本次生成的坐标来源提示，重生事件里带给 AI。 */
    private static String spawnNote = "";
    private static boolean deathHandled;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final List<String> chatBuffer = new ArrayList<>();
    private static final int CHAT_BATCH_TICKS = 40;
    private static final int CHAT_BUFFER_LIMIT = 12;
    private static long chatFlushTick;

    @Override
    public void onInitialize() {
        AiConfig.init(FabricLoader.getInstance().getConfigDir());
        MemoryStore.init(FabricLoader.getInstance().getConfigDir());
        WaypointStore.init(FabricLoader.getInstance().getConfigDir());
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
            // 状态跟着存档走：换世界就是新的一份记忆、路点、任务和时间线
            Path worldDir = server.getWorldPath(LevelResource.ROOT);
            WorldState.init(worldDir);
            MemoryStore.attachWorld(worldDir);
            WaypointStore.attachWorld(worldDir);
            Timeline.get().clear();
            Timeline.get().restore(WorldState.get().timeline);
            Timeline.get().record("server", "服务器启动");
            migrateRespawnFromConfig();
            restoreRest(server);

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
                    },
                    () -> AGENT == null ? "" : AGENT.promptText());
            BridgeServer.setVersion(FabricLoader.getInstance().getModContainer(MOD_ID)
                    .map(container -> container.getMetadata().getVersion().getFriendlyString())
                    .orElse("dev"));
            BRIDGE.start();
            WorldState state = WorldState.get();
            if (state.task != null && !state.task.isBlank()) {
                AGENT.restoreTask(state.task, state.taskSince, state.taskActiveMillis);
            }
            nextAutonomyTick = server.getTickCount()
                    + 20L * Math.max(5, AiConfig.get().autonomyIntervalSeconds);
            if (AiConfig.get().autoSpawn) {
                spawnAtRespawnPoint(server, false);
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            // 不再自动生成：新世界第一次有人进来时，告诉玩家怎么召唤
            if (AiConfig.get().autoSpawn || BOT != null || !WorldState.ready()) {
                return;
            }
            WorldState state = WorldState.get();
            if (state.hintShown) {
                return;
            }
            state.hintShown = true;
            state.save();
            ServerPlayer player = handler.getPlayer();
            player.sendSystemMessage(Component.literal("[AI Player] ").withStyle(ChatFormatting.AQUA)
                    .append(Component.literal("想叫一个 AI 同伴出来：").withStyle(ChatFormatting.WHITE))
                    .append(Component.literal("/aiplayer spawn").withStyle(ChatFormatting.YELLOW)));
            player.sendSystemMessage(Component.literal("第一次用先填 Key：").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal("/aiplayer key <API Key>").withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal("，其它设置看 ").withStyle(ChatFormatting.GRAY))
                    .append(Component.literal("/aiplayer help").withStyle(ChatFormatting.YELLOW)));
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (CONTROLLER != null) {
                CONTROLLER.tick();
            }
            if (AGENT != null) {
                AGENT.onGameTick();
            }
            tickDeadBot(server);
            syncBotName();
            tickAutonomy(server);
            tickChat(server);
            tickPerception(server);
            // 每 10 秒把任务/时间线/位置落一次盘，崩了也不至于全丢
            if (server.getTickCount() % 200 == 0) {
                saveWorldState();
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            saveWorldState();
            if (BRIDGE != null) {
                BRIDGE.stop();
            }
            if (CONTROLLER != null) {
                CONTROLLER.shutdown();
            }
            MemoryStore.detachWorld();
            WaypointStore.detachWorld();
            WorldState.detach();
            BOT = null;
            CONTROLLER = null;
            AGENT = null;
            TOOLS = null;
            BRIDGE = null;
            SERVER = null;
            deadTicks = 0;
            idleUntilTick = 0;
            lastDeathInfo = null;
            deathHandled = false;
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (sender == null || sender == BOT) {
                return;
            }
            String text = message.signedContent();
            if (BRIDGE != null) {
                BRIDGE.broadcastChat(sender.getName().getString(), text);
            }
            Timeline.get().record("chat", sender.getName().getString() + "：" + text);
            AiAgent agent = AGENT;
            if (agent == null || BOT == null || !AiConfig.get().autoRespond || text.isBlank()) {
                return;
            }
            // 不再只认“ai”关键词：玩家所有聊天都先攒着，等对方说完再交给 AI 自己判断
            synchronized (chatBuffer) {
                chatBuffer.add(sender.getName().getString() + "：" + text);
                while (chatBuffer.size() > CHAT_BUFFER_LIMIT) {
                    chatBuffer.remove(0);
                }
            }
            if (SERVER != null) {
                chatFlushTick = SERVER.getTickCount() + CHAT_BATCH_TICKS;
            }
            // 正在忙着自主行动的话，让它做完手上这一步就收尾，别让玩家干等
            agent.requestYield();
            wake();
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
        AiAgent agent = AGENT;
        if (agent != null) {
            String task = agent.taskLine();
            if (!task.isEmpty()) {
                sb.append("\n").append(task);
            }
        }
        return sb.toString();
    }

    /** 假玩家掉血时由实体回调：记伤害来源，顺便准备叫醒 AI 让它反应。 */
    public static void onBotDamaged(DamageSource source, float amount, float healthAfter) {
        BotController controller = CONTROLLER;
        if (controller != null) {
            controller.recordDamage(source, amount, healthAfter);
        }
    }

    /** 有怪靠近 / 玩家挨打或走远 / 刚被打：空闲时主动交给 AI，不用玩家自己报坐标。 */
    private static void tickPerception(MinecraftServer server) {
        AiConfig config = AiConfig.get();
        BotController controller = CONTROLLER;
        AiAgent agent = AGENT;
        if (controller == null || agent == null || BOT == null || BOT.isDeadOrDying() || BOT.isRemoved()) {
            return;
        }
        if (!config.perception || agent.isBusy()) {
            return;
        }
        long now = server.getTickCount();
        if (now < nextPerceptionTick) {
            return;
        }
        List<String> pending = controller.pendingAlerts();
        if (pending.isEmpty()) {
            return;
        }
        if (isResting()) {
            // 休眠期间只有挨打才叫醒，别的感知攒着
            boolean hurt = pending.stream().anyMatch(line -> line.startsWith("你刚被"));
            if (!hurt) {
                return;
            }
            wake();
        }
        controller.markAlertsConsumed();
        nextPerceptionTick = now + 60;
        StringBuilder text = new StringBuilder("（周围感知，不是玩家在跟你说话）\n");
        for (String line : pending) {
            text.append("- ").append(line).append('\n');
        }
        text.append("该跑就跑、该打就打，不用回答；想提醒玩家再用 send_chat。");
        agent.alert(text.toString(), 6);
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

    // ------------------------------------------------------------------
    // 存档状态：任务、休眠、时间线、位置和背包
    // ------------------------------------------------------------------

    /** 老版本把重生点存在全局配置里，第一次挂存档时迁进去，之后不再串档。 */
    private static void migrateRespawnFromConfig() {
        WorldState state = WorldState.get();
        AiConfig config = AiConfig.get();
        if (!state.hasRespawn() && config.respawnDimension != null && !config.respawnDimension.isBlank()) {
            state.respawnDimension = config.respawnDimension;
            state.respawnX = config.respawnX;
            state.respawnY = config.respawnY;
            state.respawnZ = config.respawnZ;
            state.save();
        }
        if (config.respawnDimension != null && !config.respawnDimension.isBlank()) {
            config.respawnDimension = "";
            config.save();
        }
    }

    /** 上次下线时还在休眠的话，接着睡到点。 */
    private static void restoreRest(MinecraftServer server) {
        long remain = WorldState.get().restUntil - System.currentTimeMillis();
        idleUntilTick = remain > 0 ? server.getTickCount() + remain / 50L : 0;
    }

    /** 把任务、休眠、时间线、位置和背包落盘；关服和每 10 秒都会调。 */
    public static void saveWorldState() {
        if (!WorldState.ready()) {
            return;
        }
        WorldState state = WorldState.get();
        AiAgent agent = AGENT;
        state.task = agent == null ? null : agent.taskText();
        state.taskSince = agent == null ? 0L : agent.taskSince();
        state.taskActiveMillis = agent == null ? 0L : agent.taskActiveMillis();
        state.restUntil = isResting() ? System.currentTimeMillis() + restRemainingSeconds() * 1000L : 0L;
        state.setTimeline(Timeline.get().snapshot(160));
        AiPlayerEntity bot = BOT;
        if (bot != null && !bot.isRemoved() && !bot.isDeadOrDying()) {
            state.bot = snapshotBot(bot);
        }
        state.save();
    }

    private static WorldState.BotSnapshot snapshotBot(AiPlayerEntity bot) {
        WorldState.BotSnapshot snap = new WorldState.BotSnapshot();
        snap.name = bot.getName().getString();
        snap.dimension = bot.serverLevel().dimension().location().toString();
        snap.x = bot.getX();
        snap.y = bot.getY();
        snap.z = bot.getZ();
        snap.yaw = bot.getYRot();
        snap.pitch = bot.getXRot();
        snap.health = bot.getHealth();
        snap.maxHealth = bot.getMaxHealth();
        snap.food = bot.getFoodData().getFoodLevel();
        snap.saturation = bot.getFoodData().getSaturationLevel();
        Inventory inventory = bot.getInventory();
        snap.selectedSlot = inventory.selected;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            WorldState.Item item = new WorldState.Item(
                    BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), i);
            item.data = encodeStack(stack);
            snap.inventory.add(item);
        }
        return snap;
    }

    /** 物品整份存成 base64 NBT，附魔、名字、容器内容都不会丢。 */
    private static String encodeStack(ItemStack stack) {
        try {
            Tag tag = ItemStack.CODEC.encodeStart(NbtOps.INSTANCE, stack).result().orElse(null);
            if (!(tag instanceof CompoundTag compound)) {
                return "";
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                NbtIo.write(compound, out);
            }
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (Throwable t) {
            return "";
        }
    }

    private static ItemStack decodeStack(WorldState.Item item) {
        try {
            if (item.data != null && !item.data.isBlank()) {
                byte[] bytes = Base64.getDecoder().decode(item.data);
                CompoundTag tag = NbtIo.read(new DataInputStream(new ByteArrayInputStream(bytes)));
                if (tag != null) {
                    ItemStack stack = ItemStack.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(ItemStack.EMPTY);
                    if (!stack.isEmpty()) {
                        return stack;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            var id = new ResourceLocation(item.id);
            var type = BuiltInRegistries.ITEM.get(id);
            return new ItemStack(type, Math.max(1, Math.min(64, item.count)));
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    /**
     * 把上次的生命、饱食度和背包接回来。
     * 背包只在完全空的时候才填，避免把原版 playerdata 已经还原好的附魔冲掉。
     */
    private static void restoreSnapshot(AiPlayerEntity bot) {
        if (!WorldState.ready()) {
            return;
        }
        WorldState.BotSnapshot snap = WorldState.get().bot;
        if (snap == null) {
            return;
        }
        if (snap.dimension != null && !snap.dimension.isBlank()
                && !snap.dimension.equals(bot.serverLevel().dimension().location().toString())) {
            return;
        }
        if (snap.health > 0) {
            float max = snap.maxHealth > 0 ? snap.maxHealth : bot.getMaxHealth();
            bot.setHealth(Math.min(max, snap.health));
        }
        bot.getFoodData().setFoodLevel(Math.max(0, Math.min(20, snap.food)));
        bot.getFoodData().setSaturation(Math.max(0, snap.saturation));
        Inventory inventory = bot.getInventory();
        boolean empty = true;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (!inventory.getItem(i).isEmpty()) {
                empty = false;
                break;
            }
        }
        if (empty) {
            for (WorldState.Item item : snap.inventory) {
                if (item.slot < 0 || item.slot >= inventory.getContainerSize() || item.count <= 0) {
                    continue;
                }
                inventory.setItem(item.slot, decodeStack(item));
            }
        }
        if (snap.selectedSlot >= 0 && snap.selectedSlot <= 8) {
            inventory.selected = snap.selectedSlot;
        }
    }

    /** 没人说话时也自己活动一下；有 API Key 才跑，避免刷失败日志。 */
    private static void tickAutonomy(MinecraftServer server) {
        AiConfig config = AiConfig.get();
        AiAgent agent = AGENT;
        if (!config.autonomy || agent == null || BOT == null || BOT.isDeadOrDying() || BOT.isRemoved()) {
            return;
        }
        if (isResting() || config.effectiveApiKey().isEmpty() || agent.isBusy() || agent.hasTask() || agent.isPlayerWaiting()) {
            return;
        }
        long now = server.getTickCount();
        if (now < nextAutonomyTick) {
            return;
        }
        nextAutonomyTick = now + 20L * Math.max(5, config.autonomyIntervalSeconds);
        agent.askAutonomy("（自主行动）现在没有玩家指令。先看状态和周围环境，挑一个具体、能在几分钟内完成的小目标"
                + "（例如砍几个木头、走到附近一个地方、找一种方块）。"
                + "定下来先用 set_task 记下目标，然后连续调用工具直到完成，做完用 finish_task 收尾。"
                + "不要反复查看同一个状态，不要只转头看；一步做完就立刻做下一步。"
                + "需要等方块或怪物变化时才用 wait，不要用 wait 拖时间。"
                + "不要破坏玩家建筑，不要攻击玩家；没事可做时不用硬找事。"
                + "找到安全、想经常回来的地方，可以用 set_respawn 把重生点定在那里。", 8);
    }

    /** 玩家聊天先攒 2 秒，连着发多条也一起看；由 AI 自己决定回不回、回几条。 */
    private static void tickChat(MinecraftServer server) {
        AiAgent agent = AGENT;
        AiConfig config = AiConfig.get();
        if (agent == null || BOT == null || !config.autoRespond) {
            synchronized (chatBuffer) {
                chatBuffer.clear();
            }
            return;
        }
        // 死了先别在阴间回话，等 5 秒重生后一起处理
        if (BOT.isDeadOrDying() || BOT.isRemoved()) {
            return;
        }
        if (agent.isBusy()) {
            boolean waiting;
            synchronized (chatBuffer) {
                waiting = !chatBuffer.isEmpty();
            }
            long now = server.getTickCount();
            // 玩家说完 2 秒 + 再等 2 秒还没空：打断长动作（挖矿/采集/寻路/计划），先回人
            if (waiting && now >= chatFlushTick + 40 && now - lastChatInterrupt > 60) {
                lastChatInterrupt = now;
                Timeline.get().record("chat", "玩家在说话，先停下手上的动作回应");
                // 模型还在想就直接掐掉，别让玩家干等
                agent.interruptForChat();
                BotController controller = CONTROLLER;
                if (controller != null) {
                    controller.yieldForChat();
                }
            }
            return;
        }
        if (server.getTickCount() < chatFlushTick) {
            return;
        }
        List<String> batch;
        synchronized (chatBuffer) {
            if (chatBuffer.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(chatBuffer);
            chatBuffer.clear();
        }
        StringBuilder prompt = new StringBuilder("（玩家聊天，可能连着发了好几条）\n");
        for (String line : batch) {
            prompt.append("- ").append(line).append("\n");
        }
        prompt.append("\n请像普通玩家一样决定要不要回复。");
        if (!server.isDedicatedServer()) {
            prompt.append("现在是单人/局域网，通常都应该回一句。");
        } else {
            prompt.append("如果是在对你说就回，明显与你无关可以不回。");
        }
        prompt.append("想回复可以调用 send_chat（可以分多条，但每条要说完整，别刷屏），也可以直接给最终回复；"
                + "不想回就只输出 [不回复]。");
        wake();
        agent.askChat(prompt.toString());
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

    /** 不无敌时万一死了，过 5 秒自动收尸并按需重新生成；对话和记忆都保留。 */
    private static void tickDeadBot(MinecraftServer server) {
        AiPlayerEntity bot = BOT;
        if (bot == null || !bot.isDeadOrDying()) {
            deadTicks = 0;
            return;
        }
        if (CONTROLLER != null) {
            CONTROLLER.shutdown();
        }
        // die() 没来得及回调的兜底：至少把死亡现场记下来
        if (!deathHandled) {
            onBotDeath(bot, null);
        }
        deadTicks++;
        if (deadTicks < 100) {
            return;
        }
        deadTicks = 0;
        // 死亡重生跟「开服自动生成」无关：既然已经在世界里，死了就该回来
        boolean respawn = true;
        removeBot();
        if (respawn) {
            spawnAtRespawnPoint(server, true);
        }
    }

    /** 死亡现场：死因、凶手、坐标、背包。die() 在掉落物品之前调用，所以这里还能看到原背包。 */
    public static void onBotDeath(AiPlayerEntity bot, DamageSource source) {
        if (deathHandled) {
            return;
        }
        deathHandled = true;
        String cause = source == null ? "未知" : BotController.damageCause(source);
        Entity attacker = source == null ? null : source.getEntity();
        String who = attacker == null || attacker == bot ? ""
                : "，凶手：" + attacker.getName().getString() + "（"
                + BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()) + "）";
        String detail = "死因：" + cause + who
                + "；死亡地点 (" + bot.getBlockX() + ", " + bot.getBlockY() + ", " + bot.getBlockZ()
                + ") · " + bot.serverLevel().dimension().location().getPath()
                + "；当时背包：" + topInventory(bot);
        lastDeathInfo = detail;
        // 死了就别再拿旧快照恢复背包，不然等于把掉落物刷回来
        if (WorldState.ready()) {
            WorldState.get().bot = null;
            saveWorldState();
        }
        if (MemoryStore.ready() && AiConfig.get().memory.enabled) {
            // 自动落一个 deaths.md，索引里每轮都能看到，免得它下次又忘了自己死过
            MemoryStore.get().append(MemoryStore.Scope.WORLD, "deaths",
                    "[" + LocalDateTime.now().format(CLOCK) + "] " + detail);
        }
        if (AGENT != null) {
            AGENT.onDeath(detail);
        } else {
            Timeline.get().record("death", detail);
            if (MemoryStore.ready()) {
                MemoryStore.get().journalAppend("死亡：" + detail);
            }
        }
    }

    private static String topInventory(AiPlayerEntity bot) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = bot.getInventory().getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().replace("minecraft:", ""),
                    stack.getCount(), Integer::sum);
        }
        if (counts.isEmpty()) {
            return "空";
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (shown > 0) {
                sb.append("、");
            }
            sb.append(entry.getKey()).append("x").append(entry.getValue());
            if (++shown >= 8) {
                sb.append("……");
                break;
            }
        }
        return sb.toString();
    }

    public static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base) {
        return spawnBot(server, level, base, 6, 16, false);
    }

    /** AI 自己挑的重生点；睡床或 set_respawn 工具都会写到这里（跟着存档）。 */
    public static String setRespawnPoint(BlockPos pos, String dimension) {
        if (!WorldState.ready()) {
            return "存档状态还没准备好，稍后再试";
        }
        WorldState state = WorldState.get();
        state.respawnDimension = dimension == null ? "" : dimension;
        state.respawnX = pos.getX();
        state.respawnY = pos.getY();
        state.respawnZ = pos.getZ();
        state.save();
        Timeline.get().record("respawn", "重生点设在 (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
                + ") · " + dimension);
        return "重生点已设在 (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ") · " + dimension;
    }

    public static String clearRespawnPoint() {
        if (!WorldState.ready()) {
            return "存档状态还没准备好，稍后再试";
        }
        WorldState state = WorldState.get();
        state.respawnDimension = "";
        state.save();
        return "已清掉自己选的重生点，以后死了回世界出生点";
    }

    public static String respawnInfo() {
        if (!WorldState.ready()) {
            return "重生点：存档还没加载";
        }
        WorldState state = WorldState.get();
        if (!state.hasRespawn()) {
            return "重生点：没设，死了回世界出生点。用 set_respawn 或睡床可以自己选";
        }
        return "重生点：(" + state.respawnX + ", " + state.respawnY + ", " + state.respawnZ
                + ") · " + state.respawnDimension;
    }

    /** 死亡/开服自动生成：优先回到 AI 自己选的重生点，其次回上次下线的地方。 */
    private static void spawnAtRespawnPoint(MinecraftServer server, boolean afterDeath) {
        WorldState state = WorldState.ready() ? WorldState.get() : null;
        if (state != null && state.hasRespawn()) {
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.dimension().location().toString().equals(state.respawnDimension)) {
                    continue;
                }
                spawnNote = "（回到你自己设的重生点；想换地方用 set_respawn 或睡床）";
                BlockPos base = new BlockPos(state.respawnX, state.respawnY, state.respawnZ);
                spawnBot(server, level, base, 0, 4, afterDeath);
                return;
            }
            spawnNote = "（原重生点所在维度已经找不到了，这次回世界出生点）";
        } else if (state != null && state.bot != null && !afterDeath
                && state.bot.dimension != null && !state.bot.dimension.isBlank()) {
            // 没有重生点但有上次下线的位置：接着在那儿上线
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.dimension().location().toString().equals(state.bot.dimension)) {
                    continue;
                }
                spawnNote = "（接着上次下线的地方上线）";
                BlockPos base = BlockPos.containing(state.bot.x, state.bot.y, state.bot.z);
                spawnBot(server, level, base, 0, 4, false);
                return;
            }
        } else {
            spawnNote = "（还没设过重生点，这次回世界出生点；用 set_respawn 或睡床可以自己选）";
        }
        spawnBot(server, server.overworld(), server.overworld().getSharedSpawnPos(), 6, 16, afterDeath);
    }


    public static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base,
                                  int minDistance, int maxDistance) {
        return spawnBot(server, level, base, minDistance, maxDistance, false);
    }

    private static String spawnBot(MinecraftServer server, ServerLevel level, BlockPos base,
                                   int minDistance, int maxDistance, boolean afterDeath) {
        if (BOT != null && !BOT.isRemoved() && !BOT.isDeadOrDying()) {
            return "AI 玩家已经在世界里了";
        }
        if (BOT != null) {
            removeBot();
        }
        deathHandled = false;
        BlockPos surface = findSurfaceSpawn(level, base, Math.max(0, minDistance), Math.max(minDistance, maxDistance));
        Vec3 pos = new Vec3(surface.getX() + 0.5, surface.getY(), surface.getZ() + 0.5);
        AiPlayerEntity bot = AiPlayerEntity.create(server, level, AiConfig.get().botName, pos, 0f);
        bot.setInvulnerable(AiConfig.get().invulnerable);
        BOT = bot;
        if (!afterDeath) {
            // 接着上次的生命、饱食度和背包；死亡重生不恢复，免得把掉落物刷回来
            restoreSnapshot(bot);
        }
        CONTROLLER = new BotController(server, bot);
        wake();
        if (AGENT != null) {
            String detail = "位置 (" + surface.getX() + ", " + surface.getY() + ", " + surface.getZ()
                    + ") · " + level.dimension().location().getPath();
            if (afterDeath) {
                String note = spawnNote.isBlank() ? "" : "\n" + spawnNote;
                AGENT.onRespawn(detail + note + (lastDeathInfo == null ? "" : "。\n上次死亡：" + lastDeathInfo));
            } else {
                AGENT.onJoin(detail);
            }
        }
        lastDeathInfo = null;
        spawnNote = "";
        if (AGENT != null && AGENT.hasTask()) {
            AGENT.resumeTask();
        }
        return "已生成 AI 玩家 " + AiConfig.get().botName
                + " @ (" + surface.getX() + ", " + surface.getY() + ", " + surface.getZ() + ")";
    }

    /** 在参考点周围找一个真正的地表位置，避免钻进洞穴或和玩家重叠。 */
    private static BlockPos findSurfaceSpawn(ServerLevel level, BlockPos base, int minDistance, int maxDistance) {
        // 重生点/原地重生成：先认准存下来的那一格，地下基地也能回得去
        if (maxDistance <= 4 && isStandable(level, base) && !hasHostilesNear(level, base, 12)) {
            return base;
        }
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
                if (feet != null && !hasHostilesNear(level, feet, 12)) {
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

    /** 出生点附近有怪就换一个，别一睁眼就站在苦力怕脸上。 */
    private static boolean hasHostilesNear(ServerLevel level, BlockPos feet, double radius) {
        AABB box = new AABB(feet.getX() - radius, feet.getY() - 4, feet.getZ() - radius,
                feet.getX() + radius + 1, feet.getY() + 4, feet.getZ() + radius + 1);
        return !level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, box,
                entity -> entity.isAlive() && entity instanceof net.minecraft.world.entity.monster.Enemy)
                .isEmpty();
    }

    public static String removeBot() {
        if (BOT == null) {
            return "还没有 AI 玩家";
        }
        // 手动收回时把位置和背包存下来，下次召唤还能接上
        saveWorldState();
        AiPlayerEntity bot = BOT;
        BOT = null;
        if (CONTROLLER != null) {
            CONTROLLER.shutdown();
            CONTROLLER = null;
        }
        // 注意：不在这里 reset Agent。死亡/收回/改名都不该让 AI 忘记刚才发生了什么；
        // 真要清空短期对话用 /aiplayer reset（会先写交接文档）或 resetConversation()。
        bot.getServer().getPlayerList().remove(bot);
        bot.discard();
        return "已移除 AI 玩家";
    }

    /** 手动清空短期对话；长期记忆和档案不动。 */
    public static String resetConversation() {
        AiAgent agent = AGENT;
        if (agent == null) {
            return "AI 还没准备好";
        }
        agent.reset();
        Timeline.get().record("memory", "短期对话被手动清空");
        return "短期对话已清空；长期记忆、档案和路点都还在";
    }

    /** 运行中直接改无敌，玩家不用去翻配置文件。 */
    public static String setInvulnerable(boolean value) {
        AiConfig config = AiConfig.get();
        config.invulnerable = value;
        config.save();
        AiPlayerEntity bot = BOT;
        boolean live = bot != null && !bot.isRemoved();
        if (live) {
            bot.setInvulnerable(value);
        }
        return "无敌已" + (value ? "开启" : "关闭") + (live ? "，立即生效" : "（还没有 AI 玩家，下次生成生效）");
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
                .append("，反射：").append(config.reflexes ? "开" : "关");
        if (BOT != null) {
            sb.append("（当前实体：").append(BOT.isInvulnerable() ? "无敌" : "会受伤").append("）");
        }
        sb.append("，图片输入：").append(config.vision ? "开" : "关")
                .append("，思考：").append(config.thinking).append("（").append(config.reasoningEffort).append("）");
        sb.append("\n感知：").append(config.perception ? "开（怪靠近、玩家挨打/走动会主动告诉 AI）" : "关")
                .append("，任务续跑：").append(config.taskLoop ? "开（没做完自动接着做）" : "关");
        sb.append("\n提示词：").append(config.systemPrompt == null || config.systemPrompt.isBlank()
                ? "内置默认" : "自定义（" + config.systemPrompt.length() + " 字）");
        if (MemoryStore.ready()) {
            sb.append("\n记忆：").append(MemoryStore.get().stats().replace("\n", "；"));
        }
        if (WorldState.ready()) {
            sb.append("\n存档状态：").append(WorldState.get().file());
            String goal = AGENT == null ? "" : AGENT.taskText();
            if (goal != null && !goal.isBlank()) {
                sb.append("（任务：").append(goal).append("）");
            }
        }
        if (isResting()) {
            sb.append("，休眠中（还剩 ").append(restRemainingSeconds()).append(" 秒）");
        }
        sb.append("\n外部通道：");
        if (BRIDGE != null && BRIDGE.isRunning()) {
            sb.append("http://").append(BRIDGE.address()).append("/prompt（提示词+操作说明）");
            sb.append("\n状态/记忆：/status、/memory（token 用 /aiplayer bridge token 查看）");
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
        public String clockTag() {
            String real = LocalDateTime.now().format(CLOCK);
            AiPlayerEntity bot = BOT;
            if (bot == null || bot.isRemoved() || bot.isDeadOrDying()) {
                return real;
            }
            long dayTime = bot.serverLevel().getDayTime();
            long day = dayTime / 24000L;
            int clock = (int) ((dayTime % 24000L + 6000L) % 24000L);
            return real + " · 第" + (day + 1) + "天 "
                    + String.format(Locale.ROOT, "%02d:%02d", clock / 1000, clock % 1000 * 60 / 1000);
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
            Timeline.get().record("chat", AiConfig.get().botName + "：" + text);
        }

        @Override
        public Executor gameExecutor() {
            return server::execute;
        }

        @Override
        public boolean isBusy() {
            return AGENT != null && AGENT.isBusy();
        }

        @Override
        public CompletableFuture<Void> delayTicks(int ticks) {
            BotController controller = CONTROLLER;
            return controller == null ? CompletableFuture.completedFuture(null) : controller.delay(ticks);
        }
    }
}
