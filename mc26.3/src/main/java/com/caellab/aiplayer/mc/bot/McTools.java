package com.caellab.aiplayer.mc.bot;

import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.mc.AiPlayerMod;
import com.caellab.aiplayer.tools.Tool;
import com.caellab.aiplayer.tools.ToolRegistry;
import com.caellab.aiplayer.tools.ToolSpec;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * 版本相关的工具实现。名字/说明/参数 schema 都在这儿，外部桥和内置模型共用。
 */
public final class McTools {
    private static final long SCREENSHOT_COOLDOWN_MS = 30_000L;
    private static long lastScreenshotAt;

    private McTools() {
    }

    public static ToolRegistry create() {
        ToolRegistry registry = new ToolRegistry();

        registry.register(tool("get_status", "查看 AI 玩家当前的现实时间、游戏时间、坐标、朝向、维度、生命、饱食度、主手物品、附近玩家坐标和伤害记录。", true,
                schema(new JsonObject()), args -> done(statusText())));

        registry.register(tool("get_recent_damage", "查看最近受到的伤害：什么打掉的、掉了多少、攻击者现在在哪。血量掉了但状态里的记录不够细时用它。", true,
                schema(props(prop("seconds", "整数，往回看多少秒，默认 60，最大 600"))),
                args -> done(controller().damageLog().report(intArg(args, "seconds", 60)))));

        registry.register(tool("scan_blocks", "扫描周围半径内的方块并统计数量，用来找矿、看周围环境。统计包含墙后和地下的方块，不等于看得见；容器/工作台会单独标出看得见的那几个。", true,
                schema(props(
                        prop("radius", "整数，扫描半径，默认 8，最大 16"),
                        prop("block", "可选，只统计某一种方块，例如 minecraft:stone"))),
                args -> done(controller().scan(intArg(args, "radius", 8), strArg(args, "block", null)))));

        registry.register(tool("find_block", "寻找最近的指定方块并返回坐标。", true,
                schema(props(
                        prop("block", "方块 id，例如 minecraft:oak_log"),
                        prop("radius", "整数，搜索半径，默认 24，最大 32")), "block"),
                args -> done(controller().findBlock(strArg(args, "block", null), intArg(args, "radius", 24)))));

        registry.register(tool("move_to", "让 AI 玩家走到目标坐标。x/y/z 是脚站的方块坐标，y 一般是地面方块上方一格。", false,
                schema(props(
                        prop("x", "整数，目标 x"),
                        prop("y", "整数，目标脚部 y（地面方块上方一格）"),
                        prop("z", "整数，目标 z")), "x", "y", "z"),
                args -> controller().moveTo(intArg(args, "x"), intArg(args, "y"), intArg(args, "z"))));

        registry.register(tool("mine_block", "挖掉指定坐标的方块。够不着会自动走过去（4.5 格内且有视线才挖）；速度和掉落取决于主手工具，空手挖石头不掉东西。", false,
                schema(props(
                        prop("x", "整数，方块 x"),
                        prop("y", "整数，方块 y"),
                        prop("z", "整数，方块 z")), "x", "y", "z"),
                args -> controller().mine(new net.minecraft.core.BlockPos(
                        intArg(args, "x"), intArg(args, "y"), intArg(args, "z")))));

        registry.register(tool("collect_block", "连续挖同一种方块（砍树、挖矿脉就用它）。自己找、走过去、一格一格挖，最多 16 个，一次调用干完；比反复调 mine_block 快得多。", false,
                schema(props(
                        prop("block", "方块 id，例如 minecraft:oak_log"),
                        prop("count", "整数，挖几个，默认 8，最多 16"),
                        prop("radius", "整数，搜索半径，默认 12，最大 20")), "block"),
                args -> controller().collect(strArg(args, "block", null),
                        intArg(args, "count", 8), intArg(args, "radius", 12))));

        registry.register(tool("run_plan", "把一串动作写成脚本一次交出去，本地按顺序跑完，中途不用再等模型。一行一条指令："
                        + "go x y z / mine x y z / collect 方块 [数量] [半径] / place x y z [方块] / attack [实体] / "
                        + "look x y z / wait tick / say 文字 / eat / slot 0-8 / stop。"
                        + "最多 32 行，某一步失败就停下并告诉你卡在哪。多步任务（砍木头→走回→放好）用它，别一格一格调。", false,
                schema(props(prop("script", "多行脚本，一行一条指令")), "script"),
                args -> controller().runPlan(strArg(args, "script", ""))));

        registry.register(tool("place_block", "在指定坐标放一个方块，默认用主手物品，也可以指定背包里的方块 item。要贴着已有方块放，不能悬空。", false,
                schema(props(
                        prop("x", "整数，目标 x"),
                        prop("y", "整数，目标 y"),
                        prop("z", "整数，目标 z"),
                        prop("item", "可选，要放置的方块 id，例如 minecraft:stone")), "x", "y", "z"),
                args -> done(controller().place(intArg(args, "x"), intArg(args, "y"), intArg(args, "z"),
                        strArg(args, "item", null)))));

        registry.register(tool("attack_nearby", "攻击附近最近的活物，可以指定实体类型，例如 minecraft:cow。每 0.6 秒只能打一下，太快会被拒绝。", false,
                schema(props(
                        prop("type", "可选，实体 id，例如 minecraft:zombie"),
                        prop("radius", "整数，搜索半径，默认 4，最大 8"))),
                args -> done(controller().attack(strArg(args, "type", null), intArg(args, "radius", 4)))));

        registry.register(tool("get_inventory", "查看 AI 玩家背包里的物品。", true,
                schema(new JsonObject()), args -> done(controller().inventory())));

        registry.register(tool("scan_entities", "查看周围半径内的活物（玩家、动物、怪物）及其距离、生命、坐标。", true,
                schema(props(prop("radius", "整数，搜索半径，默认 16，最大 32"))),
                args -> done(controller().scanEntities(intArg(args, "radius", 16)))));

        registry.register(tool("stop", "立刻停止正在进行的移动或挖掘。", false,
                schema(new JsonObject()), args -> done(controller().stop())));

        registry.register(tool("drop_item", "从背包里丢出物品，不填 item 就丢主手。", false,
                schema(props(
                        prop("item", "可选，物品 id，例如 minecraft:cobblestone"),
                        prop("count", "整数，丢几个，默认整组"))),
                args -> done(controller().dropItem(strArg(args, "item", null), intArg(args, "count", 0)))));

        registry.register(tool("equip_item", "把背包里的护甲装备到对应槽位；不填 item 表示卸下该槽位。", false,
                schema(props(
                        prop("item", "可选，物品 id，例如 minecraft:iron_helmet"),
                        prop("slot", "槽位：head / chest / legs / feet / offhand")), "slot"),
                args -> done(controller().equip(strArg(args, "item", null), strArg(args, "slot", "")))));

        registry.register(tool("eat", "自动从背包找食物吃掉，恢复饱食度（要 1.6 秒吃完）。", false,
                schema(new JsonObject()), args -> controller().eat()));

        registry.register(tool("use_item", "使用主手物品（弓、药水、桶、打火石等），走原版使用逻辑。", false,
                schema(new JsonObject()), args -> done(controller().useItem())));

        registry.register(tool("set_task", "把要做完的目标记下来。需要好几步的事开工前先调它；没完成时本地会自动接着催你做，不用玩家一遍遍催。", false,
                schema(props(prop("goal", "一句话说清要做完什么，例如：砍 8 个木头带回玩家身边")), "goal"),
                args -> done(setTask(strArg(args, "goal", "")))));

        registry.register(tool("finish_task", "任务做完了或者确定做不下去时调它，清掉当前目标，避免一直自动续跑。", false,
                schema(props(prop("result", "可选，一句话说明结果或卡在哪"))),
                args -> done(finishTask(strArg(args, "result", "")))));

        registry.register(tool("idle", "让自己休眠一段时间，期间不做自主行动；玩家再说话会自动唤醒。有任务在身不要用。", false,
                schema(props(prop("minutes", "整数，休眠分钟数，默认 10，最大 120"))),
                args -> done(idle(intArg(args, "minutes", 10)))));

        registry.register(tool("select_slot", "切换快捷栏选中的格子（0-8）。", false,
                schema(props(prop("slot", "整数，快捷栏格子 0-8")), "slot"),
                args -> done(controller().selectSlot(intArg(args, "slot", 0)))));

        registry.register(tool("capture_screenshot", "截取当前游戏画面给自己看。需要至少一个装了本模组的真实玩家在线，且 config 里 vision=true、模型支持图片。截图很贵，30 秒内不要重复截。", true,
                schema(props(prop("max_width", "整数，图片最大宽度，默认 640"))),
                args -> captureScreenshot(intArg(args, "max_width", 640))));

        registry.register(tool("look_at", "让 AI 玩家转头看向某个坐标。", false,
                schema(props(
                        prop("x", "数字，目标 x"),
                        prop("y", "数字，目标 y"),
                        prop("z", "数字，目标 z")), "x", "y", "z"),
                args -> done(controller().lookAt(doubleArg(args, "x"), doubleArg(args, "y"), doubleArg(args, "z")))));

        registry.register(tool("send_chat", "以 AI 玩家的身份在聊天栏说一句话。", false,
                schema(props(prop("message", "要说的内容")), "message"),
                args -> done(controller().sendChat(strArg(args, "message", "")))));

        registry.register(tool("wait", "原地等待若干 tick（20 tick = 1 秒），等世界状态变化。", false,
                schema(props(prop("ticks", "整数，等待 tick 数，默认 20，最大 200"))),
                args -> controller().waitTicks(intArg(args, "ticks", 20))));

        return registry;
    }

    private static BotController controller() {
        BotController controller = AiPlayerMod.CONTROLLER;
        if (controller == null) {
            throw new IllegalStateException("AI 玩家还没生成，先用 /aiplayer spawn");
        }
        return controller;
    }

    private static String idle(int minutes) {
        String stopped = controller().stop();
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent != null && agent.hasTask()) {
            // 休眠就不该继续跑任务，不然睡了还在自动续跑
            agent.finishTask("转去休眠");
        }
        AiPlayerMod.rest(minutes);
        return "好，休眠 " + Math.max(1, Math.min(120, minutes)) + " 分钟（" + stopped + "）";
    }

    /** 任务记在 Agent 里，跟具体机器人实体无关，重生也不会丢。 */
    private static String setTask(String goal) {
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent == null) {
            return "AI 还没准备好";
        }
        if (goal == null || goal.isBlank()) {
            return "目标不能是空的";
        }
        agent.setTask(goal);
        return "已记下任务：" + goal + "（没完成会自动接着做，做完记得 finish_task）";
    }

    private static String finishTask(String result) {
        AiAgent agent = AiPlayerMod.AGENT;
        if (agent == null) {
            return "AI 还没准备好";
        }
        return agent.finishTask(result);
    }

    private static String statusText() {
        String status = controller().status();
        if (AiPlayerMod.isResting()) {
            status += "\n状态：休眠中（还剩 " + AiPlayerMod.restRemainingSeconds() + " 秒），玩家说话会唤醒";
        } else if (com.caellab.aiplayer.config.AiConfig.get().autonomy) {
            status += "\n状态：自主行动中";
        }
        return status;
    }

    private static CompletableFuture<String> captureScreenshot(int maxWidth) {
        if (!com.caellab.aiplayer.config.AiConfig.get().vision) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "当前配置 vision=false（模型不支持图片输入），不能截图；管理员可用 /aiplayer vision on 打开"));
        }
        long now = System.currentTimeMillis();
        long elapsed = now - lastScreenshotAt;
        if (elapsed < SCREENSHOT_COOLDOWN_MS) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "刚截过图，等 " + ((SCREENSHOT_COOLDOWN_MS - elapsed) / 1000 + 1) + " 秒再截；先根据已有信息判断"));
        }
        lastScreenshotAt = now;
        return com.caellab.aiplayer.mc.net.ScreenshotBridge.capture(maxWidth);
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
        value.addProperty("type", "string".equals(typeOf(name)) ? "string" : typeOf(name));
        value.addProperty("description", description);
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("_name", name);
        wrapper.add("_schema", value);
        return wrapper;
    }

    /** 名字里带 radius/ticks/x/y/z 的参数按数字处理，其余按字符串。 */
    private static String typeOf(String name) {
        return switch (name) {
            case "radius", "ticks", "count", "slot", "max_width", "minutes", "seconds" -> "integer";
            case "x", "y", "z" -> "number";
            default -> "string";
        };
    }

    private static int intArg(JsonObject args, String key) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            throw new IllegalArgumentException("缺少参数 " + key);
        }
        return args.get(key).getAsInt();
    }

    private static int intArg(JsonObject args, String key, int defaultValue) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            return defaultValue;
        }
        return args.get(key).getAsInt();
    }

    private static double doubleArg(JsonObject args, String key) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            throw new IllegalArgumentException("缺少参数 " + key);
        }
        return args.get(key).getAsDouble();
    }

    private static String strArg(JsonObject args, String key, String defaultValue) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            return defaultValue;
        }
        return args.get(key).getAsString();
    }
}
