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
    public int maxToolRounds = 16;
    /**
     * 思考模式（DeepSeek 系）：auto = 第一轮先想、后面执行不想、聊天不想；on = 每轮都想；off = 全关。
     * 关掉能明显变快，代价是复杂情况容易犯傻。
     */
    public String thinking = "auto";
    /** 思考强度：high / max。 */
    public String reasoningEffort = "high";
    public String botName = "AI";
    /** 自定义系统提示词。空 = 用内置模板；支持 {bot} 和 {state} 占位符。 */
    public String systemPrompt = "";
    /** 当前模型是否支持图片输入。纯文本模型（如 deepseek-v4-pro）请关掉，否则截图会报错。 */
    public boolean vision = true;
    public boolean autoRespond = true;
    /** 开服就自动生成一个 AI 玩家。 */
    public boolean autoSpawn = true;
    /** 假玩家是否无敌。默认关：能被打死、会掉血、摔落也有伤害，才像一起玩的人。 */
    public boolean invulnerable = false;
    /** 自主行动：没人说话时也自己看看世界、做点安全的小事。 */
    public boolean autonomy = true;
    public int autonomyIntervalSeconds = 20;
    /** 周围感知：怪靠近、玩家挨打/走动时主动告诉 AI，不用玩家自己报坐标。 */
    public boolean perception = true;
    /** 任务连续执行：多步任务没做完时自动接着做，不用玩家催。 */
    public boolean taskLoop = true;
    public Bridge bridge = new Bridge();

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
        if (bridge == null) bridge = new Bridge();
        if (bridge.host == null || bridge.host.isBlank()) bridge.host = "127.0.0.1";
        if (bridge.port < 1 || bridge.port > 65535) bridge.port = 8765;
        if (botName == null || botName.isBlank()) botName = "AI";
        if (botName.length() > 16) botName = botName.substring(0, 16);
        if (systemPrompt == null) systemPrompt = "";
        if (thinking == null || thinking.isBlank()) thinking = "auto";
        thinking = thinking.trim().toLowerCase(java.util.Locale.ROOT);
        if (!thinking.equals("auto") && !thinking.equals("on") && !thinking.equals("off")) {
            thinking = "auto";
        }
        if (reasoningEffort == null || reasoningEffort.isBlank()) reasoningEffort = "high";
        reasoningEffort = reasoningEffort.trim().toLowerCase(java.util.Locale.ROOT);
        if (!reasoningEffort.equals("high") && !reasoningEffort.equals("max")) {
            reasoningEffort = "high";
        }
        if (maxTokens < 256) maxTokens = 4096;
        if (maxToolRounds < 1) maxToolRounds = 16;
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
