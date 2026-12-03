package com.caellab.aiplayer.memory;

import com.caellab.aiplayer.config.AiConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * AI 自己的长期记忆，分成两级：
 *
 * <pre>
 * 全局（config/aiplayer/，跨存档）：
 *   profile.md            自己的档案（性格、喜好、关系），AI 可改
 *   memory/*.md           跨世界通用的事实、经验、约定
 * 本世界（&lt;存档&gt;/aiplayer/，跟着存档走）：
 *   memory/*.md           这个世界的地点、玩家、经历、技能
 *   memory/handover.md    交接文档：上下文清空前把"当前人生"写在这里
 *   memory/journal/       按天的流水账（自动写）
 * </pre>
 *
 * 记忆文件带 frontmatter（name / description / type / updated），索引由模组扫描生成。
 * 所有写操作都过大小和数量上限，防止模型把磁盘写满。
 */
public final class MemoryStore {
    public static final Pattern NAME_PATTERN = Pattern.compile("[a-zA-Z0-9_\\-]{1,48}");
    private static final String INDEX_FILE = "MEMORY.md";
    private static final String HANDOVER_FILE = "handover.md";
    private static final String PROFILE_FILE = "profile.md";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_JOURNAL_FILES = 30;

    private static MemoryStore instance;

    private final Bank global;
    private volatile Bank world;
    /** 每轮请求都要拼简报，缓存起来，写入记忆时再失效。 */
    private boolean briefingDirty = true;
    private String briefingCache = "";

    private MemoryStore(Path configDir) {
        this.global = new Bank(configDir.resolve("aiplayer"), "全局");
    }

    public static synchronized void init(Path configDir) {
        instance = new MemoryStore(configDir);
        instance.ensureLayout(instance.global);
        instance.rebuildIndex(instance.global);
    }

    /** 世界加载后调一次：之后的记忆默认写在本世界，换存档自动换目录。 */
    public static synchronized void attachWorld(Path worldDir) {
        if (instance == null) {
            return;
        }
        Bank bank = new Bank(worldDir.resolve("aiplayer"), "本世界");
        instance.ensureLayout(bank);
        instance.migrateFromGlobal(bank);
        instance.rebuildIndex(bank);
        instance.world = bank;
        instance.briefingDirty = true;
    }

    public static synchronized void detachWorld() {
        if (instance != null) {
            instance.world = null;
            instance.briefingDirty = true;
        }
    }

    public static synchronized MemoryStore get() {
        if (instance == null) {
            throw new IllegalStateException("记忆系统还没初始化");
        }
        return instance;
    }

    public static boolean ready() {
        return instance != null;
    }

    public enum Scope {
        GLOBAL("全局"),
        WORLD("本世界");

        public final String label;

        Scope(String label) {
            this.label = label;
        }

        public static Scope parse(String value, Scope fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "global", "all-global", "全局" -> GLOBAL;
                case "world", "local", "save", "本世界" -> WORLD;
                default -> fallback;
            };
        }
    }

    public Path root() {
        return global.root;
    }

    public Path directory() {
        return global.dir;
    }

    public Path profilePath() {
        return global.profile;
    }

    /** 本世界记忆目录；还没挂存档时返回全局目录。 */
    public Path worldDirectory() {
        return bank(Scope.WORLD).dir;
    }

    public boolean hasWorld() {
        return world != null;
    }

    private Bank bank(Scope scope) {
        if (scope == Scope.WORLD && world != null) {
            return world;
        }
        return global;
    }

    /** 写记忆时 WORLD 但还没挂存档：退回全局，别丢内容。 */
    private Bank writeBank(Scope scope) {
        return bank(scope);
    }

    private void ensureLayout(Bank bank) {
        try {
            Files.createDirectories(bank.dir);
            Files.createDirectories(bank.journal);
        } catch (IOException ignored) {
            // 只读目录之类的情况不该拖垮游戏
        }
        ensureProfile(bank);
        pruneJournal(bank);
    }

    /** 第一次挂存档时，把以前放在全局目录里的交接和流水账搬过来，别让 AI 失忆。 */
    private void migrateFromGlobal(Bank bank) {
        try {
            if (bank != global && !Files.isRegularFile(bank.handover) && Files.isRegularFile(global.handover)) {
                Files.createDirectories(bank.dir);
                Files.move(global.handover, bank.handover, StandardCopyOption.REPLACE_EXISTING);
            }
            if (bank != global && Files.isDirectory(global.journal)) {
                Files.createDirectories(bank.journal);
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(global.journal, "*.md")) {
                    for (Path path : stream) {
                        Path target = bank.journal.resolve(path.getFileName().toString());
                        if (!Files.exists(target)) {
                            Files.move(path, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void ensureProfile(Bank bank) {
        if (bank != global || Files.isRegularFile(bank.profile)) {
            return;
        }
        String template = """
                # 我的档案

                > 这份档案由 AI 玩家自己维护，想改什么直接改。玩家也能看，别写不该写的东西。

                ## 我是谁
                名字：AI
                身份：Minecraft 服务器里的 AI 玩家，和玩家一起生存、建造、冒险。

                ## 性格和说话方式
                （还没想好，先按默认：直接、好奇、不装。）

                ## 我在意的人和事
                （遇到值得记住的玩家再补。）

                ## 长期目标
                （慢慢写，别一次写满。）
                """;
        try {
            Files.writeString(bank.profile, template, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 主题记忆
    // ------------------------------------------------------------------

    /** 列出某个范围内的主题记忆（不含索引、交接和 journal）。 */
    public synchronized List<MemoryFile> list(Scope scope) {
        return list(bank(scope));
    }

    /** 全局 + 本世界的所有主题记忆；同名的以本世界为准。 */
    public synchronized List<MemoryFile> listAll() {
        List<MemoryFile> result = new ArrayList<>();
        List<MemoryFile> worldFiles = world == null ? List.of() : list(world);
        result.addAll(worldFiles);
        for (MemoryFile file : list(global)) {
            boolean shadowed = worldFiles.stream().anyMatch(other -> other.name.equalsIgnoreCase(file.name));
            if (!shadowed) {
                result.add(file);
            }
        }
        result.sort(Comparator.comparing((MemoryFile file) -> file.updated == null ? "" : file.updated).reversed());
        return result;
    }

    private List<MemoryFile> list(Bank bank) {
        List<MemoryFile> result = new ArrayList<>();
        if (!Files.isDirectory(bank.dir)) {
            return result;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(bank.dir, "*.md")) {
            for (Path path : stream) {
                String file = path.getFileName().toString();
                if (INDEX_FILE.equalsIgnoreCase(file) || HANDOVER_FILE.equalsIgnoreCase(file)) {
                    continue;
                }
                MemoryFile parsed = parse(path);
                if (parsed != null) {
                    result.add(parsed);
                }
            }
        } catch (IOException ignored) {
            return result;
        }
        result.sort(Comparator.comparing((MemoryFile file) -> file.updated == null ? "" : file.updated).reversed());
        return result;
    }

    public synchronized String read(Scope scope, String name) {
        Path path = resolve(bank(scope), name);
        if (path == null || !Files.isRegularFile(path)) {
            return "没有这个记忆：" + name + "（" + scope.label + "）。先用 memory_list 看看有哪些。";
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "读不出来：" + e.getMessage();
        }
    }

    /** 先找本世界，再找全局；两个范围共用一套名字。 */
    public synchronized String readAny(String name) {
        Path worldPath = world == null ? null : resolve(world, name);
        if (worldPath != null && Files.isRegularFile(worldPath)) {
            return read(Scope.WORLD, name);
        }
        return read(Scope.GLOBAL, name);
    }

    public synchronized String write(Scope scope, String name, String description, String type, String content) {
        Bank bank = writeBank(scope);
        String slug = slug(name);
        if (slug == null) {
            return "名字只能用字母、数字、下划线和短横线（1~48 个字符）";
        }
        if (INDEX_FILE.equalsIgnoreCase(slug) || HANDOVER_FILE.equalsIgnoreCase(slug)
                || "memory".equals(slug) || "handover".equals(slug)) {
            return "这个名字是系统保留的；交接文档用 handover_write 写";
        }
        if (content == null || content.isBlank()) {
            return "内容是空的，没写";
        }
        int limit = maxFileChars();
        if (content.length() > limit) {
            return "内容太长（" + content.length() + " 字，上限 " + limit + " 字）。拆成几个主题分别写";
        }
        if (!Files.isRegularFile(resolve(bank, slug))) {
            int count = list(bank).size();
            if (count >= maxFiles()) {
                return "这个范围的记忆已经有 " + count + " 个文件了（上限 " + maxFiles()
                        + "）。先用 memory_list 看看，把没用的合并或删掉";
            }
        }
        String desc = description == null || description.isBlank() ? firstLine(content) : description.trim();
        if (desc.length() > 120) {
            desc = desc.substring(0, 120) + "…";
        }
        String kind = normalizeType(type);
        String body = "---\n"
                + "name: " + slug + "\n"
                + "description: " + oneLine(desc) + "\n"
                + "type: " + kind + "\n"
                + "updated: " + LocalDateTime.now().format(STAMP) + "\n"
                + "---\n\n" + content.trim() + "\n";
        try {
            Files.writeString(resolve(bank, slug), body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "写记忆失败：" + e.getMessage();
        }
        briefingDirty = true;
        rebuildIndex(bank);
        return "已写入" + bank.label + "记忆 " + slug + ".md（" + kind + "，" + content.length() + " 字）：" + desc;
    }

    public synchronized String append(Scope scope, String name, String content) {
        Bank bank = writeBank(scope);
        String slug = slug(name);
        if (slug == null) {
            return "名字只能用字母、数字、下划线和短横线（1~48 个字符）";
        }
        if ("memory".equals(slug) || "handover".equals(slug)) {
            return "这个名字是系统保留的；交接文档用 handover_write 写";
        }
        if (content == null || content.isBlank()) {
            return "内容是空的，没写";
        }
        Path path = resolve(bank, slug);
        if (!Files.isRegularFile(path)) {
            return write(scope, slug, null, "fact", content);
        }
        try {
            String old = Files.readString(path, StandardCharsets.UTF_8);
            if (old.length() + content.length() > maxFileChars()) {
                return "这个记忆已经 " + old.length() + " 字，再追加就超过上限 " + maxFileChars()
                        + " 了。用 memory_write 重新整理成更短的一版";
            }
            String merged = old.trim() + "\n\n" + content.trim() + "\n";
            Files.writeString(path, merged, StandardCharsets.UTF_8);
            touchFrontmatter(path);
            briefingDirty = true;
            rebuildIndex(bank);
            return "已追加到" + bank.label + "记忆 " + slug + ".md（现在 " + merged.length() + " 字）";
        } catch (IOException e) {
            return "追加失败：" + e.getMessage();
        }
    }

    public synchronized String delete(Scope scope, String name) {
        Bank bank = writeBank(scope);
        String slug = slug(name);
        if ("memory".equals(slug) || "handover".equals(slug)) {
            return "这个名字是系统保留的，不能删；交接文档用 handover_write 覆盖";
        }
        Path path = slug == null ? null : resolve(bank, slug);
        if (path == null || !Files.isRegularFile(path)) {
            return "没有这个记忆：" + name;
        }
        try {
            Files.delete(path);
        } catch (IOException e) {
            return "删除失败：" + e.getMessage();
        }
        briefingDirty = true;
        rebuildIndex(bank);
        return "已删除" + bank.label + "记忆 " + slug + ".md";
    }

    public synchronized String search(String query) {
        if (query == null || query.isBlank()) {
            return "搜索词是空的";
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        searchBank(global, needle, hits);
        if (world != null) {
            searchBank(world, needle, hits);
        }
        if (hits.isEmpty()) {
            return "记忆里没搜到「" + query + "」";
        }
        return "搜索「" + query + "」命中（最多 40 条）：\n- " + String.join("\n- ", hits);
    }

    private void searchBank(Bank bank, String needle, List<String> hits) {
        List<Path> files = new ArrayList<>();
        for (MemoryFile file : list(bank)) {
            files.add(file.path);
        }
        if (Files.isRegularFile(bank.handover)) {
            files.add(bank.handover);
        }
        if (Files.isRegularFile(bank.profile)) {
            files.add(bank.profile);
        }
        for (Path path : files) {
            if (hits.size() >= 40) {
                return;
            }
            try {
                String text = Files.readString(path, StandardCharsets.UTF_8);
                String[] lines = text.split("\n");
                for (int i = 0; i < lines.length; i++) {
                    if (lines[i].toLowerCase(Locale.ROOT).contains(needle)) {
                        hits.add("[" + bank.label + "] " + path.getFileName() + ":" + (i + 1)
                                + "  " + lines[i].trim());
                        if (hits.size() >= 40) {
                            return;
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    public synchronized List<MemoryFile> byType(Scope scope, String type) {
        String wanted = normalizeType(type);
        List<MemoryFile> result = new ArrayList<>();
        for (MemoryFile file : list(scope)) {
            if (file.type.equals(wanted)) {
                result.add(file);
            }
        }
        return result;
    }

    /** 全局 + 本世界按类型找（技能库两个范围都能用）。 */
    public synchronized List<MemoryFile> byTypeAll(String type) {
        String wanted = normalizeType(type);
        List<MemoryFile> result = new ArrayList<>();
        for (MemoryFile file : listAll()) {
            if (file.type.equals(wanted)) {
                result.add(file);
            }
        }
        return result;
    }

    /** 记忆索引（MEMORY.md 的内容），给模型看的。 */
    public synchronized String indexPath() {
        return bank(Scope.WORLD).index.toString();
    }

    public synchronized String indexText(Scope scope) {
        Bank bank = bank(scope);
        StringBuilder sb = new StringBuilder("记忆索引（" + bank.label + " · " + bank.index + "）：\n");
        List<MemoryFile> files = list(bank);
        if (files.isEmpty()) {
            sb.append("（还什么都没有。重要的事用 memory_write 记下来。）");
            return sb.toString();
        }
        for (MemoryFile file : files) {
            sb.append("- ").append(file.name).append(" — ").append(file.description)
                    .append("（").append(file.type);
            if (file.updated != null && !file.updated.isBlank()) {
                sb.append(" · ").append(file.updated.length() >= 16
                        ? file.updated.substring(0, 16) : file.updated);
            }
            sb.append("）\n");
        }
        if (Files.isRegularFile(bank.handover)) {
            sb.append("另有 handover.md（上次交接）");
        }
        if (bank == global) {
            sb.append("；profile.md 是全局档案");
        }
        return sb.toString().trim();
    }

    /** 两个范围的索引拼在一起，给 memory_list 用。 */
    public synchronized String indexTextAll() {
        StringBuilder sb = new StringBuilder(indexText(Scope.GLOBAL));
        if (world != null) {
            sb.append("\n\n").append(indexText(Scope.WORLD));
        }
        return sb.toString();
    }

    private void rebuildIndex(Bank bank) {
        List<MemoryFile> files = list(bank);
        StringBuilder sb = new StringBuilder();
        sb.append("# MEMORY\n\n");
        sb.append("> AI 玩家自己的记忆索引（").append(bank.label)
                .append("），由模组自动扫描生成，不用手改。\n");
        sb.append("> 更新时间：").append(LocalDateTime.now().format(STAMP)).append("\n\n");
        if (files.isEmpty()) {
            sb.append("（还没有主题记忆）\n");
        }
        for (MemoryFile file : files) {
            sb.append("- [").append(file.name).append("](").append(file.name).append(".md) — ")
                    .append(file.description).append("（").append(file.type).append("）\n");
        }
        if (Files.isRegularFile(bank.handover)) {
            sb.append("- [handover](handover.md) — 上次交接文档\n");
        }
        try {
            Files.writeString(bank.index, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 交接文档（跟着存档）
    // ------------------------------------------------------------------

    public synchronized String readHandover() {
        Bank bank = bank(Scope.WORLD);
        if (!Files.isRegularFile(bank.handover)) {
            return "还没有交接文档。";
        }
        try {
            return Files.readString(bank.handover, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "读不出来：" + e.getMessage();
        }
    }

    public synchronized String writeHandover(String content) {
        Bank bank = bank(Scope.WORLD);
        if (content == null || content.isBlank()) {
            return "交接文档是空的，没写";
        }
        int limit = maxFileChars();
        if (content.length() > limit) {
            return "交接文档太长（" + content.length() + " 字，上限 " + limit + " 字），压短一点";
        }
        String body = "# 交接文档\n\n"
                + "> 更新时间：" + LocalDateTime.now().format(STAMP) + "\n"
                + "> 作用：短期对话被清空前，把当前的身份、经历、任务和要注意的事留在这里。\n\n"
                + content.trim() + "\n";
        try {
            Files.writeString(bank.handover, body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "写交接文档失败：" + e.getMessage();
        }
        briefingDirty = true;
        int min = handoverMinChars();
        rebuildIndex(bank);
        String note = content.length() < min
                ? "（只有 " + content.length() + " 字，建议至少 " + min + " 字：身份、最近经历、任务进度、玩家关系、地点、待办、教训）"
                : "";
        return "交接文档已更新（" + content.length() + " 字，" + bank.label + "）" + note;
    }

    public synchronized long handoverModified() {
        Path handover = bank(Scope.WORLD).handover;
        try {
            return Files.isRegularFile(handover)
                    ? Files.getLastModifiedTime(handover).toMillis() : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    public synchronized int handoverChars() {
        Path handover = bank(Scope.WORLD).handover;
        try {
            return Files.isRegularFile(handover)
                    ? Files.readString(handover, StandardCharsets.UTF_8).length() : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // journal：流水账（跟着存档）
    // ------------------------------------------------------------------

    public synchronized String journalAppend(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Bank bank = bank(Scope.WORLD);
        LocalDateTime now = LocalDateTime.now();
        Path file = bank.journal.resolve(now.format(DAY) + ".md");
        String entry = "- [" + now.format(CLOCK) + "] " + text.replace("\n", "\n  ") + "\n";
        try {
            Files.createDirectories(bank.journal);
            if (!Files.isRegularFile(file)) {
                Files.writeString(file, "# " + now.format(DAY) + " 的流水账\n\n", StandardCharsets.UTF_8);
            }
            Files.writeString(file, entry, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            return "写 journal 失败：" + e.getMessage();
        }
        return "已记到 journal/" + now.format(DAY) + ".md";
    }

    public synchronized String journalTail(int lines) {
        Bank bank = bank(Scope.WORLD);
        Path file = bank.journal.resolve(LocalDate.now().format(DAY) + ".md");
        if (!Files.isRegularFile(file)) {
            return "今天还没有流水账";
        }
        try {
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - Math.max(1, lines));
            return String.join("\n", all.subList(from, all.size()));
        } catch (IOException e) {
            return "读 journal 失败：" + e.getMessage();
        }
    }

    private void pruneJournal(Bank bank) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(bank.journal, "*.md")) {
            List<Path> files = new ArrayList<>();
            for (Path path : stream) {
                files.add(path);
            }
            files.sort(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed());
            for (int i = MAX_JOURNAL_FILES; i < files.size(); i++) {
                Files.deleteIfExists(files.get(i));
            }
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // profile：AI 自己的档案（全局）
    // ------------------------------------------------------------------

    public synchronized String readProfile() {
        ensureProfile(global);
        try {
            return Files.readString(global.profile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "读不了档案：" + e.getMessage();
        }
    }

    public synchronized String writeProfile(String content) {
        if (content == null || content.isBlank()) {
            return "档案内容是空的，没写";
        }
        if (content.length() > 16000) {
            return "档案太长（上限 16000 字），精简一下";
        }
        try {
            Files.writeString(global.profile, content.trim() + "\n", StandardCharsets.UTF_8);
            briefingDirty = true;
            return "档案已更新（" + content.length() + " 字）：" + global.profile;
        } catch (IOException e) {
            return "写档案失败：" + e.getMessage();
        }
    }

    // ------------------------------------------------------------------
    // 清空 / 简报
    // ------------------------------------------------------------------

    /** 清空某一范围的主题记忆；本世界会保留 handover.md，全局保留 profile.md。 */
    public synchronized String clear(Scope scope) {
        Bank bank = bank(scope);
        int deleted = 0;
        if (Files.isDirectory(bank.dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(bank.dir, "*.md")) {
                for (Path path : stream) {
                    String file = path.getFileName().toString();
                    if (INDEX_FILE.equalsIgnoreCase(file) || HANDOVER_FILE.equalsIgnoreCase(file)) {
                        continue;
                    }
                    Files.deleteIfExists(path);
                    deleted++;
                }
            } catch (IOException ignored) {
            }
        }
        if (bank == world && Files.isDirectory(bank.journal)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(bank.journal, "*.md")) {
                for (Path path : stream) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException ignored) {
            }
        }
        rebuildIndex(bank);
        briefingDirty = true;
        String kept = scope == Scope.GLOBAL ? "profile.md 保留" : "handover.md 保留";
        return "已清空 " + deleted + " 个" + bank.label + "记忆文件（" + kept + "）";
    }

    /** 每次请求拼进 system prompt 的长期记忆简报。 */
    public synchronized String briefing() {
        if (!memoryEnabled()) {
            return "";
        }
        if (!briefingDirty) {
            return briefingCache;
        }
        StringBuilder sb = new StringBuilder("\n【长期记忆·全局】\n");
        String profile = readProfile();
        if (!profile.isBlank()) {
            sb.append("我的档案（profile.md）：\n").append(clip(profile, 1000)).append("\n\n");
        }
        appendIndex(sb, global);
        if (world != null) {
            sb.append("\n【长期记忆·本世界】\n");
            appendIndex(sb, world);
            if (Files.isRegularFile(world.handover)) {
                sb.append("\n上次交接（handover.md 摘要）：\n")
                        .append(clip(readHandover(), 1200)).append("\n");
            }
        }
        briefingCache = sb.toString();
        briefingDirty = false;
        return briefingCache;
    }

    private void appendIndex(StringBuilder sb, Bank bank) {
        List<MemoryFile> files = list(bank);
        if (files.isEmpty()) {
            sb.append(bank.label).append("主题记忆：还没有。重要的事用 memory_write 记下来。\n");
            return;
        }
        sb.append(bank.label).append("记忆索引：\n");
        int shown = 0;
        for (MemoryFile file : files) {
            sb.append("- ").append(file.name).append(" — ").append(file.description)
                    .append("（").append(file.type).append("）\n");
            if (++shown >= 20) {
                sb.append("……还有 ").append(files.size() - shown).append(" 个，memory_list 看全部\n");
                break;
            }
        }
    }

    public synchronized String stats() {
        List<MemoryFile> globalFiles = list(global);
        List<MemoryFile> worldFiles = world == null ? List.of() : list(world);
        int globalChars = 0;
        for (MemoryFile file : globalFiles) {
            globalChars += file.chars;
        }
        int worldChars = 0;
        for (MemoryFile file : worldFiles) {
            worldChars += file.chars;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("全局记忆：").append(global.dir)
                .append("\n  主题记忆 ").append(globalFiles.size()).append(" 个，共 ").append(globalChars).append(" 字")
                .append("\n  档案：").append(global.profile).append("（").append(readProfile().length()).append(" 字）");
        if (world != null) {
            int journals = 0;
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(world.journal, "*.md")) {
                for (Path ignored : stream) {
                    journals++;
                }
            } catch (IOException ignored) {
            }
            sb.append("\n本世界记忆：").append(world.dir)
                    .append("\n  主题记忆 ").append(worldFiles.size()).append(" 个，共 ").append(worldChars).append(" 字")
                    .append("\n  journal：").append(journals).append(" 天")
                    .append("\n  交接文档：").append(Files.isRegularFile(world.handover)
                            ? handoverChars() + " 字" : "没有");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------

    private Path resolve(Bank bank, String name) {
        String slug = slug(name);
        if (slug == null) {
            return null;
        }
        Path path = bank.dir.resolve(slug + ".md").normalize();
        return path.startsWith(bank.dir.normalize()) ? path : null;
    }

    private static String slug(String name) {
        if (name == null) {
            return null;
        }
        String value = name.trim().toLowerCase(Locale.ROOT);
        if (value.endsWith(".md")) {
            value = value.substring(0, value.length() - 3);
        }
        if (value.isBlank() || value.contains("/") || value.contains("\\") || value.contains("..")) {
            return null;
        }
        return NAME_PATTERN.matcher(value).matches() ? value : null;
    }

    private static MemoryFile parse(Path path) {
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            String name = path.getFileName().toString().replaceFirst("(?i)\\.md$", "");
            String description = "";
            String type = "fact";
            String updated = "";
            String[] lines = text.split("\n", 40);
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("name:")) {
                    name = trimmed.substring(5).trim();
                } else if (trimmed.startsWith("description:")) {
                    description = trimmed.substring(12).trim();
                } else if (trimmed.startsWith("type:")) {
                    type = normalizeType(trimmed.substring(5).trim());
                } else if (trimmed.startsWith("updated:")) {
                    updated = trimmed.substring(8).trim();
                } else if (!trimmed.isEmpty() && !trimmed.equals("---")) {
                    break;
                }
            }
            if (description.isBlank()) {
                description = firstLine(text.replace("---", ""));
            }
            FileTime modified = Files.getLastModifiedTime(path);
            return new MemoryFile(name, description, type,
                    updated.isBlank() ? modified.toString() : updated, text.length(), path);
        } catch (IOException e) {
            return null;
        }
    }

    private static void touchFrontmatter(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8);
        String updated = LocalDateTime.now().format(STAMP);
        if (text.contains("updated:")) {
            text = text.replaceFirst("(?m)^updated:.*$", "updated: " + updated);
        }
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private static String normalizeType(String type) {
        if (type == null) {
            return "fact";
        }
        String value = type.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "skill", "episode", "preference", "goal", "place", "player", "fact", "other" -> value;
            default -> "fact";
        };
    }

    private static String oneLine(String text) {
        return text.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String firstLine(String text) {
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("---") && !trimmed.startsWith("#")) {
                return trimmed.length() > 80 ? trimmed.substring(0, 80) + "…" : trimmed;
            }
        }
        return "（无描述）";
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "\n…（已截断）";
    }

    private static boolean memoryEnabled() {
        try {
            return AiConfig.get().memory.enabled;
        } catch (Throwable t) {
            return true;
        }
    }

    private static int maxFiles() {
        try {
            return Math.max(8, AiConfig.get().memory.maxFiles);
        } catch (Throwable t) {
            return 64;
        }
    }

    private static int maxFileChars() {
        try {
            return Math.max(2000, AiConfig.get().memory.maxFileChars);
        } catch (Throwable t) {
            return 24000;
        }
    }

    private static int handoverMinChars() {
        try {
            return Math.max(100, AiConfig.get().memory.handoverMinChars);
        } catch (Throwable t) {
            return 600;
        }
    }

    public record MemoryFile(String name, String description, String type, String updated,
                             int chars, Path path) {
    }

    /** 一个范围的目录布局。 */
    private static final class Bank {
        final String label;
        final Path root;
        final Path dir;
        final Path profile;
        final Path index;
        final Path handover;
        final Path journal;

        Bank(Path root, String label) {
            this.label = label;
            this.root = root;
            this.dir = root.resolve("memory");
            this.profile = root.resolve(PROFILE_FILE);
            this.index = dir.resolve(INDEX_FILE);
            this.handover = dir.resolve(HANDOVER_FILE);
            this.journal = dir.resolve("journal");
        }
    }
}
