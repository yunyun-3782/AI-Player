package com.caellab.aiplayer.mc.bot;

import com.caellab.aiplayer.agent.DamageLog;
import com.caellab.aiplayer.agent.Timeline;
import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.mc.AiPlayerMod;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.StackedContents;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 假玩家的“手和脚”。移动靠给 ServerPlayer 喂方向输入，让原版物理自己走（重力、摩擦、跳跃、击退都是真的），
 * 再把位置广播出去。其他客户端看到的就是一个正常玩家。
 */
public final class BotController {
    private static final Logger LOGGER = LoggerFactory.getLogger("aiplayer");
    private static final int MAX_PATH_NODES = 6000;
    private static final int MAX_PATH_RADIUS = 48;
    /** 原版生存手长 4.5 格，平方后给 distanceToSqr 用。 */
    private static final double REACH_SQR = 4.5 * 4.5;
    /** 挖之前允许自动走过去的距离上限。 */
    private static final double MINE_APPROACH_SQR = 8.0 * 8.0;
    /** 优先站到这么近再挖，掉落物才进得了背包。 */
    private static final double PICKUP_REACH_SQR = 1.8 * 1.8;
    private static final int EAT_TICKS = 32;
    /** 一个计划最多多少步，防止模型写一屏把机器人锁死一整天。 */
    private static final int MAX_PLAN_STEPS = 32;
    /** 反射层每 10 tick 看一次，不等模型。 */
    private static final int REFLEX_INTERVAL = 10;
    private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 能交互的容器/工作台：扫描时要单独确认看不看得见。 */
    private static final Set<String> INTERACTIVE_BLOCKS = Set.of(
            "minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel", "minecraft:ender_chest",
            "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker",
            "minecraft:crafting_table", "minecraft:anvil", "minecraft:chipped_anvil", "minecraft:damaged_anvil",
            "minecraft:enchanting_table", "minecraft:brewing_stand", "minecraft:beacon", "minecraft:grindstone",
            "minecraft:stonecutter", "minecraft:loom", "minecraft:cartography_table", "minecraft:fletching_table",
            "minecraft:smithing_table", "minecraft:lectern", "minecraft:hopper", "minecraft:dispenser",
            "minecraft:dropper", "minecraft:jukebox", "minecraft:bell", "minecraft:campfire",
            "minecraft:respawn_anchor", "minecraft:note_block");

    private final MinecraftServer server;
    private final AiPlayerEntity bot;

    private List<BlockPos> path = List.of();
    private int pathIndex;
    private int moveTicks;
    private BlockPos moveGoal;
    /** 上次广播出去的位置/朝向；走、跳、被击退、下落这些物理位移都靠它同步给其他玩家。 */
    private double syncX = Double.NaN;
    private double syncY;
    private double syncZ;
    private float syncYaw;
    private CompletableFuture<String> moveFuture;
    /** 有 path 在走。可能没有 moveFuture（挖矿前的自动靠近）。 */
    private boolean moving;
    /** 卡住检测：路点序号长时间不变就重算路径。 */
    private int lastNodeIndex = -1;
    private int stuckTicks;
    /** 连续重算路径的次数；一直没进展就别硬走。 */
    private int replanAttempts;

    private BlockPos minePos;
    private int mineTicks;
    private int mineNeeded;
    /** 主手工具不对、挖了也不掉东西（只影响提示，不再压掉掉落判定）。 */
    private boolean mineWarnNoDrops;
    private int mineBreakStage = -1;
    private CompletableFuture<String> mineFuture;
    /** 先走过去再挖的目标。 */
    private BlockPos pendingMinePos;
    /** 玩家说话时置位：挖完当前这一格就收手，不在最后一步硬掐。 */
    private boolean yieldAfterStep;

    private ItemStack eatStack = ItemStack.EMPTY;
    private int eatTicks;
    private CompletableFuture<String> eatFuture;
    private CompletableFuture<String> collectFuture;
    private CompletableFuture<String> planFuture;

    private final List<WaitTask> waits = new ArrayList<>();
    private final List<DelayTask> delays = new ArrayList<>();
    /** 最近挨的打，血量一掉就记。 */
    private final DamageLog damageLog = new DamageLog();
    private final McPerception perception = new McPerception();
    /** 感知条目：状态里会带上，空闲时 AI 也会被叫醒处理。游戏线程写、模型线程读。 */
    private final List<Alert> alerts = new CopyOnWriteArrayList<>();
    private float reportedHealth = -1f;
    private int reportedAtTick;
    private int lastDamageAlertTick = -1000;
    private int tickCount;
    private long reflexAttackAt;
    private long reflexFleeAt;
    private long reflexEatAt;
    private String reflexNote;
    private int reflexNoteTick = -1000;
    private boolean closed;

    public BotController(MinecraftServer server, AiPlayerEntity bot) {
        this.server = server;
        this.bot = bot;
    }

    public AiPlayerEntity bot() {
        return bot;
    }

    public String dimensionId() {
        return bot.serverLevel().dimension().location().toString();
    }

    public void tick() {
        if (closed) {
            return;
        }
        tickCount++;
        if (bot.isRemoved() || bot.isDeadOrDying()) {
            shutdown();
            return;
        }
        tickWaits();
        tickMove();
        tickMine();
        tickEat();
        tickPerception();
        tickReflex();
    }

    public void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        failMove("AI 玩家已移除");
        failMine("AI 玩家已移除");
        if (collectFuture != null) {
            collectFuture.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
            collectFuture = null;
        }
        if (planFuture != null) {
            planFuture.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
            planFuture = null;
        }
        if (eatFuture != null) {
            finishEat("AI 玩家已移除");
        }
        List<WaitTask> pendingWaits = new ArrayList<>(waits);
        waits.clear();
        for (WaitTask task : pendingWaits) {
            task.future.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
        }
        List<DelayTask> pendingDelays = new ArrayList<>(delays);
        delays.clear();
        for (DelayTask task : pendingDelays) {
            task.future.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
        }
    }

    /** 让 Agent 在两次动作之间等几个 tick，避免同一个 tick 里连着干好几件事。 */
    public CompletableFuture<Void> delay(int ticks) {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        delays.add(new DelayTask(tickCount + Math.max(1, ticks), future));
        return future;
    }

    // ------------------------------------------------------------------
    // 伤害记录 / 周围感知
    // ------------------------------------------------------------------

    public DamageLog damageLog() {
        return damageLog;
    }

    /** AiPlayerEntity 掉血时回调：记一条，顺手把「刚被谁打了」推进感知队列。 */
    public void recordDamage(DamageSource source, float amount, float healthAfter) {
        String cause = damageCause(source);
        String attacker = attackerText(source);
        damageLog.record(tickCount, amount, cause, attacker, healthAfter);
        Timeline.get().record("damage", "受伤：" + cause + " -" + fmt(amount)
                + "（" + fmt(healthAfter + amount) + "→" + fmt(healthAfter) + "）"
                + (attacker.isEmpty() ? "" : " " + attacker));
        if (tickCount - lastDamageAlertTick >= 100) {
            lastDamageAlertTick = tickCount;
            StringBuilder text = new StringBuilder("你刚被").append(cause).append("打掉 ").append(fmt(amount))
                    .append(" 点血（").append(fmt(healthAfter + amount)).append("→").append(fmt(healthAfter))
                    .append("）");
            if (!attacker.isEmpty()) {
                text.append("，来源：").append(attacker);
            }
            pushAlert(text.toString());
        }
    }

    private void tickPerception() {
        // 两秒扫一次就够，每 tick 扫实体没必要
        if (tickCount % 10 != 0) {
            return;
        }
        for (String text : perception.tick(bot.serverLevel(), bot, tickCount)) {
            pushAlert(text);
        }
    }

    public void pushAlert(String text) {
        alerts.add(new Alert(text, tickCount));
        while (alerts.size() > 8) {
            alerts.remove(0);
        }
    }

    /** 还没交给 AI 的感知条目，太旧的自动作废。 */
    public List<String> pendingAlerts() {
        List<String> result = new ArrayList<>();
        for (Alert alert : alerts) {
            if (!alert.consumed && tickCount - alert.tick <= 20 * 20) {
                result.add(alert.text);
            }
        }
        return result;
    }

    public void markAlertsConsumed() {
        for (Alert alert : alerts) {
            alert.consumed = true;
        }
    }

    /** 状态里带上最近 30 秒的感知，模型没被单独叫醒时也看得到；只留最新 4 条。 */
    private String recentAlerts() {
        List<String> recent = new ArrayList<>();
        for (Alert alert : alerts) {
            if (tickCount - alert.tick <= 20 * 30) {
                recent.add(alert.text);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, recent.size() - 4); i < recent.size(); i++) {
            sb.append("\n[感知] ").append(recent.get(i));
        }
        return sb.toString();
    }

    /** 血量比上次汇报少就附一份伤害报告，然后更新基准。 */
    private synchronized String damageReport() {
        float health = bot.getHealth();
        if (reportedHealth < 0) {
            reportedHealth = health;
            reportedAtTick = tickCount;
            return "";
        }
        float before = reportedHealth;
        int from = reportedAtTick;
        reportedHealth = health;
        reportedAtTick = tickCount;
        if (health >= before - 0.05f) {
            return "";
        }
        return damageLog.summarySince(from, before, health);
    }

    private String attackerText(DamageSource source) {
        Entity attacker = source.getEntity();
        Entity direct = source.getDirectEntity();
        Entity who = attacker != null ? attacker : direct;
        if (who == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(who.getName().getString()).append("(")
                .append(BuiltInRegistries.ENTITY_TYPE.getKey(who.getType()).toString()).append(") @ (")
                .append(who.getBlockX()).append(", ").append(who.getBlockY()).append(", ").append(who.getBlockZ())
                .append(")，距 ").append(fmt(Math.sqrt(who.distanceToSqr(bot)))).append(" 格");
        if (attacker != null && direct != null && attacker != direct) {
            sb.append("（").append(BuiltInRegistries.ENTITY_TYPE.getKey(direct.getType()).toString()).append("）");
        }
        return sb.toString();
    }

    public static String damageCause(DamageSource source) {
        return switch (source.getMsgId()) {
            case "mob" -> "生物攻击";
            case "player" -> "玩家攻击";
            case "arrow" -> "箭";
            case "trident" -> "三叉戟";
            case "fireball", "indirectMagic" -> "远程法术";
            case "fall" -> "摔落";
            case "lava" -> "岩浆";
            case "inFire", "onFire" -> "着火";
            case "drown" -> "溺水";
            case "starve" -> "饥饿";
            case "cactus" -> "仙人掌";
            case "sweetBerryBush" -> "甜浆果丛";
            case "explosion", "explosion.player" -> "爆炸";
            case "lightningBolt" -> "闪电";
            case "fallingBlock", "anvil" -> "掉落方块";
            case "freeze" -> "冰冻";
            case "magic" -> "药水";
            case "wither" -> "凋零";
            case "dragonBreath" -> "龙息";
            case "thorns" -> "荆棘反伤";
            case "sting" -> "蜜蜂";
            case "outOfWorld" -> "掉出世界";
            default -> source.getMsgId();
        };
    }

    // ------------------------------------------------------------------
    // 反射层：被打还手、血少退开、苦力怕贴脸就跑、饿了吃东西，不等模型
    // ------------------------------------------------------------------

    private void tickReflex() {
        if (closed || tickCount % REFLEX_INTERVAL != 0 || !AiConfig.get().reflexes) {
            return;
        }
        LivingEntity creeper = nearestCreeper(7.0);
        LivingEntity threat = nearestEnemy(7.0);
        float ratio = bot.getHealth() / Math.max(1f, bot.getMaxHealth());
        boolean hungry = bot.getFoodData().getFoodLevel() <= 6;
        boolean beingHunted = threat instanceof Mob mob && mob.getTarget() == bot
                && bot.distanceToSqr(threat) <= 25;
        boolean danger = creeper != null || beingHunted || ratio <= 0.4f;
        boolean busy = busyAction();
        // 平时不打断模型的长动作；但苦力怕贴脸、怪正在追、血太少时先保命
        if (busy && !danger) {
            return;
        }
        if (busy) {
            // 正在跑就别每 10 tick 自己打断自己，反而跑不远
            if (moving && tickCount - reflexFleeAt < 80) {
                return;
            }
            stop();
            noteReflex("有危险，先停下手上的活");
        }
        // 苦力怕优先级最高：哪怕旁边还有别的怪，也先拉开距离；不跑就等着被炸死
        if (creeper != null) {
            double creeperDistance = Math.sqrt(bot.distanceToSqr(creeper));
            if (tickCount - reflexFleeAt > 40) {
                boolean fled = fleeFrom(creeper, 12);
                LOGGER.info("反射：苦力怕距离 {} 格，逃跑{}",
                        String.format(java.util.Locale.ROOT, "%.1f", creeperDistance),
                        fled ? "开始" : "失败（找不到路）");
                if (fled) {
                    reflexFleeAt = tickCount;
                    noteReflex("苦力怕贴脸，先跑开");
                }
            }
            return;
        }
        if (threat == null) {
            tryReflexEat(hungry, ratio);
            return;
        }
        double distance = Math.sqrt(bot.distanceToSqr(threat));
        boolean hunting = threat instanceof Mob mob && mob.getTarget() == bot;
        if (hunting && distance <= 3.6 && tickCount - reflexAttackAt > 10
                && bot.getAttackStrengthScale(0.5f) >= 0.9f) {
            face(threat.getX(), threat.getEyeY(), threat.getZ());
            bot.attack(threat);
            bot.swing(InteractionHand.MAIN_HAND);
            broadcastPosition();
            reflexAttackAt = tickCount;
            noteReflex("被 " + shortType(threat.getType()) + " 打了，还了一下手");
            return;
        }
        if (ratio <= 0.3f && tickCount - reflexFleeAt > 60) {
            if (fleeFrom(threat)) {
                reflexFleeAt = tickCount;
                noteReflex("血太少了，先退开");
            }
            return;
        }
        tryReflexEat(hungry, ratio);
    }

    private void tryReflexEat(boolean hungry, float ratio) {
        if ((hungry || ratio < 0.6f) && tickCount - reflexEatAt > 200 && hasFood()) {
            reflexEatAt = tickCount;
            eat().whenComplete((message, error) -> {
                if (error == null && message != null && message.startsWith("吃了")) {
                    noteReflex(message);
                }
            });
        }
    }

    private boolean busyAction() {
        return moving || mineFuture != null || collectFuture != null || eatFuture != null || planFuture != null;
    }

    private LivingEntity nearestCreeper(double radius) {
        List<LivingEntity> creepers = bot.serverLevel().getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(radius),
                entity -> entity != bot && entity.isAlive() && entity instanceof Creeper
                        && entity.distanceToSqr(bot) <= radius * radius);
        creepers.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        return creepers.isEmpty() ? null : creepers.get(0);
    }

    private LivingEntity nearestEnemy(double radius) {
        List<LivingEntity> enemies = bot.serverLevel().getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(radius),
                entity -> entity != bot && entity.isAlive() && !entity.isSpectator() && entity instanceof Enemy);
        enemies.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        return enemies.isEmpty() ? null : enemies.get(0);
    }

    private boolean hasFood() {
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && stack.getItem().getFoodProperties() != null) {
                return true;
            }
        }
        return false;
    }

    /** 朝远离威胁的方向退几步；找不到路就算了，别原地抽搐。 */
    private boolean fleeFrom(LivingEntity threat) {
        return fleeFrom(threat, 6);
    }

    private boolean fleeFrom(LivingEntity threat, int distance) {
        BlockPos origin = bot.blockPosition();
        double dx = bot.getX() - threat.getX();
        double dz = bot.getZ() - threat.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length < 0.01) {
            dx = 1;
            dz = 0;
            length = 1;
        }
        BlockPos far = origin.offset((int) Math.round(dx / length * distance), 0,
                (int) Math.round(dz / length * distance));
        List<BlockPos> candidates = new ArrayList<>();
        for (int ddx = -3; ddx <= 3; ddx++) {
            for (int ddz = -3; ddz <= 3; ddz++) {
                for (int ddy = -2; ddy <= 2; ddy++) {
                    BlockPos pos = far.offset(ddx, ddy, ddz);
                    if (isWalkable(pos)) {
                        candidates.add(pos);
                    }
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(pos -> pos.distSqr(far)));
        for (int i = 0; i < Math.min(2, candidates.size()); i++) {
            BlockPos pos = candidates.get(i);
            if (findPath(origin, pos) != null) {
                moveTo(pos.getX(), pos.getY(), pos.getZ());
                return true;
            }
        }
        return false;
    }

    private void noteReflex(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        reflexNote = text.length() > 80 ? text.substring(0, 80) + "…" : text;
        reflexNoteTick = tickCount;
        LOGGER.info("反射：{}", reflexNote);
        Timeline.get().record("reflex", reflexNote);
    }

    // ------------------------------------------------------------------
    // 移动
    // ------------------------------------------------------------------

    public CompletableFuture<String> moveTo(int x, int y, int z) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        yieldAfterStep = false;
        cancelMove("被新的移动指令打断");
        BlockPos goal = new BlockPos(x, y, z);
        if (!isWalkable(goal)) {
            if (!isWalkable(goal.above())) {
                return failed("目标 (x=" + x + ", y=" + y + ", z=" + z + ") 站不了；"
                        + "y 要填脚站的方块坐标（通常是地面方块上面那一格）");
            }
            goal = goal.above();
        }
        double distance = Math.sqrt(bot.blockPosition().distSqr(goal));
        if (distance > MAX_PATH_RADIUS) {
            return failed("目标离你 " + fmt(distance) + " 格，太远了（一次寻路最多 " + MAX_PATH_RADIUS
                    + " 格）；分几段走，或者换一个方向上的中间点");
        }
        List<BlockPos> found = findPath(bot.blockPosition(), goal);
        if (found == null) {
            return failed("走不过去：" + blockHint(goal) + " 挡在路上。可以先用 collect_block 把挡路的方块挖开，"
                    + "或者绕一圈、换一个更近的目标");
        }
        path = found;
        pathIndex = 0;
        lastNodeIndex = -1;
        stuckTicks = 0;
        moveTicks = 0;
        moveGoal = goal;
        moving = true;
        moveFuture = new CompletableFuture<>();
        return moveFuture;
    }

    private void tickMove() {
        // 方向输入每 tick 都要重置：不给输入就是站着，给了 zza 才是往前走
        bot.xxa = 0f;
        bot.zza = 0f;
        if (!moving) {
            bot.setSprinting(false);
            syncIfMoved();
            return;
        }
        moveTicks++;
        if (moveTicks > 20 * 60) {
            failMove("走了一分钟还没到，先停下");
            return;
        }
        // 半天没挪到下一个路点，多半是路被地形/方块卡住了：重算一条，实在没有就别硬走
        if (pathIndex == lastNodeIndex) {
            stuckTicks++;
        } else {
            lastNodeIndex = pathIndex;
            stuckTicks = 0;
            replanAttempts = 0;
        }
        if (stuckTicks > 80) {
            stuckTicks = 0;
            if (++replanAttempts > 3) {
                failMove("在原地卡住好几次了：" + blockHint(moveGoal)
                        + " 挡着，头顶或者脚边过不去；可以先把挡路的方块挖开再走，或者换个目标");
                return;
            }
            List<BlockPos> again = findPath(bot.blockPosition(), moveGoal);
            if (again == null) {
                failMove("走不过去：" + blockHint(moveGoal) + " 挡住，绕不开");
                return;
            }
            path = again;
            pathIndex = 0;
            lastNodeIndex = -1;
        }
        if (pathIndex >= path.size()) {
            completeMove("已到达 (" + moveGoal.getX() + ", " + moveGoal.getY() + ", " + moveGoal.getZ() + ")");
            return;
        }
        BlockPos node = path.get(pathIndex);
        double tx = node.getX() + 0.5;
        double ty = node.getY();
        double tz = node.getZ() + 0.5;
        double dx = tx - bot.getX();
        double dz = tz - bot.getZ();
        double distance = Math.sqrt(dx * dx + dz * dz);
        if (distance < 0.55 && Math.abs(bot.getY() - ty) < 1.6) {
            pathIndex++;
            syncIfMoved();
            return;
        }
        // 每 tick 最多转 30°；方向差太多就先原地转，斜着走容易掉沟里
        float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float yaw = turnTowards(bot.getYRot(), targetYaw, 30f);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        if (Math.abs(Mth.wrapDegrees(targetYaw - yaw)) < 60f) {
            // 离得远就全速，快到了就收着点，免得冲过路点
            bot.zza = distance > 1.2 ? 1f : (float) Math.max(0.3, distance);
            bot.setSprinting(distance > 2.5);
            // 上一格台阶，或者前面被挡住，就跳一下；头顶压着树叶/方块时跳也白跳，
            // 只会原地一蹦一蹦，攒卡住计数让它重算路线
            boolean needJump = ty - bot.getY() > 0.55 || (bot.horizontalCollision && distance > 0.8);
            if (needJump && bot.onGround()) {
                if (hasJumpRoom(bot.blockPosition())) {
                    bot.jumpFromGround();
                } else {
                    stuckTicks += 5;
                }
            }
        } else {
            bot.setSprinting(false);
        }
        syncIfMoved();
    }

    /** 朝目标角度转，单 tick 最多转 maxStep 度。 */
    private static float turnTowards(float current, float target, float maxStep) {
        float diff = Mth.wrapDegrees(target - current);
        return current + Mth.clamp(diff, -maxStep, maxStep);
    }

    private void cancelMove(String reason) {
        if (pendingMinePos != null) {
            pendingMinePos = null;
            failMine("移动被打断，没挖成");
        }
        if (moveFuture != null) {
            moveFuture.completeExceptionally(new IllegalStateException(reason));
            moveFuture = null;
        }
        clearPath();
    }

    private void clearPath() {
        moving = false;
        path = List.of();
        pathIndex = 0;
        lastNodeIndex = -1;
        stuckTicks = 0;
        replanAttempts = 0;
    }

    private void completeMove(String message) {
        clearPath();
        // 挖矿前的自动靠近：到了就直接开挖
        if (pendingMinePos != null) {
            BlockPos target = pendingMinePos;
            pendingMinePos = null;
            if (canMine(target)) {
                beginMine(target);
            } else {
                failMine("走过去了，但视线被挡住，挖不到");
            }
            return;
        }
        if (moveFuture != null) {
            moveFuture.complete(message);
            moveFuture = null;
        }
    }

    private void failMove(String message) {
        if (moveFuture != null) {
            moveFuture.completeExceptionally(new IllegalStateException(message));
            moveFuture = null;
        }
        if (pendingMinePos != null) {
            pendingMinePos = null;
            failMine(message);
        }
        clearPath();
    }

    private List<BlockPos> findPath(BlockPos start, BlockPos goal) {
        if (start.distSqr(goal) > (double) (MAX_PATH_RADIUS * MAX_PATH_RADIUS)) {
            return null;
        }
        PriorityQueue<PathNode> queue = new PriorityQueue<>(Comparator.comparingDouble(node -> node.f));
        Map<Long, PathNode> known = new HashMap<>();
        Set<Long> closed = new HashSet<>();
        PathNode origin = new PathNode(start, null, 0, heuristic(start, goal));
        known.put(start.asLong(), origin);
        queue.add(origin);
        int expanded = 0;

        while (!queue.isEmpty() && expanded < MAX_PATH_NODES) {
            PathNode current = queue.poll();
            long key = current.pos.asLong();
            if (!closed.add(key)) {
                continue;
            }
            expanded++;
            if (current.pos.equals(goal)) {
                return buildPath(current);
            }
            if (manhattan(current.pos, start) > MAX_PATH_RADIUS * 2) {
                continue;
            }
            for (Neighbor neighbor : neighbors(current.pos)) {
                long neighborKey = neighbor.pos.asLong();
                if (closed.contains(neighborKey)) {
                    continue;
                }
                double g = current.g + neighbor.cost;
                PathNode existing = known.get(neighborKey);
                if (existing == null || g < existing.g) {
                    PathNode next = new PathNode(neighbor.pos, current, g, g + heuristic(neighbor.pos, goal));
                    known.put(neighborKey, next);
                    queue.add(next);
                }
            }
        }
        return null;
    }

    private List<Neighbor> neighbors(BlockPos pos) {
        List<Neighbor> result = new ArrayList<>(8);
        int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        ServerLevel level = bot.serverLevel();
        for (int[] dir : dirs) {
            int dx = dir[0];
            int dz = dir[1];
            boolean diagonal = dx != 0 && dz != 0;
            double cost = diagonal ? 1.4 : 1.0;
            BlockPos base = pos.offset(dx, 0, dz);
            if (diagonal) {
                if (!isWalkable(pos.offset(dx, 0, 0)) || !isWalkable(pos.offset(0, 0, dz))) {
                    continue;
                }
            }
            if (isWalkable(base)) {
                result.add(new Neighbor(base, cost));
                continue;
            }
            BlockPos up = base.above();
            if (isWalkable(up)) {
                result.add(new Neighbor(up, cost + 1.5));
                continue;
            }
            for (int drop = 1; drop <= 3; drop++) {
                BlockPos down = base.below(drop);
                if (isWalkable(down)) {
                    result.add(new Neighbor(down, cost + drop * 0.6));
                    break;
                }
                BlockPos below = base.below(drop);
                if (!level.getBlockState(below).getCollisionShape(level, below).isEmpty()) {
                    break;
                }
            }
        }
        return result;
    }

    private boolean isWalkable(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        BlockState feet = level.getBlockState(pos);
        if (!feet.getCollisionShape(level, pos).isEmpty()) {
            return false;
        }
        BlockPos headPos = pos.above();
        if (!level.getBlockState(headPos).getCollisionShape(level, headPos).isEmpty()) {
            return false;
        }
        if (feet.getFluidState().is(FluidTags.LAVA)) {
            return false;
        }
        BlockPos below = pos.below();
        BlockState belowState = level.getBlockState(below);
        return !belowState.getCollisionShape(level, below).isEmpty() || !belowState.getFluidState().isEmpty();
    }

    /** 能不能跳：跳跃会把人头顶抬到脚上方第三格，那格有树叶/方块就跳不起来。 */
    private boolean hasJumpRoom(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        BlockPos head = pos.above(2);
        return level.getBlockState(head).getCollisionShape(level, head).isEmpty();
    }

    private static List<BlockPos> buildPath(PathNode node) {
        List<BlockPos> result = new ArrayList<>();
        PathNode current = node;
        while (current.parent != null) {
            result.add(0, current.pos);
            current = current.parent;
        }
        return result;
    }

    private static double heuristic(BlockPos from, BlockPos to) {
        return Math.abs(from.getX() - to.getX())
                + Math.abs(from.getZ() - to.getZ())
                + Math.abs(from.getY() - to.getY()) * 1.5;
    }

    private static int manhattan(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) + Math.abs(a.getZ() - b.getZ());
    }

    /** 从眼睛到目标打一条线，报出挡路的方块，让模型知道该挖什么、往哪绕。 */
    private String blockHint(BlockPos goal) {
        ServerLevel level = bot.serverLevel();
        Vec3 eye = bot.getEyePosition();
        Vec3 delta = Vec3.atCenterOf(goal).subtract(eye);
        double length = delta.length();
        if (length < 0.01) {
            return "附近地形";
        }
        Vec3 unit = delta.scale(1.0 / length);
        Set<String> hits = new LinkedHashSet<>();
        BlockPos last = null;
        for (double walked = 0.5; walked <= length && hits.size() < 3; walked += 0.5) {
            BlockPos pos = BlockPos.containing(eye.add(unit.scale(walked)));
            if (pos.equals(last)) {
                continue;
            }
            last = pos;
            BlockState state = level.getBlockState(pos);
            if (state.getCollisionShape(level, pos).isEmpty()) {
                continue;
            }
            hits.add(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().replace("minecraft:", "")
                    + "@(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")");
        }
        return hits.isEmpty() ? "地形/水/悬崖" : String.join("、", hits);
    }

    private record Neighbor(BlockPos pos, double cost) {
    }

    // ------------------------------------------------------------------
    // 计划脚本：模型写一次，本地按顺序跑完
    // ------------------------------------------------------------------

    /** 一次调用把一串动作交给本地循环执行，中途不再回模型。 */
    public CompletableFuture<String> runPlan(String script) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        yieldAfterStep = false;
        if (script == null || script.isBlank()) {
            return failed("计划是空的");
        }
        List<String> steps = new ArrayList<>();
        for (String line : script.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            steps.add(trimmed);
            if (steps.size() >= MAX_PLAN_STEPS) {
                break;
            }
        }
        if (steps.isEmpty()) {
            return failed("计划里没有能执行的指令");
        }
        if (planFuture != null) {
            planFuture.completeExceptionally(new IllegalStateException("被新的计划打断"));
            planFuture = null;
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        planFuture = future;
        planStep(future, steps, 0, new StringBuilder());
        return future;
    }

    private void planStep(CompletableFuture<String> future, List<String> steps, int index, StringBuilder log) {
        if (planFuture != future) {
            return;
        }
        if (yieldAfterStep) {
            yieldAfterStep = false;
            finishPlan(future, log, "先回应玩家");
            return;
        }
        if (closed) {
            finishPlan(future, log, "AI 玩家已移除");
            return;
        }
        if (index >= steps.size()) {
            finishPlan(future, log, null);
            return;
        }
        // 步骤之间喘一口气，免得一串 place/say 全挤在同一帧
        CompletableFuture<Void> gate = index == 0 ? CompletableFuture.completedFuture(null) : delay(2);
        gate.whenComplete((ignored, gateError) -> {
            if (planFuture != future) {
                return;
            }
            String line = steps.get(index);
            CompletableFuture<String> result;
            try {
                result = runPlanStep(line);
            } catch (Throwable t) {
                finishPlan(future, log, "第 " + (index + 1) + " 步「" + line + "」参数不对：" + rootMessage(t));
                return;
            }
            result.whenComplete((message, error) -> {
                if (error != null) {
                    finishPlan(future, log, "第 " + (index + 1) + " 步「" + line + "」失败：" + rootMessage(error));
                    return;
                }
                log.append(index + 1).append(". ").append(message).append('\n');
                planStep(future, steps, index + 1, log);
            });
        });
    }

    private CompletableFuture<String> runPlanStep(String line) {
        String[] parts = line.split("\\s+");
        String command = parts[0].toLowerCase(Locale.ROOT);
        return switch (command) {
            case "go", "move", "walk" -> moveTo(number(parts, 1), number(parts, 2), number(parts, 3));
            case "mine" -> mine(new BlockPos(number(parts, 1), number(parts, 2), number(parts, 3)));
            case "collect" -> collect(word(parts, 1), intOr(parts, 2, 8), intOr(parts, 3, 12));
            case "place" -> done(place(number(parts, 1), number(parts, 2), number(parts, 3), word(parts, 4)));
            case "attack" -> done(attack(word(parts, 1), intOr(parts, 2, 4)));
            case "look" -> done(lookAt(number(parts, 1), number(parts, 2), number(parts, 3)));
            case "wait" -> waitTicks(intOr(parts, 1, 20));
            case "say", "chat" -> done(sendChat(line.substring(command.length()).trim()));
            case "eat" -> eat();
            case "slot" -> done(selectSlot(intOr(parts, 1, 0)));
            case "stop" -> done(stop());
            case "goto" -> goToBlock(number(parts, 1), number(parts, 2), number(parts, 3));
            case "jump" -> done(jump());
            case "pillar" -> pillarUp(intOr(parts, 1, 1));
            case "dig" -> digDown(intOr(parts, 1, 1));
            case "craft" -> done(craft(word(parts, 1), intOr(parts, 2, 1)));
            case "sleep" -> done(sleep());
            case "flee" -> flee();
            case "use" -> done(useBlock(number(parts, 1), number(parts, 2), number(parts, 3)));
            default -> failed("看不懂这条指令：" + line);
        };
    }

    private void finishPlan(CompletableFuture<String> future, StringBuilder log, String error) {
        if (planFuture == future) {
            planFuture = null;
        }
        String body = log.toString().trim();
        if (error == null) {
            future.complete(body.isEmpty() ? "计划跑完了" : "计划跑完了：\n" + body);
            return;
        }
        future.complete("计划中断在" + error + (body.isEmpty() ? "" : "\n已完成：\n" + body));
    }

    private static int number(String[] parts, int index) {
        if (parts.length <= index) {
            throw new IllegalArgumentException("缺少数值参数 #" + index);
        }
        return Integer.parseInt(parts[index]);
    }

    private static String word(String[] parts, int index) {
        return parts.length > index ? parts[index] : null;
    }

    private static int intOr(String[] parts, int index, int fallback) {
        if (parts.length <= index) {
            return fallback;
        }
        try {
            return Integer.parseInt(parts[index]);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static CompletableFuture<String> done(String value) {
        return CompletableFuture.completedFuture(value);
    }

    private static final class PathNode {
        final BlockPos pos;
        final PathNode parent;
        final double g;
        final double f;

        PathNode(BlockPos pos, PathNode parent, double g, double f) {
            this.pos = pos;
            this.parent = parent;
            this.g = g;
            this.f = f;
        }
    }

    // ------------------------------------------------------------------
    // 挖掘 / 放置 / 攻击
    // ------------------------------------------------------------------

    public CompletableFuture<String> mine(BlockPos target) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        yieldAfterStep = false;
        ServerLevel level = bot.serverLevel();
        BlockPos pos = target.immutable();
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return failed("那里是空气");
        }
        if (state.getDestroySpeed(level, pos) < 0) {
            return failed("这个方块挖不动");
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > MINE_APPROACH_SQR) {
            return failed("离目标超过 8 格，先 move_to 到附近再挖");
        }
        cancelMining("被新的挖掘任务打断");

        mineFuture = new CompletableFuture<>();
        // 先试着站到方块旁边：挖完掉落物就在脚边，原版拾取能直接收进背包
        if (canMine(pos) && bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) <= PICKUP_REACH_SQR) {
            beginMine(pos);
            return mineFuture;
        }
        if (approach(pos, PICKUP_REACH_SQR)) {
            return mineFuture;
        }
        // 够不着或被墙挡住：退回普通的伸手距离
        if (canMine(pos)) {
            beginMine(pos);
            return mineFuture;
        }
        if (!approach(pos, REACH_SQR)) {
            mineFuture = null;
            return failed("挖不到：4.5 格内没有能站又能看见它的位置，先 move_to 换个地方");
        }
        return mineFuture;
    }

    private void beginMine(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        BlockState state = level.getBlockState(pos);
        float hardness = state.getDestroySpeed(level, pos);
        ItemStack tool = bot.getMainHandItem();
        float speed = Math.max(0.1f, tool.getDestroySpeed(state));
        boolean canHarvest = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
        minePos = pos;
        mineTicks = 0;
        mineBreakStage = -1;
        // 有正确工具按 1.5 倍硬度算，没有按 5 倍（和原版徒手/错工具一致）
        mineNeeded = (int) Math.max(3, Math.min(600, hardness * (canHarvest ? 30 : 100) / speed));
        mineWarnNoDrops = !canHarvest;
        face(Vec3.atCenterOf(pos).x, Vec3.atCenterOf(pos).y, Vec3.atCenterOf(pos).z);
        broadcastPosition();
    }

    private void tickMine() {
        if (mineFuture == null || minePos == null) {
            return;
        }
        ServerLevel level = bot.serverLevel();
        BlockState state = level.getBlockState(minePos);
        if (state.isAir()) {
            completeMine("方块已经不在了");
            return;
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(minePos)) > REACH_SQR) {
            failMine("离目标超过 4.5 格，挖掘取消");
            return;
        }
        mineTicks++;
        int stage = Math.min(9, (int) (mineTicks * 10L / Math.max(1, mineNeeded)));
        if (stage != mineBreakStage) {
            mineBreakStage = stage;
            broadcastDestroyStage(stage);
        }
        if (mineTicks % 4 == 0) {
            bot.swing(InteractionHand.MAIN_HAND);
        }
        if (mineTicks < mineNeeded) {
            return;
        }
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        boolean noDrops = mineWarnNoDrops;
        // 掉不掉由原版战利品表决定：不要求正确工具的方块，空手也该掉
        level.destroyBlock(minePos, true, bot);
        completeMine("已挖掉 " + id + (noDrops ? "（主手工具不对，这个方块不会掉东西）" : ""));
    }

    /** 挖矿前的自动靠近：找一个够得着又能看见目标的位置。 */
    private boolean approach(BlockPos target, double maxSqr) {
        BlockPos origin = bot.blockPosition();
        List<BlockPos> candidates = new ArrayList<>();
        double eyeHeight = bot.getEyeHeight();
        Vec3 targetCenter = Vec3.atCenterOf(target);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    BlockPos stand = target.offset(dx, dy, dz);
                    if (stand.distSqr(target) > maxSqr) {
                        continue;
                    }
                    // 已经站在这里还是够不着/看不见，说明得换地方
                    if (stand.equals(origin) || !isWalkable(stand)) {
                        continue;
                    }
                    // 站那儿得真看得见、够得着目标，不然走过去也白走
                    Vec3 eye = new Vec3(stand.getX() + 0.5, stand.getY() + eyeHeight, stand.getZ() + 0.5);
                    if (eye.distanceToSqr(targetCenter) > maxSqr || !hasLineOfSight(eye, target)) {
                        continue;
                    }
                    candidates.add(stand);
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(stand -> stand.distSqr(origin)));
        for (int i = 0; i < Math.min(8, candidates.size()); i++) {
            BlockPos stand = candidates.get(i);
            List<BlockPos> found = findPath(origin, stand);
            if (found == null) {
                continue;
            }
            path = found;
            pathIndex = 0;
            lastNodeIndex = -1;
            stuckTicks = 0;
            moveTicks = 0;
            moveGoal = stand;
            moving = true;
            pendingMinePos = target;
            return true;
        }
        return false;
    }

    /** 够得着（4.5 格）并且中间没有别的方块挡着，才算能挖。 */
    private boolean canMine(BlockPos pos) {
        Vec3 eye = bot.getEyePosition();
        return eye.distanceToSqr(Vec3.atCenterOf(pos)) <= REACH_SQR && hasLineOfSight(eye, pos);
    }

    private boolean hasLineOfSight(Vec3 from, BlockPos target) {
        ServerLevel level = bot.serverLevel();
        Vec3 delta = Vec3.atCenterOf(target).subtract(from);
        double length = delta.length();
        if (length < 1.0E-4) {
            return true;
        }
        double stepLength = 0.2;
        Vec3 step = delta.scale(stepLength / length);
        Vec3 cursor = from;
        for (double walked = 0; walked <= length; walked += stepLength) {
            BlockPos hit = BlockPos.containing(cursor);
            if (hit.equals(target)) {
                return true;
            }
            if (!level.getBlockState(hit).getCollisionShape(level, hit).isEmpty()) {
                return false;
            }
            cursor = cursor.add(step);
        }
        return true;
    }

    /** -1 = 清掉裂纹（原版取消挖掘时也这么发）。 */
    private void broadcastDestroyStage(int stage) {
        BlockPos pos = minePos;
        if (pos == null || stage < -1 || stage > 9) {
            return;
        }
        server.getPlayerList().broadcastAll(new ClientboundBlockDestructionPacket(bot.getId(), pos, stage));
    }

    private void cancelMining(String reason) {
        if (pendingMinePos != null) {
            pendingMinePos = null;
            clearPath();
        }
        if (mineFuture != null) {
            mineFuture.completeExceptionally(new IllegalStateException(reason));
            mineFuture = null;
        }
        clearBreakStage();
        minePos = null;
        mineTicks = 0;
    }

    private void completeMine(String message) {
        clearBreakStage();
        if (mineFuture != null) {
            mineFuture.complete(message);
            mineFuture = null;
        }
        minePos = null;
        mineTicks = 0;
    }

    private void failMine(String message) {
        clearBreakStage();
        if (mineFuture != null) {
            mineFuture.completeExceptionally(new IllegalStateException(message));
            mineFuture = null;
        }
        minePos = null;
        mineTicks = 0;
    }

    private void clearBreakStage() {
        if (mineBreakStage >= 0 && minePos != null) {
            broadcastDestroyStage(-1);
        }
        mineBreakStage = -1;
    }

    // ------------------------------------------------------------------
    // 连续采集：一次工具调用干完一整件事
    // ------------------------------------------------------------------

    /** 连着挖同一种方块，中间自己走过去。挖一格就回模型问一次太慢了，这个走 Java 循环。 */
    public CompletableFuture<String> collect(String block, int count, int radius) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        yieldAfterStep = false;
        if (block == null || block.isBlank()) {
            return failed("要给一个方块 id");
        }
        String target = normalize(block);
        int want = Math.max(1, Math.min(16, count));
        int r = Math.max(4, Math.min(20, radius));
        if (collectFuture != null) {
            collectFuture.completeExceptionally(new IllegalStateException("被新的采集任务打断"));
            collectFuture = null;
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        collectFuture = future;
        collectStep(future, target, want, 0, r);
        return future;
    }

    private void collectStep(CompletableFuture<String> future, String target, int want, int done, int radius) {
        collectStep(future, target, want, done, radius, new HashSet<>(), 0);
    }

    private void collectStep(CompletableFuture<String> future, String target, int want, int done,
                             int radius, Set<Long> skipped, int failures) {
        if (collectFuture != future) {
            return;
        }
        if (yieldAfterStep) {
            yieldAfterStep = false;
            finishCollect(future, done, target, "先回应玩家");
            return;
        }
        if (closed) {
            finishCollect(future, done, target, "AI 玩家已移除");
            return;
        }
        if (done >= want) {
            finishCollect(future, done, target, null);
            return;
        }
        BlockPos next = findVisibleBlock(target, radius, skipped);
        if (next == null) {
            finishCollect(future, done, target, done == 0 ? "附近没有能挖到的" : "附近没有了");
            return;
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(next)) > MINE_APPROACH_SQR) {
            BlockPos hop = hopToward(next);
            if (hop == null) {
                retryCollect(future, target, want, done, radius, skipped, failures, next, "走不过去");
                return;
            }
            moveTo(hop.getX(), hop.getY(), hop.getZ()).whenComplete((message, error) -> {
                if (error != null) {
                    retryCollect(future, target, want, done, radius, skipped, failures, next,
                            "走不过去：" + rootMessage(error));
                } else {
                    collectStep(future, target, want, done, radius, skipped, failures);
                }
            });
            return;
        }
        mine(next).whenComplete((message, error) -> {
            if (error != null) {
                retryCollect(future, target, want, done, radius, skipped, failures, next,
                        "挖不动了：" + rootMessage(error));
            } else {
                // 站得近的时候等半秒，让掉落物先被捡进背包再走
                delay(12).whenComplete((ignored, delayError) ->
                        collectStep(future, target, want, done + 1, radius, skipped, 0));
            }
        });
    }

    /** 这一个挖不了就跳过换下一个可见的，连续失败太多次才收工。 */
    private void retryCollect(CompletableFuture<String> future, String target, int want, int done,
                              int radius, Set<Long> skipped, int failures, BlockPos failed, String note) {
        if (failures + 1 >= 6) {
            finishCollect(future, done, target, note);
            return;
        }
        skipped.add(failed.asLong());
        collectStep(future, target, want, done, radius, skipped, failures + 1);
    }

    private void finishCollect(CompletableFuture<String> future, int done, String target, String note) {
        if (collectFuture == future) {
            collectFuture = null;
        }
        String name = target.replace("minecraft:", "");
        String text = done == 0 ? "一个 " + name + " 都没挖到"
                : "挖了 " + done + " 个 " + name + "（背包里现在 " + countInInventory(target) + " 个）";
        if (note != null) {
            text += "（" + note + "）";
        }
        future.complete(text);
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    /** 找最近的一个「看得见」的目标方块，看不见的不算，省得像在隔空挖。 */
    private BlockPos findVisibleBlock(String target, int radius) {
        return findVisibleBlock(target, radius, Set.of());
    }

    private BlockPos findVisibleBlock(String target, int radius, Set<Long> skipped) {
        ServerLevel level = bot.serverLevel();
        BlockPos center = bot.blockPosition();
        Vec3 eye = bot.getEyePosition();
        List<BlockPos> hits = new ArrayList<>();
        int minY = Math.max(level.getMinBuildHeight(), center.getY() - radius);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, center.getY() + radius);
        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (skipped.contains(pos.asLong())) {
                        continue;
                    }
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(target)) {
                        continue;
                    }
                    hits.add(pos);
                }
            }
        }
        hits.sort(Comparator.comparingDouble(pos -> pos.distSqr(center)));
        int checked = 0;
        for (BlockPos pos : hits) {
            if (++checked > 48) {
                break;
            }
            if (hasLineOfSight(eye, pos)) {
                return pos;
            }
        }
        return null;
    }

    /** 离目标还太远时先挪一步，挑一个「更靠近目标」且走得到的落脚点。 */
    private BlockPos hopToward(BlockPos target) {
        BlockPos origin = bot.blockPosition();
        double best = origin.distSqr(target);
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -6; dx <= 6; dx++) {
            for (int dz = -6; dz <= 6; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (pos.equals(origin) || !isWalkable(pos)) {
                        continue;
                    }
                    if (pos.distSqr(target) < best) {
                        candidates.add(pos);
                    }
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(pos -> pos.distSqr(target)));
        for (int i = 0; i < Math.min(3, candidates.size()); i++) {
            BlockPos pos = candidates.get(i);
            if (findPath(origin, pos) != null) {
                return pos;
            }
        }
        return null;
    }

    public String place(int x, int y, int z, String item) {
        if (closed) {
            return "AI 玩家已移除";
        }
        ServerLevel level = bot.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > REACH_SQR) {
            return "离目标超过 4.5 格，先 move_to 过去再放";
        }
        BlockState existing = level.getBlockState(pos);
        if (!existing.isAir() && !existing.canBeReplaced()) {
            return "那里已经有方块了";
        }
        if (!hasSupport(pos)) {
            return "那格周围没有能靠的方块，悬空放不了；先放个底座或者贴着已有的方块放";
        }
        ItemStack stack = findItem(item);
        if (stack.isEmpty()) {
            return item == null || item.isBlank() ? "主手没有拿东西" : "背包里没有 " + item;
        }
        if (!(stack.getItem() instanceof BlockItem blockItem)) {
            return "这个物品不是方块";
        }
        level.setBlock(pos, blockItem.getBlock().defaultBlockState(), 3, 512);
        stack.shrink(1);
        return "已放置 " + BuiltInRegistries.BLOCK.getKey(blockItem.getBlock()) + " @ ("
                + x + ", " + y + ", " + z + ")，背包剩余 " + stack.getCount();
    }

    /** 旁边得有实体方块当靠山，不然就是半空凭空造方块。 */
    private boolean hasSupport(BlockPos pos) {
        ServerLevel level = bot.serverLevel();
        Vec3 eye = bot.getEyePosition();
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = pos.relative(direction);
            if (level.getBlockState(neighbor).getCollisionShape(level, neighbor).isEmpty()) {
                continue;
            }
            if (hasLineOfSight(eye, neighbor)) {
                return true;
            }
        }
        return false;
    }

    public String attack(String type, int radius) {
        if (closed) {
            return "AI 玩家已移除";
        }
        int r = Math.max(1, Math.min(8, radius));
        ServerLevel level = bot.serverLevel();
        String wanted = type == null ? "" : normalize(type);
        List<LivingEntity> targets = level.getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(r),
                entity -> entity != bot && entity.isAlive() && !entity.isSpectator()
                        && (wanted.isEmpty()
                        || BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString().equals(wanted)));
        targets.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        if (targets.isEmpty()) {
            return wanted.isEmpty() ? "附近 " + r + " 格内没有活物" : "附近没有 " + wanted;
        }
        LivingEntity target = targets.get(0);
        if (bot.getAttackStrengthScale(0.5f) < 0.9f) {
            return "手还没蓄满力（原版 0.6 秒一下），等一下再打";
        }
        face(target.getX(), target.getEyeY(), target.getZ());
        bot.attack(target);
        bot.swing(InteractionHand.MAIN_HAND);
        broadcastPosition();
        return "攻击了 " + target.getName().getString() + "（"
                + BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()) + "），剩余生命 "
                + String.format(Locale.ROOT, "%.1f/%.1f", target.getHealth(), target.getMaxHealth());
    }

    public String lookAt(double x, double y, double z) {
        face(x, y, z);
        broadcastPosition();
        return "已看向 (" + String.format(Locale.ROOT, "%.1f, %.1f, %.1f", x, y, z) + ")";
    }

    public String sendChat(String message) {
        String text = message == null ? "" : message.trim();
        if (text.isEmpty()) {
            return "消息是空的";
        }
        server.getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal("<" + bot.getName().getString() + "> " + text), false);
        Timeline.get().record("chat", bot.getName().getString() + "：" + text);
        return "已发送";
    }

    public CompletableFuture<String> waitTicks(int ticks) {
        int wait = Math.max(1, Math.min(200, ticks));
        CompletableFuture<String> future = new CompletableFuture<>();
        waits.add(new WaitTask(tickCount + wait, wait, future));
        return future;
    }

    private void tickWaits() {
        // 先摘出到期任务再 complete：complete 会同步跑回调，回调里可能再调 delay()/waitTicks() 往列表里加东西
        List<WaitTask> dueWaits = null;
        for (Iterator<WaitTask> iterator = waits.iterator(); iterator.hasNext(); ) {
            WaitTask task = iterator.next();
            if (tickCount >= task.deadline) {
                if (dueWaits == null) {
                    dueWaits = new ArrayList<>();
                }
                dueWaits.add(task);
                iterator.remove();
            }
        }
        if (dueWaits != null) {
            for (WaitTask task : dueWaits) {
                task.future.complete("等了 " + task.ticks + " tick");
            }
        }
        List<DelayTask> dueDelays = null;
        for (Iterator<DelayTask> iterator = delays.iterator(); iterator.hasNext(); ) {
            DelayTask task = iterator.next();
            if (tickCount >= task.deadline) {
                if (dueDelays == null) {
                    dueDelays = new ArrayList<>();
                }
                dueDelays.add(task);
                iterator.remove();
            }
        }
        if (dueDelays != null) {
            for (DelayTask task : dueDelays) {
                task.future.complete(null);
            }
        }
    }

    // ------------------------------------------------------------------
    // 背包 / 装备 / 交互
    // ------------------------------------------------------------------

    /** 取消当前移动和挖掘。 */
    public String stop() {
        yieldAfterStep = false;
        boolean stopped = false;
        if (moving) {
            failMove("被 stop 取消");
            stopped = true;
        }
        if (mineFuture != null) {
            failMine("被 stop 取消");
            stopped = true;
        }
        if (eatFuture != null) {
            finishEat("吃东西被打断");
            stopped = true;
        }
        if (collectFuture != null) {
            collectFuture.completeExceptionally(new IllegalStateException("被 stop 取消"));
            collectFuture = null;
            stopped = true;
        }
        if (planFuture != null) {
            planFuture.complete("计划被 stop 中止");
            planFuture = null;
            stopped = true;
        }
        return stopped ? "已停止当前动作" : "当前没有正在进行的动作";
    }

    /**
     * 玩家说话时让路：正在挖的方块让它挖完再停，别在最后一 tick 把裂纹清掉；
     * 其余动作（寻路、计划、吃东西）立即停下。
     */
    public String yieldForChat() {
        if (mineFuture != null) {
            yieldAfterStep = true;
            return "挖完这一格就停下回应玩家";
        }
        return stop();
    }

    public String dropItem(String item, int count) {
        if (closed) {
            return "AI 玩家已移除";
        }
        ItemStack stack = findItem(item);
        if (stack.isEmpty()) {
            return item == null || item.isBlank() ? "主手没有东西" : "背包里没有 " + item;
        }
        int amount = count <= 0 ? stack.getCount() : Math.min(count, stack.getCount());
        ItemStack dropped = stack.split(amount);
        dropStack(dropped);
        return "丢出了 " + itemId(dropped);
    }

    /** 装备/卸下护甲或副手。item 为空表示卸下该槽位。 */
    public String equip(String item, String slotName) {
        if (closed) {
            return "AI 玩家已移除";
        }
        EquipmentSlot slot = equipmentSlot(slotName);
        if (slot == null) {
            return "槽位只能是 head / chest / legs / feet / offhand";
        }
        ItemStack current = bot.getItemBySlot(slot);
        if (item == null || item.isBlank()) {
            if (current.isEmpty()) {
                return "这个槽位本来就是空的";
            }
            String name = itemId(current);
            bot.setItemSlot(slot, ItemStack.EMPTY);
            if (!bot.getInventory().add(current)) {
                dropStack(current);
            }
            return "已卸下 " + name;
        }
        ItemStack found = findItem(item);
        if (found.isEmpty()) {
            return "背包里没有 " + item;
        }
        if (!current.isEmpty() && current.getItem() == found.getItem()) {
            return "已经装备着 " + itemId(current);
        }
        ItemStack toEquip = found.split(1);
        bot.setItemSlot(slot, toEquip);
        if (!current.isEmpty() && !bot.getInventory().add(current)) {
            dropStack(current);
        }
        return "已装备 " + itemId(toEquip) + " 到 " + slotName;
    }

    public CompletableFuture<String> eat() {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        if (bot.getFoodData().getFoodLevel() >= 20) {
            return CompletableFuture.completedFuture("现在不饿（饱食度 20/20）");
        }
        if (eatFuture != null) {
            return failed("已经在吃了");
        }
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty() || stack.getItem().getFoodProperties() == null) {
                continue;
            }
            eatStack = stack;
            eatTicks = EAT_TICKS;
            eatFuture = new CompletableFuture<>();
            return eatFuture;
        }
        return CompletableFuture.completedFuture("背包里没有能吃的");
    }

    /** 原版吃东西要 1.6 秒，这里也老老实实等完再回血。 */
    private void tickEat() {
        if (eatFuture == null) {
            return;
        }
        if (eatStack.isEmpty() || eatStack.getItem().getFoodProperties() == null) {
            finishEat("手上的食物没了，吃不成");
            return;
        }
        eatTicks--;
        if (eatTicks % 8 == 0) {
            bot.swing(InteractionHand.MAIN_HAND);
        }
        if (eatTicks > 0) {
            return;
        }
        FoodProperties food = eatStack.getItem().getFoodProperties();
        String name = itemId(eatStack);
        eatStack.shrink(1);
        bot.getFoodData().eat(food.getNutrition(), food.getSaturationModifier());
        finishEat("吃了 " + name + "，饱食度 " + bot.getFoodData().getFoodLevel() + "/20");
    }

    private void finishEat(String message) {
        if (eatFuture != null) {
            eatFuture.complete(message);
            eatFuture = null;
        }
        eatStack = ItemStack.EMPTY;
        eatTicks = 0;
    }

    /** 用主手物品（弓、药水、桶、打火石等），走原版使用逻辑。 */
    public String useItem() {
        if (closed) {
            return "AI 玩家已移除";
        }
        ItemStack stack = bot.getMainHandItem();
        if (stack.isEmpty()) {
            return "主手没有东西";
        }
        String name = itemId(stack);
        Object result = bot.gameMode.useItem(bot, bot.serverLevel(), stack, InteractionHand.MAIN_HAND);
        broadcastPosition();
        return "使用了 " + name + "，结果 " + result;
    }

    public String selectSlot(int slot) {
        if (closed) {
            return "AI 玩家已移除";
        }
        int index = Math.max(0, Math.min(8, slot));
        bot.getInventory().selected = index;
        return "已切到第 " + index + " 格，手持 " + itemId(bot.getMainHandItem());
    }

    /** 看看周围有哪些活物（玩家、动物、怪物），给自主决策用。 */
    public String scanEntities(int radius) {
        if (closed) {
            return "AI 玩家已移除";
        }
        int r = Math.max(1, Math.min(32, radius));
        ServerLevel level = bot.serverLevel();
        List<LivingEntity> entities = level.getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(r),
                entity -> entity != bot && entity.isAlive() && !entity.isSpectator());
        entities.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        if (entities.isEmpty()) {
            return "半径 " + r + " 内没有活物";
        }
        StringBuilder sb = new StringBuilder("半径 ").append(r + " 内的活物：");
        int limit = Math.min(20, entities.size());
        for (int i = 0; i < limit; i++) {
            LivingEntity entity = entities.get(i);
            sb.append("\n- [").append(kindOf(entity)).append("] ").append(shortType(entity.getType()))
                    .append(" 距 ").append(fmt(Math.sqrt(entity.distanceToSqr(bot)))).append(" 格，生命 ")
                    .append(fmt(entity.getHealth())).append("/").append(fmt(entity.getMaxHealth()));
            if (entity instanceof Mob mob && mob.getTarget() == bot) {
                sb.append("，正在攻击你");
            }
            sb.append(" @ (").append(entity.getBlockX()).append(", ").append(entity.getBlockY())
                    .append(", ").append(entity.getBlockZ()).append(")");
        }
        if (entities.size() > limit) {
            sb.append("\n……还有 ").append(entities.size() - limit).append(" 个");
        }
        return sb.toString();
    }

    /** 敌对 / 中立 / 玩家 / 友好。原版 Enemy 标记的是会主动打的怪（含僵尸猪灵这类）。 */
    private static String kindOf(LivingEntity entity) {
        if (entity instanceof ServerPlayer) {
            return "玩家";
        }
        if (entity instanceof Enemy) {
            return "敌对";
        }
        if (entity instanceof NeutralMob) {
            return "中立";
        }
        return "友好";
    }

    /** 每轮都注入的附近情况，短的，够模型判断要不要先跑/先打。 */
    private String nearbySummary() {
        List<LivingEntity> entities = bot.serverLevel().getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(16),
                entity -> entity != bot && entity.isAlive() && !entity.isSpectator());
        if (entities.isEmpty()) {
            return "附近 16 格：没有活物";
        }
        entities.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, List<String>> samples = new LinkedHashMap<>();
        for (String kind : List.of("敌对", "中立", "玩家", "友好")) {
            counts.put(kind, 0);
            samples.put(kind, new ArrayList<>());
        }
        for (LivingEntity entity : entities) {
            String kind = kindOf(entity);
            counts.merge(kind, 1, Integer::sum);
            List<String> sample = samples.get(kind);
            if (sample == null || sample.size() >= 4) {
                continue;
            }
            StringBuilder item = new StringBuilder(shortType(entity.getType()))
                    .append(fmt(Math.sqrt(entity.distanceToSqr(bot)))).append("格");
            if (entity instanceof ServerPlayer player) {
                item.append("@(").append(player.getBlockX()).append(",").append(player.getBlockY())
                        .append(",").append(player.getBlockZ()).append(") 血 ").append(fmt(player.getHealth()));
            }
            if (entity instanceof Mob mob && mob.getTarget() == bot) {
                item.append("·正打你");
            }
            sample.add(item.toString());
        }
        StringBuilder sb = new StringBuilder("附近 16 格：");
        boolean any = false;
        for (String kind : counts.keySet()) {
            int count = counts.get(kind);
            if (count == 0) {
                continue;
            }
            if (any) {
                sb.append("；");
            }
            any = true;
            sb.append(kind).append(' ').append(count).append("（")
                    .append(String.join("、", samples.get(kind)));
            if (count > samples.get(kind).size()) {
                sb.append("……");
            }
            sb.append("）");
        }
        return any ? sb.toString() : "附近 16 格：没有活物";
    }

    private static String shortType(net.minecraft.world.entity.EntityType<?> type) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(type).toString().replace("minecraft:", "");
    }

    private void dropStack(ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }
        bot.serverLevel().addFreshEntity(new ItemEntity(bot.serverLevel(), bot.getX(), bot.getEyeY() - 0.2,
                bot.getZ(), stack));
    }

    private static EquipmentSlot equipmentSlot(String name) {
        if (name == null) {
            return null;
        }
        return switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "head", "helmet" -> EquipmentSlot.HEAD;
            case "chest", "chestplate" -> EquipmentSlot.CHEST;
            case "legs", "leggings" -> EquipmentSlot.LEGS;
            case "feet", "boots" -> EquipmentSlot.FEET;
            case "offhand" -> EquipmentSlot.OFFHAND;
            default -> null;
        };
    }

    // ------------------------------------------------------------------
    // 查询 / 交互：方块、玩家、容器、合成、生存动作
    // ------------------------------------------------------------------

    public String blockInfo(int x, int y, int z) {
        if (closed) {
            return "AI 玩家已移除";
        }
        ServerLevel level = bot.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level.getBlockState(pos);
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        StringBuilder sb = new StringBuilder(id).append(" @ (").append(x).append(", ")
                .append(y).append(", ").append(z).append(")");
        if (state.isAir()) {
            sb.append("，是空气");
        } else {
            sb.append("，硬度 ").append(fmt(state.getDestroySpeed(level, pos)));
            if (!state.getFluidState().isEmpty()) {
                sb.append("，有流体");
            }
            if (level.getBlockEntity(pos) instanceof Container container) {
                sb.append("，是个容器（").append(container.getContainerSize()).append(" 格）");
            }
        }
        sb.append("，距你 ").append(fmt(Math.sqrt(pos.distSqr(bot.blockPosition())))).append(" 格，")
                .append(hasLineOfSight(bot.getEyePosition(), pos) ? "视线能到" : "被挡住看不见");
        return sb.toString();
    }

    public String listPlayers() {
        StringBuilder sb = new StringBuilder("在线玩家：");
        boolean any = false;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player == bot) {
                continue;
            }
            any = true;
            sb.append("\n- ").append(player.getName().getString())
                    .append(" @ (").append(player.getBlockX()).append(", ").append(player.getBlockY())
                    .append(", ").append(player.getBlockZ()).append(") · ")
                    .append(player.level().dimension().location().getPath())
                    .append("，生命 ").append(fmt(player.getHealth())).append("/")
                    .append(fmt(player.getMaxHealth()));
            if (player.level() == bot.serverLevel()) {
                sb.append("，距你 ").append(fmt(Math.sqrt(player.distanceToSqr(bot)))).append(" 格");
            } else {
                sb.append("，不在同一维度");
            }
        }
        return any ? sb.toString() : "服务器里只有你一个";
    }

    /** 走到玩家旁边；远了就一段一段走，每次重新读玩家位置。 */
    public CompletableFuture<String> goToPlayer(String name) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        ServerPlayer target = findPlayer(name);
        if (target == null) {
            return failed("没找到玩家「" + name + "」。在线：" + playerNames());
        }
        return goToPlayerStep(target, 0);
    }

    private CompletableFuture<String> goToPlayerStep(ServerPlayer target, int hops) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        if (target.isRemoved() || server.getPlayerList().getPlayer(target.getUUID()) == null) {
            return failed("玩家下线了");
        }
        if (target.level() != bot.serverLevel()) {
            return failed("玩家在 " + target.level().dimension().location().getPath()
                    + "，和你不在同一个维度，走不过去");
        }
        if (hops > 24) {
            return failed("走了 24 段还没到，玩家可能一直在跑；先别追了");
        }
        double distance = Math.sqrt(bot.distanceToSqr(target));
        if (distance <= 3.5) {
            return CompletableFuture.completedFuture("已经到 " + target.getName().getString()
                    + " 旁边了（距 " + fmt(distance) + " 格）");
        }
        BlockPos goal = target.blockPosition();
        if (distance <= 44) {
            return moveTo(goal.getX(), goal.getY(), goal.getZ()).thenCompose(message ->
                    CompletableFuture.completedFuture(message + "（距玩家 " + fmt(Math.sqrt(bot.distanceToSqr(target))) + " 格）"));
        }
        BlockPos hop = hopToward(goal, 40);
        if (hop == null) {
            return failed("找不到朝玩家方向的落脚点；先 scan_blocks 看看周围，或者让玩家往你这边走");
        }
        return moveTo(hop.getX(), hop.getY(), hop.getZ()).thenCompose(message -> {
            if (closed) {
                return failed("AI 玩家已移除");
            }
            return goToPlayerStep(target, hops + 1);
        });
    }

    /** 按坐标走；超过一次寻路距离就分几段。 */
    public CompletableFuture<String> goToBlock(int x, int y, int z) {
        return goToBlockStep(new BlockPos(x, y, z), 0);
    }

    private CompletableFuture<String> goToBlockStep(BlockPos goal, int hops) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        if (hops > 24) {
            return failed("走了 24 段还没到，先停一下");
        }
        double distance = Math.sqrt(bot.blockPosition().distSqr(goal));
        if (distance <= 44) {
            return moveTo(goal.getX(), goal.getY(), goal.getZ());
        }
        BlockPos hop = hopToward(goal, 40);
        if (hop == null) {
            return failed("找不到朝目标方向的落脚点，先 scan_blocks 看看");
        }
        return moveTo(hop.getX(), hop.getY(), hop.getZ()).thenCompose(message ->
                goToBlockStep(goal, hops + 1));
    }

    /** 往目标方向找一个能站的落脚点，最多 maxDistance 格。 */
    private BlockPos hopToward(BlockPos goal, int maxDistance) {
        BlockPos origin = bot.blockPosition();
        double dx = goal.getX() - origin.getX();
        double dz = goal.getZ() - origin.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length < 1.0E-3) {
            return origin;
        }
        List<BlockPos> candidates = new ArrayList<>();
        for (double distance = Math.min(maxDistance, length); distance >= 6; distance -= 3) {
            int x = origin.getX() + (int) Math.round(dx / length * distance);
            int z = origin.getZ() + (int) Math.round(dz / length * distance);
            for (int dy = 0; dy <= 8; dy++) {
                for (int sign = 1; sign >= -1; sign -= 2) {
                    if (dy == 0 && sign < 0) {
                        continue;
                    }
                    BlockPos candidate = new BlockPos(x, origin.getY() + dy * sign, z);
                    if (isWalkable(candidate)) {
                        candidates.add(candidate);
                    }
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(pos -> pos.distSqr(goal)));
        // 寻路是主线程上的重活，只验证离目标最近的几个，别一次跑上百次
        for (int i = 0; i < Math.min(6, candidates.size()); i++) {
            BlockPos candidate = candidates.get(i);
            if (findPath(origin, candidate) != null) {
                return candidate;
            }
        }
        return null;
    }

    private ServerPlayer findPlayer(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String wanted = name.trim();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player != bot && player.getName().getString().equalsIgnoreCase(wanted)) {
                return player;
            }
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player != bot && player.getName().getString().toLowerCase(Locale.ROOT)
                    .contains(wanted.toLowerCase(Locale.ROOT))) {
                return player;
            }
        }
        return null;
    }

    private String playerNames() {
        List<String> names = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player != bot) {
                names.add(player.getName().getString());
            }
        }
        return names.isEmpty() ? "无" : String.join("、", names);
    }

    public String lookAtPlayer(String name) {
        ServerPlayer target = findPlayer(name);
        if (target == null) {
            return "没找到玩家「" + name + "」。在线：" + playerNames();
        }
        if (target.level() != bot.serverLevel()) {
            return "玩家在另一个维度，看不见";
        }
        face(target.getX(), target.getEyeY(), target.getZ());
        broadcastPosition();
        return "已看向 " + target.getName().getString();
    }

    public String countItem(String item) {
        if (item == null || item.isBlank()) {
            return "要给一个物品 id";
        }
        String id = normalize(item);
        int total = 0;
        int stacks = 0;
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id)) {
                total += stack.getCount();
                stacks++;
            }
        }
        return "背包里有 " + total + " 个 " + id + "（" + stacks + " 组）。手持："
                + itemId(bot.getMainHandItem());
    }

    /** 背包摘要：快捷栏/护甲之外，合并同类物品，最多列 12 种。 */
    public String inventorySummary() {
        Inventory inventory = bot.getInventory();
        int used = 0;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            used++;
            counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().replace("minecraft:", ""),
                    stack.getCount(), Integer::sum);
        }
        StringBuilder sb = new StringBuilder("背包 ").append(used).append("/36：");
        if (counts.isEmpty()) {
            sb.append("空");
        } else {
            int shown = 0;
            for (Map.Entry<String, Integer> entry : counts.entrySet()) {
                if (shown > 0) {
                    sb.append("、");
                }
                sb.append(entry.getKey());
                if (entry.getValue() > 1) {
                    sb.append("x").append(entry.getValue());
                }
                if (++shown >= 12) {
                    sb.append("……");
                    break;
                }
            }
        }
        sb.append("；选中第 ").append(inventory.selected).append(" 格（")
                .append(itemId(inventory.getItem(inventory.selected))).append("）");
        return sb.toString();
    }

    public String equipment() {
        StringBuilder sb = new StringBuilder("装备：头 ").append(itemId(bot.getItemBySlot(EquipmentSlot.HEAD)))
                .append("，胸 ").append(itemId(bot.getItemBySlot(EquipmentSlot.CHEST)))
                .append("，腿 ").append(itemId(bot.getItemBySlot(EquipmentSlot.LEGS)))
                .append("，脚 ").append(itemId(bot.getItemBySlot(EquipmentSlot.FEET)))
                .append("，副手 ").append(itemId(bot.getItemBySlot(EquipmentSlot.OFFHAND)))
                .append("，主手 ").append(itemId(bot.getMainHandItem()));
        return sb.toString();
    }

    /** 自动把背包里最好的护甲换上（按材质分级，附魔不比较）。 */
    public String equipBestArmor() {
        String[][] slots = {{"head", "_helmet"}, {"chest", "_chestplate"}, {"legs", "_leggings"}, {"feet", "_boots"}};
        StringBuilder log = new StringBuilder();
        Inventory inventory = bot.getInventory();
        for (String[] pair : slots) {
            String bestId = null;
            int bestTier = -1;
            for (int i = 0; i < 36; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack.isEmpty()) {
                    continue;
                }
                String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                if (!id.endsWith(pair[1])) {
                    continue;
                }
                int tier = armorTier(id);
                if (tier > bestTier) {
                    bestTier = tier;
                    bestId = id;
                }
            }
            if (bestId != null) {
                String result = equip(bestId, pair[0]);
                log.append(log.isEmpty() ? "" : "；").append(result);
            }
        }
        return log.isEmpty() ? "背包里没有能换的护甲" : log.toString();
    }

    private static int armorTier(String id) {
        if (id.contains("netherite")) return 7;
        if (id.contains("diamond")) return 6;
        if (id.contains("iron")) return 5;
        if (id.contains("chainmail")) return 4;
        if (id.contains("turtle")) return 4;
        if (id.contains("golden")) return 3;
        if (id.contains("leather")) return 2;
        return 1;
    }

    /** 从最近的敌对生物身边跑开。 */
    public CompletableFuture<String> flee() {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        ServerLevel level = bot.serverLevel();
        List<LivingEntity> threats = level.getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(16),
                entity -> entity != bot && entity.isAlive() && entity instanceof Enemy
                        && entity.distanceToSqr(bot) <= 16 * 16);
        if (threats.isEmpty()) {
            return CompletableFuture.completedFuture("附近没有敌对生物，不用跑");
        }
        threats.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        LivingEntity threat = threats.get(0);
        Vec3 away = bot.position().subtract(threat.position());
        double length = Math.sqrt(away.x * away.x + away.z * away.z);
        if (length < 1.0E-3) {
            away = new Vec3(1, 0, 0);
            length = 1;
        }
        BlockPos origin = bot.blockPosition();
        for (double distance = 18; distance >= 8; distance -= 2) {
            int x = origin.getX() + (int) Math.round(away.x / length * distance);
            int z = origin.getZ() + (int) Math.round(away.z / length * distance);
            for (int dy = 0; dy <= 6; dy++) {
                for (int sign = 1; sign >= -1; sign -= 2) {
                    if (dy == 0 && sign < 0) {
                        continue;
                    }
                    BlockPos candidate = new BlockPos(x, origin.getY() + dy * sign, z);
                    if (isWalkable(candidate) && findPath(origin, candidate) != null) {
                        return moveTo(candidate.getX(), candidate.getY(), candidate.getZ())
                                .thenApply(message -> message + "（躲开 " + threat.getName().getString() + "）");
                    }
                }
            }
        }
        return failed("周围没有能跑的方向；先 pillar_up 垫高或者打回去");
    }

    public String jump() {
        if (closed) {
            return "AI 玩家已移除";
        }
        if (!bot.onGround()) {
            return "现在在空中，跳不了";
        }
        bot.jumpFromGround();
        return "跳了一下";
    }

    /** 垫柱子：跳起来把方块放到脚底下，一格一格往上。 */
    public CompletableFuture<String> pillarUp(int count) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        ItemStack hand = bot.getMainHandItem();
        if (!(hand.getItem() instanceof BlockItem)) {
            return failed("主手要拿方块（先用 select_slot 切到方块那格）");
        }
        int want = Math.max(1, Math.min(16, count));
        CompletableFuture<String> future = new CompletableFuture<>();
        pillarStep(future, want, 0);
        return future;
    }

    private void pillarStep(CompletableFuture<String> future, int remaining, int placed) {
        if (future.isDone()) {
            return;
        }
        if (closed) {
            future.complete("AI 玩家已移除，垫了 " + placed + " 格");
            return;
        }
        if (remaining <= 0) {
            future.complete("垫高了 " + placed + " 格");
            return;
        }
        if (!bot.onGround()) {
            delay(3).whenComplete((ignored, error) -> pillarStep(future, remaining, placed));
            return;
        }
        if (!(bot.getMainHandItem().getItem() instanceof BlockItem)) {
            future.complete("方块用完了，垫了 " + placed + " 格");
            return;
        }
        bot.jumpFromGround();
        delay(5).whenComplete((ignored, error) -> {
            if (future.isDone()) {
                return;
            }
            BlockPos under = bot.blockPosition().below();
            String result = place(under.getX(), under.getY(), under.getZ(), null);
            if (result.startsWith("已放置")) {
                delay(4).whenComplete((v, e) -> pillarStep(future, remaining - 1, placed + 1));
            } else {
                future.complete("垫高失败（第 " + (placed + 1) + " 格）：" + result);
            }
        });
    }

    /** 往下挖一条竖井，一次最多 8 格；脚下是岩浆会停下。 */
    public CompletableFuture<String> digDown(int blocks) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        digStep(future, Math.max(1, Math.min(8, blocks)), 0);
        return future;
    }

    private void digStep(CompletableFuture<String> future, int remaining, int done) {
        if (future.isDone()) {
            return;
        }
        if (closed) {
            future.complete("AI 玩家已移除，挖了 " + done + " 格");
            return;
        }
        if (remaining <= 0) {
            future.complete("往下挖了 " + done + " 格");
            return;
        }
        BlockPos below = bot.blockPosition().below();
        ServerLevel level = bot.serverLevel();
        if (level.getFluidState(below).is(FluidTags.LAVA)) {
            future.complete("脚下是岩浆，停了（挖了 " + done + " 格）");
            return;
        }
        if (level.getBlockState(below).isAir()) {
            delay(10).whenComplete((ignored, error) -> digStep(future, remaining - 1, done));
            return;
        }
        mine(below).whenComplete((message, error) -> {
            if (error != null) {
                future.complete("挖到第 " + (done + 1) + " 格失败：" + rootMessage(error));
                return;
            }
            delay(12).whenComplete((ignored, delayError) -> digStep(future, remaining - 1, done + 1));
        });
    }

    /** 右键一个方块（开门、按钮、拉杆、工作台等）。 */
    public String useBlock(int x, int y, int z) {
        if (closed) {
            return "AI 玩家已移除";
        }
        BlockPos pos = new BlockPos(x, y, z);
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > 5.0 * 5.0) {
            return "离太远了，先走到方块旁边";
        }
        BlockState state = bot.serverLevel().getBlockState(pos);
        if (state.isAir()) {
            return "那里是空气";
        }
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        InteractionResult result = bot.gameMode.useItemOn(bot, bot.serverLevel(), bot.getMainHandItem(),
                InteractionHand.MAIN_HAND, hit);
        broadcastPosition();
        return "右键了 " + id + "，结果 " + result;
    }

    // ------------------------------------------------------------------
    // 容器：不用打开界面也能看/拿/放
    // ------------------------------------------------------------------

    private Container containerAt(int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > 5.0 * 5.0) {
            return null;
        }
        if (!hasLineOfSight(bot.getEyePosition(), pos)) {
            return null;
        }
        return bot.serverLevel().getBlockEntity(pos) instanceof Container container ? container : null;
    }

    public String containerRead(int x, int y, int z) {
        if (closed) {
            return "AI 玩家已移除";
        }
        Container container = containerAt(x, y, z);
        if (container == null) {
            return "(" + x + ", " + y + ", " + z + ") 不是伸手够得着的容器（箱子/木桶/熔炉/漏斗等），或者被挡住了";
        }
        StringBuilder sb = new StringBuilder("容器 (").append(x).append(", ").append(y).append(", ")
                .append(z).append(") 共 ").append(container.getContainerSize()).append(" 格：");
        boolean any = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            any = true;
            sb.append("\n- [").append(i).append("] ").append(BuiltInRegistries.ITEM.getKey(stack.getItem()))
                    .append(" x").append(stack.getCount());
        }
        if (!any) {
            sb.append("\n（空的）");
        }
        return sb.toString();
    }

    public String containerTake(int x, int y, int z, String item, int count) {
        if (closed) {
            return "AI 玩家已移除";
        }
        Container container = containerAt(x, y, z);
        if (container == null) {
            return "够不着那个容器，或者被挡住了";
        }
        if (item == null || item.isBlank()) {
            return "要给一个物品 id";
        }
        String id = normalize(item);
        int remaining = count <= 0 ? 64 : Math.max(1, Math.min(256, count));
        int taken = 0;
        for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || !BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id)) {
                continue;
            }
            int amount = Math.min(remaining, stack.getCount());
            ItemStack removed = container.removeItem(i, amount);
            int moved = removed.getCount();
            if (!bot.getInventory().add(removed) && !removed.isEmpty()) {
                dropStack(removed);
            }
            taken += moved;
            remaining -= moved;
        }
        container.setChanged();
        if (taken == 0) {
            return "容器里没有 " + id + "。先 container_read 看看里面有什么";
        }
        return "从容器取出 " + taken + " 个 " + id + "（背包现在 " + countInInventory(id) + " 个）";
    }

    public String containerPut(int x, int y, int z, String item, int count) {
        if (closed) {
            return "AI 玩家已移除";
        }
        Container container = containerAt(x, y, z);
        if (container == null) {
            return "够不着那个容器，或者被挡住了";
        }
        ItemStack source = findItem(item);
        if (source.isEmpty()) {
            return item == null || item.isBlank() ? "主手没有东西" : "背包里没有 " + item;
        }
        int remaining = count <= 0 ? source.getCount() : Math.min(count, source.getCount());
        int moved = 0;
        // 先并进已有的同类堆
        for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || stack.getItem() != source.getItem()) {
                continue;
            }
            int max = Math.min(container.getMaxStackSize(), stack.getMaxStackSize());
            int amount = Math.min(remaining, max - stack.getCount());
            if (amount <= 0) {
                continue;
            }
            stack.grow(amount);
            container.setItem(i, stack);
            remaining -= amount;
            moved += amount;
        }
        // 再找空格
        for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = container.getItem(i);
            if (!stack.isEmpty()) {
                continue;
            }
            int amount = Math.min(remaining, source.getMaxStackSize());
            ItemStack copy = source.copy();
            copy.setCount(amount);
            container.setItem(i, copy);
            remaining -= amount;
            moved += amount;
        }
        source.shrink(moved);
        container.setChanged();
        if (moved == 0) {
            return "容器满了，一点都没放进去";
        }
        return "放进容器 " + moved + " 个" + (item == null || item.isBlank() ? "手上的物品" : item)
                + (remaining > 0 ? "（只放了一部分）" : "");
    }

    private int countInInventory(String id) {
        int total = 0;
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    // ------------------------------------------------------------------
    // 合成（需要附近有工作台）
    // ------------------------------------------------------------------

    public String craft(String item, int count) {
        if (closed) {
            return "AI 玩家已移除";
        }
        if (item == null || item.isBlank()) {
            return "要给一个物品 id";
        }
        String id = normalize(item);
        Item target = BuiltInRegistries.ITEM.getOptional(new ResourceLocation(id)).orElse(null);
        if (target == null) {
            return "没有这个物品：" + item;
        }
        boolean hasTable = findVisibleBlock("minecraft:crafting_table", 5) != null;
        List<CraftingRecipe> recipes = recipesFor(target);
        int want = Math.max(1, Math.min(64, count));
        int made = 0;
        int rounds = 0;
        String failure = "";
        while (want > 0 && rounds++ < 64) {
            CraftOutcome outcome = craftOnce(target, hasTable, recipes);
            if (outcome == null || !outcome.ok) {
                failure = outcome == null ? "" : outcome.message;
                break;
            }
            give(outcome.output);
            made += outcome.output.getCount();
            want -= outcome.output.getCount();
        }
        if (made == 0) {
            String hint = hasTable ? "" : "（2x2 的小配方不用工作台；3x3 配方需要附近有看得见的工作台）";
            return "合成失败：" + (failure.isBlank() ? "材料不够，或者这个物品不能用工作台合成" : failure) + hint;
        }
        return "合成了 " + made + " 个 " + id + "（背包现在 " + countInInventory(id) + " 个）";
    }

    /** 能产出目标物品的配方；一次合成里只筛一遍，别每一轮都扫全表。 */
    private List<CraftingRecipe> recipesFor(Item target) {
        List<CraftingRecipe> result = new ArrayList<>();
        for (CraftingRecipe recipe : server.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)) {
            if (recipe.isSpecial()) {
                continue;
            }
            ItemStack out = recipe.getResultItem(server.registryAccess());
            if (!out.isEmpty() && out.getItem() == target) {
                result.add(recipe);
            }
        }
        return result;
    }

    private CraftOutcome craftOnce(Item target, boolean hasTable, List<CraftingRecipe> recipes) {
        Inventory inventory = bot.getInventory();
        String fallback = "";
        for (CraftingRecipe recipe : recipes) {
            NonNullList<Ingredient> ingredients = recipe.getIngredients();
            List<Ingredient> list = new ArrayList<>(ingredients);
            if (!hasTable) {
                // 2x2 手工配方：木板、木棍、工作台、火把等
                if (!recipe.canCraftInDimensions(2, 2)) {
                    continue;
                }
                List<Ingredient> small = new ArrayList<>();
                for (Ingredient ingredient : list) {
                    if (ingredient != null && !ingredient.isEmpty()) {
                        small.add(ingredient);
                    }
                }
                if (!small.isEmpty() && small.size() <= 4) {
                    CraftOutcome outcome = trySmall(inventory, recipe, small, target);
                    if (outcome.ok) {
                        return outcome;
                    }
                    if (!outcome.message.isBlank()) {
                        fallback = outcome.message;
                    }
                }
                continue;
            }
            if (!recipe.canCraftInDimensions(3, 3)) {
                continue;
            }
            List<Integer> mapping = new ArrayList<>(9);
            for (int i = 0; i < 9; i++) {
                mapping.add(-1);
            }
            if (recipe instanceof ShapedRecipe shaped) {
                int width = Math.max(1, shaped.getWidth());
                for (int i = 0; i < list.size() && i < 9; i++) {
                    int slot = (i / width) * 3 + (i % width);
                    if (slot < 9) {
                        mapping.set(slot, i);
                    }
                }
            } else {
                for (int i = 0; i < list.size() && i < 9; i++) {
                    mapping.set(i, i);
                }
            }
            CraftOutcome outcome = tryCraft(inventory, recipe, list, mapping, target);
            if (outcome.ok) {
                return outcome;
            }
            if (!outcome.message.isBlank()) {
                fallback = outcome.message;
            }
        }
        return new CraftOutcome(false, ItemStack.EMPTY, fallback);
    }

    private CraftOutcome tryCraft(Inventory inventory, CraftingRecipe recipe, List<Ingredient> ingredients,
                                  List<Integer> mapping, Item target) {
        int[] used = new int[36];
        List<ItemStack> gridItems = new ArrayList<>(9);
        for (int i = 0; i < 9; i++) {
            gridItems.add(ItemStack.EMPTY);
        }
        int placed = 0;
        for (int slot = 0; slot < 9; slot++) {
            int index = mapping.get(slot);
            if (index < 0 || index >= ingredients.size()) {
                continue;
            }
            Ingredient ingredient = ingredients.get(index);
            if (ingredient == null || ingredient.isEmpty()) {
                continue;
            }
            int source = -1;
            for (int i = 0; i < 36; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack.isEmpty() || used[i] >= stack.getCount()) {
                    continue;
                }
                if (ingredient.test(stack)) {
                    source = i;
                    break;
                }
            }
            if (source < 0) {
                return new CraftOutcome(false, ItemStack.EMPTY, "材料不够：" + ingredientName(ingredient));
            }
            used[source]++;
            ItemStack one = inventory.getItem(source).copy();
            one.setCount(1);
            gridItems.set(slot, one);
            placed++;
        }
        if (placed == 0) {
            return new CraftOutcome(false, ItemStack.EMPTY, "");
        }
        Grid grid = new Grid(gridItems, 3, 3);
        if (!recipe.matches(grid, bot.serverLevel())) {
            return new CraftOutcome(false, ItemStack.EMPTY, "");
        }
        ItemStack output = recipe.assemble(grid, server.registryAccess());
        if (output.isEmpty() || output.getItem() != target) {
            return new CraftOutcome(false, ItemStack.EMPTY, "");
        }
        for (int i = 0; i < used.length; i++) {
            if (used[i] > 0) {
                inventory.getItem(i).shrink(used[i]);
            }
        }
        for (ItemStack remainder : recipe.getRemainingItems(grid)) {
            if (!remainder.isEmpty()) {
                give(remainder);
            }
        }
        return new CraftOutcome(true, output, "");
    }

    /** 2x2 手工合成：不知道配方形状就枚举材料在 4 格里的摆放，总能撞对。 */
    private CraftOutcome trySmall(Inventory inventory, CraftingRecipe recipe, List<Ingredient> ingredients,
                                 Item target) {
        int[] used = new int[36];
        List<ItemStack> gridItems = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            gridItems.add(ItemStack.EMPTY);
        }
        return placeSmall(inventory, recipe, ingredients, target, used, gridItems, 0, new boolean[4]);
    }

    private CraftOutcome placeSmall(Inventory inventory, CraftingRecipe recipe, List<Ingredient> ingredients,
                                    Item target, int[] used, List<ItemStack> gridItems, int depth,
                                    boolean[] taken) {
        if (depth >= ingredients.size()) {
            Grid grid = new Grid(gridItems, 2, 2);
            if (!recipe.matches(grid, bot.serverLevel())) {
                return new CraftOutcome(false, ItemStack.EMPTY, "");
            }
            ItemStack output = recipe.assemble(grid, server.registryAccess());
            if (output.isEmpty() || output.getItem() != target) {
                return new CraftOutcome(false, ItemStack.EMPTY, "");
            }
            for (int i = 0; i < used.length; i++) {
                if (used[i] > 0) {
                    inventory.getItem(i).shrink(used[i]);
                }
            }
            for (ItemStack remainder : recipe.getRemainingItems(grid)) {
                if (!remainder.isEmpty()) {
                    give(remainder);
                }
            }
            return new CraftOutcome(true, output, "");
        }
        Ingredient ingredient = ingredients.get(depth);
        int source = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty() || used[i] >= stack.getCount()) {
                continue;
            }
            if (ingredient.test(stack)) {
                source = i;
                break;
            }
        }
        if (source < 0) {
            return new CraftOutcome(false, ItemStack.EMPTY, "材料不够：" + ingredientName(ingredient));
        }
        for (int pos = 0; pos < 4; pos++) {
            if (taken[pos]) {
                continue;
            }
            used[source]++;
            taken[pos] = true;
            ItemStack one = inventory.getItem(source).copy();
            one.setCount(1);
            gridItems.set(pos, one);
            CraftOutcome result = placeSmall(inventory, recipe, ingredients, target, used, gridItems,
                    depth + 1, taken);
            if (result.ok) {
                return result;
            }
            gridItems.set(pos, ItemStack.EMPTY);
            taken[pos] = false;
            used[source]--;
        }
        return new CraftOutcome(false, ItemStack.EMPTY, "");
    }

    private static String ingredientName(Ingredient ingredient) {
        ItemStack[] items = ingredient.getItems();
        if (items.length == 0) {
            return "某种材料";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, items.length); i++) {
            if (i > 0) {
                sb.append(" / ");
            }
            sb.append(BuiltInRegistries.ITEM.getKey(items[i].getItem()));
        }
        return sb.toString();
    }

    /** 1.20.1 的合成需要一个 CraftingContainer；这里做个只有 2x2 / 3x3 格子的轻量实现。 */
    private static final class Grid implements CraftingContainer {
        private final List<ItemStack> items;
        private final int width;
        private final int height;

        private Grid(List<ItemStack> items, int width, int height) {
            this.items = items;
            this.width = width;
            this.height = height;
        }

        @Override
        public int getWidth() {
            return width;
        }

        @Override
        public int getHeight() {
            return height;
        }

        @Override
        public List<ItemStack> getItems() {
            return items;
        }

        @Override
        public int getContainerSize() {
            return items.size();
        }

        @Override
        public boolean isEmpty() {
            for (ItemStack stack : items) {
                if (!stack.isEmpty()) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public ItemStack getItem(int slot) {
            return items.get(slot);
        }

        @Override
        public ItemStack removeItem(int slot, int amount) {
            return ContainerHelper.removeItem(items, slot, amount);
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            ItemStack stack = items.get(slot);
            items.set(slot, ItemStack.EMPTY);
            return stack;
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            items.set(slot, stack);
        }

        @Override
        public void setChanged() {
        }

        @Override
        public boolean stillValid(Player player) {
            return true;
        }

        @Override
        public void clearContent() {
            for (int i = 0; i < items.size(); i++) {
                items.set(i, ItemStack.EMPTY);
            }
        }

        @Override
        public void fillStackedContents(StackedContents contents) {
            for (ItemStack stack : items) {
                if (!stack.isEmpty()) {
                    contents.accountStack(stack);
                }
            }
        }
    }

    private record CraftOutcome(boolean ok, ItemStack output, String message) {
    }

    /** 睡床跳过夜晚。 */
    public String sleep() {
        if (closed) {
            return "AI 玩家已移除";
        }
        long dayTime = bot.serverLevel().getDayTime();
        long timeOfDay = (dayTime % 24000L + 24000L) % 24000L;
        if (timeOfDay < 12542L) {
            return "现在还是白天，睡不了；等天黑了再睡";
        }
        ServerLevel level = bot.serverLevel();
        BlockPos center = bot.blockPosition();
        BlockPos bed = null;
        double best = Double.MAX_VALUE;
        for (int dx = -8; dx <= 8; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -8; dz <= 8; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    String id = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
                    if (!id.endsWith("_bed")) {
                        continue;
                    }
                    double distance = pos.distSqr(center);
                    if (distance < best && hasLineOfSight(bot.getEyePosition(), pos)) {
                        best = distance;
                        bed = pos;
                    }
                }
            }
        }
        if (bed == null) {
            return "8 格内没有看得见的床";
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(bed)) > 4.5 * 4.5) {
            return "床在 (" + bed.getX() + ", " + bed.getY() + ", " + bed.getZ() + ")，先 move_to 到床边";
        }
        face(Vec3.atCenterOf(bed).x, Vec3.atCenterOf(bed).y, Vec3.atCenterOf(bed).z);
        var sleepResult = bot.startSleepInBed(bed);
        if (sleepResult.left().isPresent()) {
            return "睡不了：" + sleepResult.left().get().getMessage().getString();
        }
        AiPlayerMod.setRespawnPoint(bed, dimensionId());
        return "躺下睡了（" + bed.getX() + ", " + bed.getY() + ", " + bed.getZ() + "），重生点设在这张床边";
    }

    private void give(ItemStack stack) {
        if (!bot.getInventory().add(stack) && !stack.isEmpty()) {
            dropStack(stack);
        }
    }

    // ------------------------------------------------------------------
    // 信息
    // ------------------------------------------------------------------

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 玩家 ").append(bot.getName().getString())
                .append(" @ (").append(fmt(bot.getX())).append(", ").append(fmt(bot.getY())).append(", ").append(fmt(bot.getZ())).append(")")
                .append("，维度 ").append(bot.serverLevel().dimension().location())
                .append("，").append(bot.serverLevel().canSeeSkyFromBelowWater(bot.blockPosition()) ? "露天" : "有遮挡")
                .append("，生命 ").append(fmt(bot.getHealth())).append("/").append(fmt(bot.getMaxHealth()))
                .append("，饱食度 ").append(bot.getFoodData().getFoodLevel()).append("/20")
                .append("，护甲 ").append(bot.getArmorValue())
                .append("，主手 ").append(itemId(bot.getMainHandItem()));
        if (bot.isOnFire()) {
            sb.append("，正在着火");
        }
        if (bot.isInWater()) {
            sb.append("，在水里");
        }
        if (!bot.getActiveEffects().isEmpty()) {
            sb.append("，状态效果：");
            boolean firstEffect = true;
            for (MobEffectInstance effect : bot.getActiveEffects()) {
                if (!firstEffect) {
                    sb.append("、");
                }
                firstEffect = false;
                sb.append(BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect()).toString()
                                .replace("minecraft:", ""))
                        .append(' ').append(effect.getDuration() / 20).append("s");
            }
        }
        long dayTime = bot.serverLevel().getDayTime();
        long day = dayTime / 24000L;
        int clock = (int) ((dayTime % 24000L + 6000L) % 24000L);
        sb.append("，游戏时间 第").append(day + 1).append("天 ")
                .append(String.format(Locale.ROOT, "%02d:%02d", clock / 1000, clock % 1000 * 60 / 1000))
                .append("，现实时间 ").append(LocalDateTime.now().format(CLOCK_FORMAT))
                .append("，朝向 ").append(facing());
        if (bot.serverLevel().isRaining()) {
            sb.append(bot.serverLevel().isThundering() ? "，正在雷雨" : "，正在下雨");
        }
        if (moveFuture != null) {
            sb.append("，正在移动（还剩 ").append(Math.max(0, path.size() - pathIndex)).append(" 格）");
        }
        if (mineFuture != null && minePos != null) {
            sb.append("，正在挖掘 (").append(minePos.getX()).append(", ").append(minePos.getY()).append(", ").append(minePos.getZ()).append(")");
        }
        if (eatFuture != null) {
            sb.append("，正在吃东西");
        }
        List<String> nearby = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player == bot) {
                continue;
            }
            String name = player.getName().getString();
            String pos = " @ (" + player.getBlockX() + ", " + player.getBlockY() + ", " + player.getBlockZ() + ")";
            if (player.level() != bot.serverLevel()) {
                nearby.add(name + " 在 " + player.level().dimension().location().getPath() + pos + "，跟你不在同一个维度");
                continue;
            }
            double distance = Math.sqrt(player.distanceToSqr(bot));
            nearby.add(name + "(" + fmt(distance) + "格)" + pos + "，生命 "
                    + fmt(player.getHealth()) + "/" + fmt(player.getMaxHealth()));
        }
        sb.append("，附近玩家：").append(nearby.isEmpty() ? "无" : String.join("；", nearby));
        sb.append("\n").append(nearbySummary());
        String damage = damageReport();
        if (!damage.isEmpty()) {
            sb.append("\n").append(damage);
        }
        if (reflexNote != null && tickCount - reflexNoteTick < 200) {
            sb.append("\n刚才自己做的：").append(reflexNote);
        }
        sb.append(recentAlerts());
        if (AiConfig.get().statusInventory) {
            sb.append("\n").append(inventorySummary());
            sb.append("\n").append(equipment());
        }
        return sb.toString();
    }

    private String facing() {
        float yaw = bot.getYRot() % 360.0f;
        if (yaw < 0) {
            yaw += 360.0f;
        }
        String direction;
        if (yaw >= 315.0f || yaw < 45.0f) {
            direction = "南";
        } else if (yaw < 135.0f) {
            direction = "西";
        } else if (yaw < 225.0f) {
            direction = "北";
        } else {
            direction = "东";
        }
        float pitch = bot.getXRot();
        String vertical = pitch < -30.0f ? "抬头" : pitch > 30.0f ? "低头" : "平视";
        return direction + "（yaw " + fmt(yaw) + "°, pitch " + fmt(pitch) + "°, " + vertical + "）";
    }

    public String inventory() {
        Inventory inventory = bot.getInventory();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("\n");
            }
            sb.append(i == inventory.selected ? "*" : " ").append(i).append(": ")
                    .append(BuiltInRegistries.ITEM.getKey(stack.getItem())).append(" x").append(stack.getCount());
        }
        return sb.isEmpty() ? "背包是空的" : sb.toString();
    }

    public String scan(int radius, String block) {
        int r = Math.max(1, Math.min(16, radius));
        String filter = block == null || block.isBlank() ? null : normalize(block);
        ServerLevel level = bot.serverLevel();
        BlockPos center = bot.blockPosition();
        Map<String, Integer> counts = new HashMap<>();
        List<BlockPos> interactables = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    if (filter != null && !id.equals(filter)) {
                        continue;
                    }
                    counts.merge(id, 1, Integer::sum);
                    if (isInteractive(id)) {
                        interactables.add(pos.immutable());
                    }
                }
            }
        }
        if (counts.isEmpty()) {
            return filter == null ? "半径 " + r + " 内没有方块" : "半径 " + r + " 内没有 " + filter;
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder();
        sb.append("半径 ").append(r).append(" 内（统计包含墙后和地下，不代表看得见）：");
        int limit = Math.min(20, entries.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append("，");
            Map.Entry<String, Integer> entry = entries.get(i);
            sb.append(entry.getKey()).append(" x").append(entry.getValue());
        }
        if (entries.size() > limit) {
            sb.append("，……还有 ").append(entries.size() - limit).append(" 种");
        }
        appendInteractables(sb, interactables, center);
        return sb.toString();
    }

    /** 容器/工作台单独列出来，并且只有真的看得见才算「附近有」。 */
    private void appendInteractables(StringBuilder sb, List<BlockPos> blocks, BlockPos center) {
        if (blocks.isEmpty()) {
            return;
        }
        blocks.sort(Comparator.comparingDouble(pos -> pos.distSqr(center)));
        ServerLevel level = bot.serverLevel();
        Vec3 eye = bot.getEyePosition();
        List<String> visible = new ArrayList<>();
        int hidden = 0;
        for (BlockPos pos : blocks) {
            if (!hasLineOfSight(eye, pos)) {
                hidden++;
                continue;
            }
            if (visible.size() < 5) {
                visible.add(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString()
                        .replace("minecraft:", "")
                        + "@(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")，距 "
                        + fmt(Math.sqrt(pos.distSqr(center))) + " 格");
            }
        }
        if (!visible.isEmpty()) {
            sb.append("\n能看见的容器/工作台：").append(String.join("；", visible));
        }
        if (hidden > 0) {
            sb.append("\n还有 ").append(hidden)
                    .append(" 个容器/工作台被墙或地面挡着，看不见也用不上，别把它当成「附近有箱子」");
        }
    }

    private static boolean isInteractive(String id) {
        return INTERACTIVE_BLOCKS.contains(id) || id.endsWith("shulker_box");
    }

    public String findBlock(String block, int radius) {
        if (block == null || block.isBlank()) {
            return "要给一个方块 id";
        }
        String target = normalize(block);
        int r = Math.max(1, Math.min(32, radius));
        ServerLevel level = bot.serverLevel();
        BlockPos center = bot.blockPosition();
        BlockPos nearest = null;
        BlockPos visible = null;
        double nearestDistance = Double.MAX_VALUE;
        double visibleDistance = Double.MAX_VALUE;
        int count = 0;
        int minY = Math.max(level.getMinBuildHeight(), center.getY() - r);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, center.getY() + r);
        for (int x = center.getX() - r; x <= center.getX() + r; x++) {
            for (int z = center.getZ() - r; z <= center.getZ() + r; z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(target)) {
                        continue;
                    }
                    count++;
                    double distance = pos.distSqr(center);
                    if (distance < nearestDistance) {
                        nearestDistance = distance;
                        nearest = pos.immutable();
                    }
                    if (distance < visibleDistance && hasLineOfSight(bot.getEyePosition(), pos)) {
                        visibleDistance = distance;
                        visible = pos.immutable();
                    }
                }
            }
        }
        if (visible != null) {
            return "找到 " + target + " 共 " + count + " 个，最近能看见的在 (" + visible.getX() + ", "
                    + visible.getY() + ", " + visible.getZ() + ")，距你 "
                    + fmt(Math.sqrt(visibleDistance)) + " 格";
        }
        if (nearest == null) {
            return "半径 " + r + " 内没找到 " + target;
        }
        return "找到 " + target + " 共 " + count + " 个，最近在 (" + nearest.getX() + ", "
                + nearest.getY() + ", " + nearest.getZ() + ")，距你 "
                + fmt(Math.sqrt(nearestDistance)) + " 格，但它在墙里/被挡住，得先挖开过去才挖得到";
    }

    // ------------------------------------------------------------------

    private void face(double x, double y, double z) {
        double dx = x - bot.getX();
        double dy = y - bot.getEyeY();
        double dz = z - bot.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.setXRot(pitch);
    }

    /** 物理挪动了（走路、跳跃、击退、下落）才发位置包，站着别刷包。 */
    private void syncIfMoved() {
        double dx = bot.getX() - syncX;
        double dy = bot.getY() - syncY;
        double dz = bot.getZ() - syncZ;
        boolean moved = Double.isNaN(syncX) || dx * dx + dy * dy + dz * dz > 1.0e-4
                || Math.abs(Mth.wrapDegrees(bot.getYRot() - syncYaw)) > 2f;
        if (moved) {
            broadcastPosition();
        }
    }

    private void broadcastPosition() {
        syncX = bot.getX();
        syncY = bot.getY();
        syncZ = bot.getZ();
        syncYaw = bot.getYRot();
        server.getPlayerList().broadcastAll(new ClientboundTeleportEntityPacket(bot));
        server.getPlayerList().broadcastAll(
                new ClientboundRotateHeadPacket(bot, (byte) (bot.getYHeadRot() * 256f / 360f)));
    }

    private ItemStack findItem(String item) {
        if (item == null || item.isBlank()) {
            return bot.getMainHandItem();
        }
        ResourceLocation id = new ResourceLocation(normalize(item));
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(id)) {
                return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    private static String itemId(ItemStack stack) {
        if (stack.isEmpty()) {
            return "空手";
        }
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount();
    }

    private static String normalize(String id) {
        String value = id.trim().toLowerCase(Locale.ROOT);
        return value.contains(":") ? value : "minecraft:" + value;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static CompletableFuture<String> failed(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }

    private record WaitTask(int deadline, int ticks, CompletableFuture<String> future) {
    }

    private record DelayTask(int deadline, CompletableFuture<Void> future) {
    }

    /** 一条周围感知。consumed 表示已经单独叫醒过 AI 了。 */
    private static final class Alert {
        final String text;
        final int tick;
        boolean consumed;

        Alert(String text, int tick) {
            this.text = text;
            this.tick = tick;
        }
    }
}
