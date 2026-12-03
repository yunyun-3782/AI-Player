package com.caellab.aiplayer.mc.bot;

import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.agent.Timeline;
import com.caellab.aiplayer.mc.AiPlayerMod;
import com.caellab.aiplayer.memory.MemoryStore;
import com.caellab.aiplayer.memory.WaypointStore;
import com.caellab.aiplayer.tools.MemoryTools;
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
        MemoryTools.register(registry);

        registry.register(tool("get_status", "查看 AI 玩家当前的现实时间、游戏时间、坐标、朝向、维度、生命、饱食度、主手物品、背包摘要、装备、附近玩家坐标和伤害记录。", true,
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
                        + "go x y z / goto x y z（远距离分段走） / mine x y z / collect 方块 [数量] [半径] / place x y z [方块] / "
                        + "attack [实体] / look x y z / wait tick / say 文字 / eat / slot 0-8 / jump / pillar 格数 / "
                        + "dig 格数 / craft 物品 [数量] / sleep / flee / use x y z / stop。"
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

        // ------------------------------------------------------------------
        // 时间线 / 聊天 / 查询
        // ------------------------------------------------------------------

        registry.register(tool("get_timeline", "查事件时间线：聊天、受伤、死亡、重生、任务、记忆操作按时间排列。"
                        + "想搞清楚「先后顺序、刚才发生了什么」时用它；系统状态里只带最近几条。", true,
                schema(props(
                        prop("seconds", "整数，往回看多少秒，默认 300，最大 3600"),
                        prop("category", "可选，只看某类：chat / damage / death / respawn / task / memory / ai"))),
                args -> {
                    int seconds = intArg(args, "seconds", 300);
                    String category = strArg(args, "category", "");
                    var events = Timeline.get().sinceSeconds(seconds);
                    StringBuilder sb = new StringBuilder("最近 " + seconds + " 秒的事件");
                    if (category != null && !category.isBlank()) {
                        sb.append("（只看 ").append(category).append("）");
                    }
                    sb.append("：");
                    int shown = 0;
                    for (Timeline.Event event : events) {
                        if (category != null && !category.isBlank() && !category.equals(event.category)) {
                            continue;
                        }
                        sb.append("\n- ").append(event);
                        shown++;
                    }
                    if (shown == 0) {
                        return done("最近 " + seconds + " 秒没有符合条件的事件");
                    }
                    return done(sb.toString());
                }));

        registry.register(tool("get_chat_history", "查最近的玩家聊天记录（带时间）。想回忆「谁说过什么」时用。", true,
                schema(props(prop("count", "整数，最近多少条，默认 30，最大 100"))),
                args -> done(Timeline.get().reportCategory("chat", intArg(args, "count", 30)))));

        registry.register(tool("get_block_info", "查一个方块的详细信息：id、硬度、是不是容器、能不能看见、离你多远。", true,
                schema(props(
                        prop("x", "整数，方块 x"),
                        prop("y", "整数，方块 y"),
                        prop("z", "整数，方块 z")), "x", "y", "z"),
                args -> done(controller().blockInfo(intArg(args, "x"), intArg(args, "y"), intArg(args, "z")))));

        registry.register(tool("list_players", "列出服务器所有在线玩家：坐标、维度、生命、离你多远。", true,
                schema(new JsonObject()), args -> done(controller().listPlayers())));

        registry.register(tool("go_to_player", "走到某个玩家旁边；距离远会自动分几段走。", false,
                schema(props(prop("name", "玩家名字，可以只写一部分")), "name"),
                args -> controller().goToPlayer(strArg(args, "name", ""))));

        registry.register(tool("look_at_player", "转头看向某个玩家。", false,
                schema(props(prop("name", "玩家名字")), "name"),
                args -> done(controller().lookAtPlayer(strArg(args, "name", "")))));

        registry.register(tool("count_item", "数一数背包里某种物品有多少个。", true,
                schema(props(prop("item", "物品 id，例如 minecraft:oak_log")), "item"),
                args -> done(controller().countItem(strArg(args, "item", "")))));

        registry.register(tool("get_equipment", "查看当前装备：头盔、胸甲、护腿、靴子、副手、主手。", true,
                schema(new JsonObject()), args -> done(controller().equipment())));

        registry.register(tool("equip_best_armor", "自动把背包里最好的护甲换上（按材质比较，不看附魔）。", false,
                schema(new JsonObject()), args -> done(controller().equipBestArmor())));

        // ------------------------------------------------------------------
        // 生存动作
        // ------------------------------------------------------------------

        registry.register(tool("flee", "从最近的敌对生物身边跑开，自动找一条能走的路。打不过时用。", false,
                schema(new JsonObject()), args -> controller().flee()));

        registry.register(tool("jump", "原地跳一下。", false,
                schema(new JsonObject()), args -> done(controller().jump())));

        registry.register(tool("pillar_up", "垫柱子：跳起来把主手的方块放到脚下，一格一格往上。被怪围住时保命用。", false,
                schema(props(prop("blocks", "整数，垫几格，默认 3，最大 16"))),
                args -> controller().pillarUp(intArg(args, "blocks", 3))));

        registry.register(tool("dig_down", "往下挖一条竖井，边挖边下落，一次最多 8 格；脚下是岩浆会自动停。", false,
                schema(props(prop("blocks", "整数，挖几格，默认 3，最大 8"))),
                args -> controller().digDown(intArg(args, "blocks", 3))));

        registry.register(tool("use_block", "右键一个方块（开门、按钮、拉杆、工作台等），走原版交互逻辑。", false,
                schema(props(
                        prop("x", "整数，方块 x"),
                        prop("y", "整数，方块 y"),
                        prop("z", "整数，方块 z")), "x", "y", "z"),
                args -> done(controller().useBlock(intArg(args, "x"), intArg(args, "y"), intArg(args, "z")))));

        registry.register(tool("sleep", "天黑了的话找附近的床躺下睡到天亮；白天会拒绝。睡床会把重生点设在床边。", false,
                schema(new JsonObject()), args -> done(controller().sleep())));

        registry.register(tool("set_respawn", "把当前位置设为你的重生点（像玩家的床）。以后死了会在这里重生；"
                + "选一个安全、你愿意回来的地方（家、基地、床边）。", false,
                schema(new JsonObject()),
                args -> done(AiPlayerMod.setRespawnPoint(controller().bot().blockPosition(),
                        controller().dimensionId()))));

        registry.register(tool("clear_respawn", "清掉自己选的重生点，以后死了回世界出生点。", false,
                schema(new JsonObject()), args -> done(AiPlayerMod.clearRespawnPoint())));

        // ------------------------------------------------------------------
        // 容器
        // ------------------------------------------------------------------

        registry.register(tool("container_read", "不打开界面直接看容器（箱子/木桶/熔炉/漏斗）里有什么，带格子编号。", true,
                schema(props(
                        prop("x", "整数，容器 x"),
                        prop("y", "整数，容器 y"),
                        prop("z", "整数，容器 z")), "x", "y", "z"),
                args -> done(controller().containerRead(intArg(args, "x"), intArg(args, "y"), intArg(args, "z")))));

        registry.register(tool("container_take", "从容器里取出物品放进自己背包（不用打开界面）。", false,
                schema(props(
                        prop("x", "整数，容器 x"),
                        prop("y", "整数，容器 y"),
                        prop("z", "整数，容器 z"),
                        prop("item", "物品 id，例如 minecraft:iron_ingot"),
                        prop("count", "整数，取几个，默认整组/最多 256")), "x", "y", "z", "item"),
                args -> done(controller().containerTake(intArg(args, "x"), intArg(args, "y"),
                        intArg(args, "z"), strArg(args, "item", ""), intArg(args, "count", 0)))));

        registry.register(tool("container_put", "把自己背包里的物品放进容器（不用打开界面）。", false,
                schema(props(
                        prop("x", "整数，容器 x"),
                        prop("y", "整数，容器 y"),
                        prop("z", "整数，容器 z"),
                        prop("item", "物品 id；不填写主手"),
                        prop("count", "整数，放几个，默认全部")), "x", "y", "z"),
                args -> done(controller().containerPut(intArg(args, "x"), intArg(args, "y"),
                        intArg(args, "z"), strArg(args, "item", null), intArg(args, "count", 0)))));

        // ------------------------------------------------------------------
        // 合成
        // ------------------------------------------------------------------

        registry.register(tool("craft", "合成物品：自动从背包凑材料，按原版配方产出。"
                        + "木板、木棍、工作台、火把这类 2x2 配方直接合成；3x3 配方（镐、斧、剑、熔炉等）"
                        + "需要附近 5 格内有看得见的工作台。",
                false,
                schema(props(
                        prop("item", "物品 id，例如 minecraft:stone_pickaxe"),
                        prop("count", "整数，要几个，默认 1，最大 64")), "item"),
                args -> done(controller().craft(strArg(args, "item", ""), intArg(args, "count", 1)))));

        // ------------------------------------------------------------------
        // 路点
        // ------------------------------------------------------------------

        registry.register(tool("waypoint_save", "记住一个地点（家、矿洞、箱子、玩家基地）。之后可以用 waypoint_goto 走过去。", false,
                schema(props(
                        prop("name", "路点名字，例如 base / mine_entrance"),
                        prop("note", "可选，备注，例如「玩家的房子，别拆」")), "name"),
                args -> {
                    var bot = controller().bot();
                    String name = strArg(args, "name", "");
                    String result = WaypointStore.get().save(name, bot.getBlockX(), bot.getBlockY(),
                            bot.getBlockZ(), controller().dimensionId(), strArg(args, "note", ""));
                    Timeline.get().record("memory", "记路点：" + result);
                    return done(result);
                }));

        registry.register(tool("waypoint_list", "列出记过的所有路点。", true,
                schema(new JsonObject()), args -> done(WaypointStore.get().list())));

        registry.register(tool("waypoint_goto", "走到记过的路点；远的话自动分几段走。", false,
                schema(props(prop("name", "路点名字")), "name"),
                args -> {
                    String name = strArg(args, "name", "");
                    WaypointStore.Waypoint waypoint = WaypointStore.get().find(name);
                    if (waypoint == null) {
                        return done("没有这个路点：" + name + "。用 waypoint_list 看看有哪些");
                    }
                    if (!waypoint.dimension.equals(controller().dimensionId())) {
                        return done("路点 " + waypoint.name + " 在 " + waypoint.dimension
                                + "，和你不在同一个维度");
                    }
                    return controller().goToBlock(waypoint.x, waypoint.y, waypoint.z)
                            .thenApply(message -> message + "（到达路点 " + waypoint.name + "）");
                }));

        registry.register(tool("waypoint_delete", "删掉一个路点。", false,
                schema(props(prop("name", "路点名字")), "name"),
                args -> done(WaypointStore.get().remove(strArg(args, "name", "")))));

        registry.register(tool("skill_run", "运行存过的技能（memory 里 type=skill 的 run_plan 脚本）。同类任务不用重新想步骤。", false,
                schema(props(prop("name", "技能名字，例如 chop_tree")), "name"),
                args -> {
                    String name = strArg(args, "name", "");
                    if (!MemoryStore.ready()) {
                        return done("记忆系统没初始化");
                    }
                    String text = MemoryStore.get().readAny(name);
                    if (text.startsWith("没有这个记忆")) {
                        return done(text);
                    }
                    int start = text.indexOf("```");
                    int end = start < 0 ? -1 : text.indexOf("```", start + 3);
                    if (start < 0 || end < 0) {
                        return done("技能 " + name + " 里没有 ``` 包起来的脚本；用 skill_save 重新存");
                    }
                    String script = text.substring(start + 3, end).trim();
                    return controller().runPlan(script);
                }));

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
            case "radius", "ticks", "count", "slot", "max_width", "minutes", "seconds", "blocks", "lines" -> "integer";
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
