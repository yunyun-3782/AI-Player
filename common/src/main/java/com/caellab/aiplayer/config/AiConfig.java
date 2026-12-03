package com.caellab.aiplayer.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模组配置。明文 JSON 存在 config/aiplayer.json，API Key 只在玩家自己的机器上。
 */
public final class AiConfig {
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static Path file;
    private static AiConfig instance;

    public String provider = "deepseek";
    public String wire = "openai";
    public String baseUrl = "https://api.deepseek.com";
    public String model = "deepseek-flash";
    /** 按供应商分别存 key，切换供应商不会把别家的 key 冲掉。 */
    public Map<String, String> keys = new LinkedHashMap<>();
    public double temperature = 0.7;
    public int maxTokens = 4096;
    /** 一次模型请求最多等多久（秒）。到点就报错让位，别让聊天一直排队。 */
    public int requestTimeoutSeconds = 90;
    /** 一轮对话最多调用多少次工具。复杂建造/采集任务会用到很多步，太小会一直“做太久了”。 */
    public int maxToolRounds = 40;
    /** 一个长期任务最多自动续跑多少分钟，到点才真正歇下来。 */
    public int taskMaxMinutes = 20;
    /** 短期对话的历史预算（字），超了把最老的一段归档进 journal 并让 AI 整理记忆。 */
    public int historyCharBudget = 30000;
    /**
     * 思考模式（DeepSeek 系）：auto = 第一轮先想、后面执行不想、聊天不想；on = 每轮都想；off = 全关。
     * 关掉能明显变快，代价是复杂情况容易犯傻。
     */
    public String thinking = "auto";
    /** 思考强度：high / max。 */
    public String reasoningEffort = "high";
    public String botName = "AI";
    /** AI 自己选的重生点；dimension 为空表示没设，死了回世界出生点。 */
    public String respawnDimension = "";
    public int respawnX;
    public int respawnY;
    public int respawnZ;
    /** 自定义系统提示词。空 = 用内置模板；支持 {bot} 和 {state} 占位符。 */
    public String systemPrompt = "";
    /** 当前模型是否支持图片输入。纯文本模型（如 deepseek-v4-pro）请关掉，否则截图会报错。 */
    public boolean vision = true;
    /** 每轮状态里带一份背包摘要（快捷栏、护甲、主要物品），不然模型看不见自己有什么。 */
    public boolean statusInventory = true;
    public boolean autoRespond = true;
    /** 进世界就自动生成一个 AI 玩家。默认关：新世界第一次进会给一条「怎么召唤」的提示，要不要加由玩家决定。 */
    public boolean autoSpawn = false;
    /** 假玩家是否无敌。默认关：能被打死、会掉血、摔落也有伤害，才像一起玩的人。 */
    public boolean invulnerable = false;
    /** 自主行动：没人说话时也自己看看世界、做点安全的小事。 */
    public boolean autonomy = true;
    /** AI 在场时打开暂停菜单/切窗口也不暂停世界（类似开 LAN）；关掉就按原版暂停。 */
    public boolean keepRunningWhenPaused = true;
    /** 反射层：被打了还手、血太少退开、苦力怕贴脸就跑、饿了吃东西，这些不问模型直接做。 */
    public boolean reflexes = true;
    public int autonomyIntervalSeconds = 20;
    /** 周围感知：怪靠近、玩家挨打/走动时主动告诉 AI，不用玩家自己报坐标。 */
    public boolean perception = true;
    /** 任务连续执行：多步任务没做完时自动接着做，不用玩家催。 */
    public boolean taskLoop = true;
    /** 长期记忆：AI 自己写 config/aiplayer/memory/*.md，还有自己的 profile.md。 */
    public Memory memory = new Memory();
    public Bridge bridge = new Bridge();

    public static final class Memory {
        public boolean enabled = true;
        /** 主题记忆最多多少个文件。 */
        public int maxFiles = 64;
        /** 单个记忆文件最多多少字。 */
        public int maxFileChars = 24000;
        /** 交接文档建议至少多少字（写短了会提示，但不拦）。 */
        public int handoverMinChars = 600;
        /** 短期对话被裁掉时自动归档进 journal。 */
        public boolean autoJournal = true;
    }

    public static final class Bridge {
        public boolean enabled = true;
        public String host = "127.0.0.1";
        public int port = 8765;
        public String token = "";
    }

    public static synchronized void init(Path configDir) {
        file = configDir.resolve("aiplayer.json");
        instance = readOrCreate();
    }

    public static synchronized AiConfig get() {
        if (instance == null) {
            throw new IllegalStateException("AiConfig 尚未初始化");
        }
        return instance;
    }

    public static synchronized void reload() {
        instance = readOrCreate();
    }

    private static AiConfig readOrCreate() {
        try {
            if (file != null && Files.isRegularFile(file)) {
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    AiConfig loaded = GSON.fromJson(reader, AiConfig.class);
                    if (loaded != null) {
                        return loaded.sanitized();
                    }
                } catch (JsonSyntaxException e) {
                    // 配置被改坏时不覆盖原文件，直接回退默认值，留给用户自己修
                    return new AiConfig().sanitized();
                }
            }
            AiConfig created = new AiConfig();
            created.save();
            return created;
        } catch (IOException e) {
            return new AiConfig();
        }
    }

    private AiConfig sanitized() {
        if (provider == null || provider.isBlank()) provider = "deepseek";
        if (wire == null || wire.isBlank()) wire = "openai";
        // 旧配置里的 DeepSeek 模型名已经在 2026-07 下线，顺手迁到现行 id
        if ("deepseek".equals(provider)) {
            if ("deepseek-chat".equals(model)) {
                model = "deepseek-flash";
                vision = true;
            } else if ("deepseek-reasoner".equals(model)) {
                model = "deepseek-v4-pro";
                vision = false;
            }
        }
        if (keys == null) keys = new LinkedHashMap<>();
        if (memory == null) memory = new Memory();
        if (memory.maxFiles < 8) memory.maxFiles = 8;
        if (memory.maxFiles > 512) memory.maxFiles = 512;
        if (memory.maxFileChars < 2000) memory.maxFileChars = 24000;
        if (memory.handoverMinChars < 100) memory.handoverMinChars = 600;
        if (taskMaxMinutes < 1) taskMaxMinutes = 20;
        if (taskMaxMinutes > 240) taskMaxMinutes = 240;
        if (historyCharBudget < 4000) historyCharBudget = 30000;
        if (historyCharBudget > 200000) historyCharBudget = 200000;
        if (bridge == null) bridge = new Bridge();
        if (bridge.host == null || bridge.host.isBlank()) bridge.host = "127.0.0.1";
        if (bridge.port < 1 || bridge.port > 65535) bridge.port = 8765;
        if (botName == null || botName.isBlank()) botName = "AI";
        if (botName.length() > 16) botName = botName.substring(0, 16);
        if (respawnDimension == null) respawnDimension = "";
        if (systemPrompt == null) systemPrompt = "";
        if (thinking == null || thinking.isBlank()) thinking = "auto";
        thinking = thinking.trim().toLowerCase(java.util.Locale.ROOT);
        if (!thinking.equals("auto") && !thinking.equals("on") && !thinking.equals("off")) {
            thinking = "auto";
        }
        if (reasoningEffort == null || reasoningEffort.isBlank()) reasoningEffort = "high";
        reasoningEffort = reasoningEffort.trim().toLowerCase(java.util.Locale.ROOT);
        if (!reasoningEffort.equals("minimal") && !reasoningEffort.equals("low")
                && !reasoningEffort.equals("medium") && !reasoningEffort.equals("high")
                && !reasoningEffort.equals("max")) {
            reasoningEffort = "high";
        }
        if (maxTokens < 256) maxTokens = 4096;
        if (requestTimeoutSeconds < 20) requestTimeoutSeconds = 90;
        if (requestTimeoutSeconds > 300) requestTimeoutSeconds = 300;
        // 16 是旧默认值；老配置里的 16 多半是没改过，顺手抬到新默认
        if (maxToolRounds == 16) maxToolRounds = 40;
        if (maxToolRounds < 1) maxToolRounds = 40;
        if (autonomyIntervalSeconds < 5) autonomyIntervalSeconds = 5;
        if (autonomyIntervalSeconds > 600) autonomyIntervalSeconds = 600;
        return this;
    }

    public synchronized void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException ignored) {
            // 只读目录之类的情况不该拖垮游戏
        }
    }

    public String effectiveApiKey() {
        String key = keys.get(provider);
        return key == null ? "" : key.trim();
    }

    public void setApiKey(String value) {
        keys.put(provider, value == null ? "" : value.trim());
    }

    /** 给聊天栏/日志看的脱敏 key。 */
    public String maskedKey() {
        String key = effectiveApiKey();
        if (key.isEmpty()) return "未设置";
        if (key.length() <= 10) return key.charAt(0) + "***";
        return key.substring(0, 6) + "..." + key.substring(key.length() - 4);
    }

    public synchronized String ensureBridgeToken() {
        if (bridge.token == null || bridge.token.isBlank()) {
            byte[] bytes = new byte[8];
            new SecureRandom().nextBytes(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            bridge.token = sb.toString();
            save();
        }
        return bridge.token;
    }
}
