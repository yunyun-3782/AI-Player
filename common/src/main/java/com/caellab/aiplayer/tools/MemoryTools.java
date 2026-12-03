package com.caellab.aiplayer.tools;

import com.caellab.aiplayer.memory.MemoryStore;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * 记忆相关的工具。和游戏版本无关，1.20.1 / 26.3 共用一份。
 * 记忆分两级：全局（config/aiplayer/，跨存档）和本世界（&lt;存档&gt;/aiplayer/）。
 * 默认写本世界——地点、玩家、经历大多只在这个存档里成立。
 */
public final class MemoryTools {
    private static final String SCOPE_HELP = "写入范围：world = 本世界（默认，地点/玩家/经历/本世界任务），"
            + "global = 全局（性格、通用经验、跨存档的约定）";

    private MemoryTools() {
    }

    public static void register(ToolRegistry registry) {
        if (!MemoryStore.ready()) {
            return;
        }
        registry.register(tool("memory_list",
                "列出自己的所有长期记忆，分「全局」和「本世界」两段（文件名、描述、类型、更新时间）。找以前记过什么先看它。", true,
                schema(new JsonObject()),
                args -> done(store().indexTextAll() + "\n\n" + store().stats())));

        registry.register(tool("memory_read",
                "读一个记忆文件的全文。name 填 memory_list 里的名字（不用带 .md）。先找本世界，再找全局。", true,
                schema(props(
                        prop("name", "记忆名字，例如 base_location"),
                        prop("scope", "可选：world（本世界）/ global（全局）；不填就两个范围都找"))),
                args -> {
                    String scope = str(args, "scope", "");
                    if (scope.isBlank()) {
                        return done(store().readAny(str(args, "name", "")));
                    }
                    return done(store().read(MemoryStore.Scope.parse(scope, MemoryStore.Scope.WORLD),
                            str(args, "name", "")));
                }));

        registry.register(tool("memory_write",
                "写/覆盖一个记忆文件。一个主题一个文件，别把所有事堆在一起；重要的事实、约定、地点、人物关系、经验教训都适合写。"
                        + "写到本世界还是全局见 scope 参数。"
                        + "type 可选：fact（事实）/ episode（经历）/ preference（偏好）/ goal（目标）/ place（地点）/ player（玩家）/ other。",
                false,
                schema(props(
                        prop("name", "文件名，字母数字下划线短横线，例如 base_location"),
                        prop("description", "一句话描述，会进索引；不填就取正文第一行"),
                        prop("type", "类型：fact / episode / preference / goal / place / player / other"),
                        prop("scope", SCOPE_HELP),
                        prop("content", "正文，Markdown")), "name", "content"),
                args -> done(store().write(scope(args), str(args, "name", ""), str(args, "description", ""),
                        str(args, "type", "fact"), str(args, "content", "")))));

        registry.register(tool("memory_append",
                "往已有记忆文件末尾追加一段；文件不存在会新建。适合记流水账式的补充。", false,
                schema(props(
                        prop("name", "记忆名字"),
                        prop("scope", SCOPE_HELP),
                        prop("content", "要追加的内容")), "name", "content"),
                args -> done(store().append(scope(args), str(args, "name", ""), str(args, "content", "")))));

        registry.register(tool("memory_search",
                "在所有记忆（全局 + 本世界）、交接文档和档案里搜关键词，返回命中的文件名和行。", true,
                schema(props(prop("query", "关键词")), "query"),
                args -> done(store().search(str(args, "query", "")))));

        registry.register(tool("memory_delete",
                "删掉一个记忆文件。确定没用了再删；拿不准就先 memory_read 看一眼。默认删本世界的。", false,
                schema(props(
                        prop("name", "记忆名字"),
                        prop("scope", SCOPE_HELP)), "name"),
                args -> done(store().delete(scope(args), str(args, "name", "")))));

        registry.register(tool("journal_note",
                "往今天的流水账里记一笔（时间、地点、发生了什么）。不用整理格式，简短就行。流水账跟着存档走。", false,
                schema(props(prop("text", "要记的内容")), "text"),
                args -> done(store().journalAppend(str(args, "text", "")))));

        registry.register(tool("journal_read",
                "读今天流水账的最后几行。想回忆「今天都干了什么」时用。", true,
                schema(props(prop("lines", "整数，读最后多少行，默认 40，最大 200"))),
                args -> done(store().journalTail(intArg(args, "lines", 40)))));

        registry.register(tool("handover_write",
                "写交接文档（覆盖本世界的 handover.md）。上下文被清空、换班、长时间下线之前用它留下「当前人生」："
                        + "我是谁、最近发生了什么、任务做到哪、和玩家的关系、重要地点、待办、踩过的坑。"
                        + "写几百到几千字，越具体越好，别写空话。", false,
                schema(props(prop("content", "交接正文，几百到几千字")), "content"),
                args -> done(store().writeHandover(str(args, "content", "")))));

        registry.register(tool("handover_read",
                "读上次写的交接文档。刚被清空记忆、刚进服务器、或者想回顾时先读它。", true,
                schema(new JsonObject()),
                args -> done(store().readHandover())));

        registry.register(tool("profile_read",
                "读自己的档案 profile.md（全局）：性格、喜好、和玩家的关系、长期目标。", true,
                schema(new JsonObject()),
                args -> done(store().readProfile())));

        registry.register(tool("profile_write",
                "重写自己的档案 profile.md（整篇覆盖，全局生效）。写你对自己的认识、说话风格、喜欢/讨厌的事、"
                        + "和每个玩家的关系、长期目标。不要每次聊天都改，有真实变化再更新。", false,
                schema(props(prop("content", "档案全文，Markdown")), "content"),
                args -> done(store().writeProfile(str(args, "content", "")))));

        registry.register(tool("skill_save",
                "把一个跑成功的 run_plan 脚本存成技能（类型 skill 的记忆，默认存在本世界），以后同类任务直接 skill_run 复用。"
                        + "description 写清楚「什么情况下用」，脚本就是 run_plan 的正文。", false,
                schema(props(
                        prop("name", "技能名，例如 chop_tree"),
                        prop("description", "一句话说明用途和适用场景"),
                        prop("scope", SCOPE_HELP),
                        prop("script", "run_plan 脚本正文")), "name", "script"),
                args -> {
                    String script = str(args, "script", "");
                    if (script == null || script.isBlank()) {
                        return done("脚本是空的");
                    }
                    String body = "## 用途\n" + str(args, "description", "") + "\n\n## 脚本\n```\n"
                            + script.trim() + "\n```\n";
                    return done(store().write(scope(args), str(args, "name", ""), str(args, "description", ""),
                            "skill", body));
                }));

        registry.register(tool("skill_list",
                "列出存过的技能（全局 + 本世界，可以 skill_run 复用的 run_plan 脚本）。", true,
                schema(new JsonObject()),
                args -> {
                    var skills = store().byTypeAll("skill");
                    if (skills.isEmpty()) {
                        return done("还没有存过技能。跑成功一个多步任务后可以用 skill_save 存下来。");
                    }
                    StringBuilder sb = new StringBuilder("已保存的技能：");
                    for (MemoryStore.MemoryFile skill : skills) {
                        sb.append("\n- ").append(skill.name()).append(" — ").append(skill.description())
                                .append("（").append(skill.chars()).append(" 字）");
                    }
                    return done(sb.toString());
                }));
    }

    private static MemoryStore.Scope scope(JsonObject args) {
        return MemoryStore.Scope.parse(str(args, "scope", ""), MemoryStore.Scope.WORLD);
    }

    private static MemoryStore store() {
        return MemoryStore.get();
    }

    private static Tool tool(String name, String description, boolean readOnly, JsonObject parameters,
                             Function<JsonObject, CompletableFuture<String>> handler) {
        ToolSpec spec = new ToolSpec(name, description, parameters, readOnly);
        return new Tool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public CompletableFuture<String> call(JsonObject args) {
                try {
                    return handler.apply(args);
                } catch (Throwable t) {
                    String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    return CompletableFuture.failedFuture(new IllegalStateException(message));
                }
            }
        };
    }

    private static CompletableFuture<String> done(String value) {
        return CompletableFuture.completedFuture(value);
    }

    private static JsonObject schema(JsonObject properties, String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        JsonArray requiredArray = new JsonArray();
        for (String key : required) {
            if (properties.has(key)) {
                requiredArray.add(key);
            }
        }
        schema.add("required", requiredArray);
        return schema;
    }

    private static JsonObject props(JsonObject... entries) {
        JsonObject properties = new JsonObject();
        for (JsonObject entry : entries) {
            properties.add(entry.get("_name").getAsString(), entry.get("_schema"));
        }
        return properties;
    }

    private static JsonObject prop(String name, String description) {
        JsonObject value = new JsonObject();
        value.addProperty("type", "lines".equals(name) ? "integer" : "string");
        value.addProperty("description", description);
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("_name", name);
        wrapper.add("_schema", value);
        return wrapper;
    }

    private static String str(JsonObject args, String key, String fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return fallback;
        }
        return args.get(key).getAsString();
    }

    private static int intArg(JsonObject args, String key, int fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return fallback;
        }
        return args.get(key).getAsInt();
    }
}
