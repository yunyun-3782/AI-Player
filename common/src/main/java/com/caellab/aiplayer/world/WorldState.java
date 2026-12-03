package com.caellab.aiplayer.world;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 跟着存档走的一份 AI 状态：任务、休眠、重生点、时间线、上次在线时的位置/生命/背包。
 * 落在 {@code <存档>/aiplayer/state.json}，换世界就是新的一份，不会串档。
 *
 * <p>这里只存数据，不碰 Minecraft 类型；快照和还原由各版本的 AiPlayerMod 负责。
 */
public final class WorldState {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final int MAX_TIMELINE = 160;

    private static WorldState instance;

    /** 首次进世界的那条「怎么召唤 AI」提示发过了没有。 */
    public boolean hintShown;
    /** 当前任务（没完成的话，下次进世界接着做）。 */
    public String task;
    public long taskSince;
    /** 任务实际运行时间（毫秒，不含游戏暂停）。旧存档没有这个字段，按 0 算。 */
    public long taskActiveMillis;
    /** 休眠到什么时候（epoch 毫秒，0 表示没在休眠）。 */
    public long restUntil;
    /** AI 自己设的重生点。 */
    public String respawnDimension = "";
    public int respawnX;
    public int respawnY;
    public int respawnZ;
    public List<Event> timeline = new ArrayList<>();
    /** 上次在线时的快照；死亡后会被清掉，避免重生时把掉落的背包刷回来。 */
    public BotSnapshot bot;
    public long savedAt;

    /** 文件路径不进 JSON。 */
    private transient Path file;

    public WorldState() {
    }

    public static synchronized void init(Path worldDir) {
        WorldState state = new WorldState();
        state.file = worldDir.resolve("aiplayer").resolve("state.json");
        state.load();
        instance = state;
    }

    public static synchronized WorldState get() {
        if (instance == null) {
            throw new IllegalStateException("存档状态还没初始化");
        }
        return instance;
    }

    public static boolean ready() {
        return instance != null;
    }

    public static synchronized void detach() {
        instance = null;
    }

    public Path file() {
        return file;
    }

    public synchronized void save() {
        if (file == null) {
            return;
        }
        savedAt = System.currentTimeMillis();
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("state.json.tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException ignored) {
            // 只读存档、序列化失败之类的情况不该拖垮游戏
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            WorldState loaded = GSON.fromJson(reader, WorldState.class);
            if (loaded == null) {
                return;
            }
            hintShown = loaded.hintShown;
            task = loaded.task;
            taskSince = loaded.taskSince;
            taskActiveMillis = loaded.taskActiveMillis;
            restUntil = loaded.restUntil;
            respawnDimension = loaded.respawnDimension == null ? "" : loaded.respawnDimension;
            respawnX = loaded.respawnX;
            respawnY = loaded.respawnY;
            respawnZ = loaded.respawnZ;
            timeline = loaded.timeline == null ? new ArrayList<>() : loaded.timeline;
            bot = loaded.bot;
            savedAt = loaded.savedAt;
        } catch (IOException | RuntimeException ignored) {
        }
    }

    public synchronized void setTimeline(List<Event> events) {
        timeline = new ArrayList<>();
        if (events == null) {
            return;
        }
        int from = Math.max(0, events.size() - MAX_TIMELINE);
        for (int i = from; i < events.size(); i++) {
            Event event = events.get(i);
            if (event != null) {
                timeline.add(event);
            }
        }
    }

    public synchronized boolean hasRespawn() {
        return respawnDimension != null && !respawnDimension.isBlank();
    }

    public static final class Event {
        public long millis;
        public String category;
        public String text;

        public Event() {
        }

        public Event(long millis, String category, String text) {
            this.millis = millis;
            this.category = category;
            this.text = text;
        }
    }

    public static final class BotSnapshot {
        public String dimension = "";
        public double x;
        public double y;
        public double z;
        public float yaw;
        public float pitch;
        public float health = 20f;
        public float maxHealth = 20f;
        public int food = 20;
        public float saturation;
        public int selectedSlot;
        public List<Item> inventory = new ArrayList<>();
        /** 名字，改名后仍知道这是同一个 AI 的存档。 */
        public String name = "";
    }

    public static final class Item {
        public String id = "";
        public int count;
        public int slot;
        /** 整份物品的 base64 NBT（含附魔、名字、容器内容）；解析不了就退回 id + count。 */
        public String data = "";

        public Item() {
        }

        public Item(String id, int count, int slot) {
            this.id = id;
            this.count = count;
            this.slot = slot;
        }
    }
}
