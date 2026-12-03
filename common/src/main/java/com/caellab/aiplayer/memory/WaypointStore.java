package com.caellab.aiplayer.memory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 路点：AI 自己记的"家、矿洞、箱子、玩家基地"这类地点。
 * 坐标只在对应的存档里有意义，所以默认存在 &lt;存档&gt;/aiplayer/waypoints.json；
 * 老版本放在 config/aiplayer/waypoints.json，第一次挂存档时会自动搬过去。
 */
public final class WaypointStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type TYPE = new TypeToken<List<Waypoint>>() {
    }.getType();
    private static WaypointStore instance;

    private final Path legacyFile;
    private Path file;
    private final List<Waypoint> waypoints = new ArrayList<>();

    private WaypointStore(Path configDir) {
        this.legacyFile = configDir.resolve("aiplayer").resolve("waypoints.json");
        this.file = legacyFile;
        load();
    }

    public static synchronized void init(Path configDir) {
        instance = new WaypointStore(configDir);
    }

    /** 世界加载后调一次：路点换成这个存档自己的。 */
    public static synchronized void attachWorld(Path worldDir) {
        if (instance != null) {
            instance.useWorld(worldDir.resolve("aiplayer").resolve("waypoints.json"));
        }
    }

    public static synchronized void detachWorld() {
        if (instance != null && !instance.file.equals(instance.legacyFile)) {
            instance.file = instance.legacyFile;
            instance.waypoints.clear();
            instance.load();
        }
    }

    private void useWorld(Path target) {
        if (target.equals(file)) {
            return;
        }
        try {
            if (!Files.isRegularFile(target) && Files.isRegularFile(legacyFile)) {
                // 第一次挂存档：把以前记在全局的那份搬进来，别让 AI 忘了家在哪
                Files.createDirectories(target.getParent());
                Files.move(legacyFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
        file = target;
        waypoints.clear();
        load();
    }

    public static synchronized WaypointStore get() {
        if (instance == null) {
            throw new IllegalStateException("路点还没初始化");
        }
        return instance;
    }

    public static boolean ready() {
        return instance != null;
    }

    public synchronized String save(String name, int x, int y, int z, String dimension, String note) {
        String key = key(name);
        if (key == null) {
            return "路点名字只能用字母、数字、下划线和短横线（1~32 个字符）";
        }
        waypoints.removeIf(point -> point.name.equalsIgnoreCase(key));
        waypoints.add(new Waypoint(key, x, y, z,
                dimension == null || dimension.isBlank() ? "minecraft:overworld" : dimension,
                note == null ? "" : note.trim()));
        saveFile();
        return "已记住路点 " + key + " @ (" + x + ", " + y + ", " + z + ")"
                + (note == null || note.isBlank() ? "" : "，" + note);
    }

    public synchronized Waypoint find(String name) {
        String key = key(name);
        if (key == null) {
            return null;
        }
        for (Waypoint point : waypoints) {
            if (point.name.equalsIgnoreCase(key)) {
                return point;
            }
        }
        return null;
    }

    public synchronized String remove(String name) {
        String key = key(name);
        if (key == null) {
            return "路点名字不合法";
        }
        boolean removed = waypoints.removeIf(point -> point.name.equalsIgnoreCase(key));
        if (!removed) {
            return "没有这个路点：" + name;
        }
        saveFile();
        return "已删除路点 " + key;
    }

    public synchronized String list() {
        if (waypoints.isEmpty()) {
            return "还没有记过路点。走到重要地点可以用 waypoint_save 记下来。";
        }
        List<Waypoint> sorted = new ArrayList<>(waypoints);
        sorted.sort(Comparator.comparing(point -> point.name));
        StringBuilder sb = new StringBuilder("已知路点：");
        for (Waypoint point : sorted) {
            sb.append("\n- ").append(point.name).append(" @ (").append(point.x).append(", ")
                    .append(point.y).append(", ").append(point.z).append(") · ")
                    .append(shortDimension(point.dimension));
            if (!point.note.isBlank()) {
                sb.append(" — ").append(point.note);
            }
        }
        return sb.toString();
    }

    public synchronized List<Waypoint> all() {
        return new ArrayList<>(waypoints);
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<Waypoint> loaded = GSON.fromJson(reader, TYPE);
            if (loaded != null) {
                waypoints.addAll(loaded);
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private void saveFile() {
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(waypoints, writer);
            }
        } catch (IOException ignored) {
        }
    }

    private static String key(String name) {
        if (name == null) {
            return null;
        }
        String value = name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        return value.matches("[a-z0-9_\\-]{1,32}") ? value : null;
    }

    private static String shortDimension(String dimension) {
        return dimension == null ? "" : dimension.replace("minecraft:", "");
    }

    public static final class Waypoint {
        public String name;
        public int x;
        public int y;
        public int z;
        public String dimension;
        public String note;

        Waypoint(String name, int x, int y, int z, String dimension, String note) {
            this.name = name;
            this.x = x;
            this.y = y;
            this.z = z;
            this.dimension = dimension;
            this.note = note;
        }
    }
}
