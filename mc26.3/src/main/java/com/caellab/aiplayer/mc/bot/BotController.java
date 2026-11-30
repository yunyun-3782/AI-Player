package com.caellab.aiplayer.mc.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 假玩家的“手和脚”。由于没有客户端物理，移动用逐 tick 推移 + 广播传送包，
 * 视觉上就是正常走路（客户端对玩家位置有插值）。
 */
public final class BotController {
    private static final int MAX_PATH_NODES = 6000;
    private static final int MAX_PATH_RADIUS = 48;
    /** 原版生存手长 4.5 格，平方后给 distanceToSqr 用。 */
    private static final double REACH_SQR = 4.5 * 4.5;
    /** 挖之前允许自动走过去的距离上限。 */
    private static final double MINE_APPROACH_SQR = 8.0 * 8.0;
    private static final int EAT_TICKS = 32;
    /** 一个计划最多多少步，防止模型写一屏把机器人锁死一整天。 */
    private static final int MAX_PLAN_STEPS = 32;
    private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MinecraftServer server;
    private final AiPlayerEntity bot;

    private List<BlockPos> path = List.of();
    private int pathIndex;
    private int moveTicks;
    private int moveBroadcast;
    private BlockPos moveGoal;
    private CompletableFuture<String> moveFuture;
    /** 有 path 在走。可能没有 moveFuture（挖矿前的自动靠近）。 */
    private boolean moving;

    private BlockPos minePos;
    private int mineTicks;
    private int mineNeeded;
    private boolean mineDrops;
    private int mineBreakStage = -1;
    private CompletableFuture<String> mineFuture;
    /** 先走过去再挖的目标。 */
    private BlockPos pendingMinePos;

    private ItemStack eatStack = ItemStack.EMPTY;
    private int eatTicks;
    private CompletableFuture<String> eatFuture;
    private CompletableFuture<String> collectFuture;
    private CompletableFuture<String> planFuture;

    private final List<WaitTask> waits = new ArrayList<>();
    private final List<DelayTask> delays = new ArrayList<>();
    private int tickCount;
    private boolean closed;

    public BotController(MinecraftServer server, AiPlayerEntity bot) {
        this.server = server;
        this.bot = bot;
    }

    public AiPlayerEntity bot() {
        return bot;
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
        for (WaitTask task : waits) {
            task.future.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
        }
        waits.clear();
        for (DelayTask task : delays) {
            task.future.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
        }
        delays.clear();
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
    // 移动
    // ------------------------------------------------------------------

    public CompletableFuture<String> moveTo(int x, int y, int z) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        cancelMove("被新的移动指令打断");
        BlockPos goal = new BlockPos(x, y, z);
        if (!isWalkable(goal)) {
            if (!isWalkable(goal.above())) {
                return failed("目标 (x=" + x + ", y=" + y + ", z=" + z + ") 站不了；"
                        + "y 要填脚站的方块坐标（通常是地面方块上面那一格）");
            }
            goal = goal.above();
        }
        List<BlockPos> found = findPath(bot.blockPosition(), goal);
        if (found == null) {
            return failed("找不到过去的路（被墙、水或陡坡挡住），换一个近一点的目标");
        }
        path = found;
        pathIndex = 0;
        moveTicks = 0;
        moveBroadcast = 0;
        moveGoal = goal;
        moving = true;
        moveFuture = new CompletableFuture<>();
        return moveFuture;
    }

    private void tickMove() {
        if (!moving) {
            return;
        }
        moveTicks++;
        if (moveTicks > 20 * 60) {
            failMove("走了一分钟还没到，先停下");
            return;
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
        if (distance < 0.3 && Math.abs(bot.getY() - ty) < 0.9) {
            pathIndex++;
            return;
        }
        double step = Math.min(0.26, distance);
        double nx = distance < 0.001 ? bot.getX() : bot.getX() + dx / distance * step;
        double nz = distance < 0.001 ? bot.getZ() : bot.getZ() + dz / distance * step;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        double fromY = bot.getY();
        bot.setPos(nx, ty, nz);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.setDeltaMovement(Vec3.ZERO);
        bot.resetFallDistance();
        // 没有客户端物理，摔落伤害得自己算：超过 3 格的部分才掉血
        double drop = fromY - ty;
        if (drop > 3.0) {
            bot.hurt(bot.damageSources().fall(), (float) Math.floor(drop - 3.0));
        }
        if (++moveBroadcast % 2 == 0) {
            broadcastPosition();
        }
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
        ServerLevel level = bot.level();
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
        ServerLevel level = bot.level();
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
        ServerLevel level = bot.level();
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
        if (canMine(pos)) {
            beginMine(pos);
            return mineFuture;
        }
        // 够不着或被墙挡住：先走到一个够得着又能看见的位置
        if (!approach(pos)) {
            mineFuture = null;
            return failed("挖不到：4.5 格内没有能站又能看见它的位置，先 move_to 换个地方");
        }
        return mineFuture;
    }

    private void beginMine(BlockPos pos) {
        ServerLevel level = bot.level();
        BlockState state = level.getBlockState(pos);
        float hardness = state.getDestroySpeed(level, pos);
        ItemStack tool = bot.getMainHandItem();
        float speed = Math.max(0.1f, tool.getDestroySpeed(state));
        minePos = pos;
        mineTicks = 0;
        mineBreakStage = -1;
        mineNeeded = (int) Math.max(3, Math.min(600, hardness * 30 / speed));
        mineDrops = tool.isCorrectToolForDrops(state);
        face(Vec3.atCenterOf(pos).x, Vec3.atCenterOf(pos).y, Vec3.atCenterOf(pos).z);
        broadcastPosition();
    }

    private void tickMine() {
        if (mineFuture == null || minePos == null) {
            return;
        }
        ServerLevel level = bot.level();
        BlockState state = level.getBlockState(minePos);
        if (state.isAir()) {
            completeMine("方块已经不在了");
            return;
        }
        if (!canMine(minePos)) {
            failMine("视线被挡住了，挖掘取消");
            return;
        }
        mineTicks++;
        int stage = Math.min(9, (int) (mineTicks * 10L / Math.max(1, mineNeeded)));
        if (stage != mineBreakStage) {
            mineBreakStage = stage;
            broadcastDestroyStage(stage);
        }
        if (mineTicks % 4 == 0) {
            bot.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        }
        if (mineTicks < mineNeeded) {
            return;
        }
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        boolean drops = mineDrops;
        level.destroyBlock(minePos, drops, bot, 512);
        completeMine("已挖掉 " + id + (drops ? "" : "（主手工具不对，没掉东西）"));
    }

    /** 挖矿前的自动靠近：找一个够得着又能看见目标的位置。 */
    private boolean approach(BlockPos target) {
        BlockPos origin = bot.blockPosition();
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    BlockPos stand = target.offset(dx, dy, dz);
                    if (stand.distSqr(target) > REACH_SQR) {
                        continue;
                    }
                    // 已经站在这里还是够不着/看不见，说明得换地方
                    if (stand.equals(origin) || !isWalkable(stand)) {
                        continue;
                    }
                    candidates.add(stand);
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(stand -> stand.distSqr(origin)));
        for (int i = 0; i < Math.min(10, candidates.size()); i++) {
            BlockPos stand = candidates.get(i);
            List<BlockPos> found = findPath(origin, stand);
            if (found == null) {
                continue;
            }
            path = found;
            pathIndex = 0;
            moveTicks = 0;
            moveBroadcast = 0;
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
        ServerLevel level = bot.level();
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
        if (collectFuture != future) {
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
        BlockPos next = findVisibleBlock(target, radius);
        if (next == null) {
            finishCollect(future, done, target, done == 0 ? "附近没有能挖到的" : "附近没有了");
            return;
        }
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(next)) > MINE_APPROACH_SQR) {
            BlockPos hop = hopToward(next);
            if (hop == null) {
                finishCollect(future, done, target, "走不过去");
                return;
            }
            moveTo(hop.getX(), hop.getY(), hop.getZ()).whenComplete((message, error) -> {
                if (error != null) {
                    finishCollect(future, done, target, "走不过去");
                } else {
                    collectStep(future, target, want, done, radius);
                }
            });
            return;
        }
        mine(next).whenComplete((message, error) -> {
            if (error != null) {
                finishCollect(future, done, target, "挖不动了：" + rootMessage(error));
            } else {
                collectStep(future, target, want, done + 1, radius);
            }
        });
    }

    private void finishCollect(CompletableFuture<String> future, int done, String target, String note) {
        if (collectFuture == future) {
            collectFuture = null;
        }
        String name = target.replace("minecraft:", "");
        String text = done == 0 ? "一个 " + name + " 都没挖到" : "挖到 " + done + " 个 " + name;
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
        ServerLevel level = bot.level();
        BlockPos center = bot.blockPosition();
        Vec3 eye = bot.getEyePosition();
        List<BlockPos> hits = new ArrayList<>();
        int minY = Math.max(level.getMinY(), center.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, center.getY() + radius);
        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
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
        for (int i = 0; i < Math.min(6, candidates.size()); i++) {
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
        ServerLevel level = bot.level();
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
        ServerLevel level = bot.level();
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
        ServerLevel level = bot.level();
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
        bot.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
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
        return "已发送";
    }

    public CompletableFuture<String> waitTicks(int ticks) {
        int wait = Math.max(1, Math.min(200, ticks));
        CompletableFuture<String> future = new CompletableFuture<>();
        waits.add(new WaitTask(tickCount + wait, wait, future));
        return future;
    }

    private void tickWaits() {
        if (!waits.isEmpty()) {
            Iterator<WaitTask> iterator = waits.iterator();
            while (iterator.hasNext()) {
                WaitTask task = iterator.next();
                if (tickCount >= task.deadline) {
                    task.future.complete("等了 " + task.ticks + " tick");
                    iterator.remove();
                }
            }
        }
        if (!delays.isEmpty()) {
            Iterator<DelayTask> iterator = delays.iterator();
            while (iterator.hasNext()) {
                DelayTask task = iterator.next();
                if (tickCount >= task.deadline) {
                    task.future.complete(null);
                    iterator.remove();
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 背包 / 装备 / 交互
    // ------------------------------------------------------------------

    /** 取消当前移动和挖掘。 */
    public String stop() {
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
            if (stack.isEmpty() || stack.get(DataComponents.FOOD) == null) {
                continue;
            }
            if (stack.get(DataComponents.FOOD) == null) {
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
        if (eatStack.isEmpty() || eatStack.get(DataComponents.FOOD) == null) {
            finishEat("手上的食物没了，吃不成");
            return;
        }
        eatTicks--;
        if (eatTicks % 8 == 0) {
            bot.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        }
        if (eatTicks > 0) {
            return;
        }
        FoodProperties food = eatStack.get(DataComponents.FOOD);
        String name = itemId(eatStack);
        eatStack.shrink(1);
        bot.getFoodData().eat(food.nutrition(), food.saturation());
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
        Object result = bot.gameMode.useItem(bot, bot.level(), stack, InteractionHand.MAIN_HAND);
        broadcastPosition();
        return "使用了 " + name + "，结果 " + result;
    }

    public String selectSlot(int slot) {
        if (closed) {
            return "AI 玩家已移除";
        }
        int index = Math.max(0, Math.min(8, slot));
        bot.getInventory().setSelectedSlot(index);
        return "已切到第 " + index + " 格，手持 " + itemId(bot.getMainHandItem());
    }

    /** 看看周围有哪些活物（玩家、动物、怪物），给自主决策用。 */
    public String scanEntities(int radius) {
        if (closed) {
            return "AI 玩家已移除";
        }
        int r = Math.max(1, Math.min(32, radius));
        ServerLevel level = bot.level();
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
        List<LivingEntity> entities = bot.level().getEntitiesOfClass(LivingEntity.class,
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
        bot.level().addFreshEntity(new ItemEntity(bot.level(), bot.getX(), bot.getEyeY() - 0.2,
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
    // 信息
    // ------------------------------------------------------------------

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 玩家 ").append(bot.getName().getString())
                .append(" @ (").append(fmt(bot.getX())).append(", ").append(fmt(bot.getY())).append(", ").append(fmt(bot.getZ())).append(")")
                .append("，维度 ").append(bot.level().dimension().identifier())
                .append("，").append(bot.level().canSeeSkyFromBelowWater(bot.blockPosition()) ? "露天" : "有遮挡")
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
                sb.append(BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect().value()).toString()
                                .replace("minecraft:", ""))
                        .append(' ').append(effect.getDuration() / 20).append("s");
            }
        }
        long dayTime = bot.level().getOverworldClockTime();
        long day = dayTime / 24000L;
        int clock = (int) ((dayTime % 24000L + 6000L) % 24000L);
        sb.append("，游戏时间 第").append(day + 1).append("天 ")
                .append(String.format(Locale.ROOT, "%02d:%02d", clock / 1000, clock % 1000 * 60 / 1000))
                .append("，现实时间 ").append(LocalDateTime.now().format(CLOCK_FORMAT))
                .append("，朝向 ").append(facing());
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
        for (net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player == bot) {
                continue;
            }
            double distance = Math.sqrt(player.distanceToSqr(bot));
            if (distance <= 48) {
                nearby.add(player.getName().getString() + "(" + fmt(distance) + "格)");
            }
        }
        sb.append("，附近玩家：").append(nearby.isEmpty() ? "无" : String.join("、", nearby));
        sb.append("\n").append(nearbySummary());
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
            sb.append(i == inventory.getSelectedSlot() ? "*" : " ").append(i).append(": ")
                    .append(BuiltInRegistries.ITEM.getKey(stack.getItem())).append(" x").append(stack.getCount());
        }
        return sb.isEmpty() ? "背包是空的" : sb.toString();
    }

    public String scan(int radius, String block) {
        int r = Math.max(1, Math.min(16, radius));
        String filter = block == null || block.isBlank() ? null : normalize(block);
        ServerLevel level = bot.level();
        BlockPos center = bot.blockPosition();
        Map<String, Integer> counts = new HashMap<>();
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
                }
            }
        }
        if (counts.isEmpty()) {
            return filter == null ? "半径 " + r + " 内没有方块" : "半径 " + r + " 内没有 " + filter;
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder();
        sb.append("半径 ").append(r).append(" 内：");
        int limit = Math.min(20, entries.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append("，");
            Map.Entry<String, Integer> entry = entries.get(i);
            sb.append(entry.getKey()).append(" x").append(entry.getValue());
        }
        if (entries.size() > limit) {
            sb.append("，……还有 ").append(entries.size() - limit).append(" 种");
        }
        return sb.toString();
    }

    public String findBlock(String block, int radius) {
        if (block == null || block.isBlank()) {
            return "要给一个方块 id";
        }
        String target = normalize(block);
        int r = Math.max(1, Math.min(32, radius));
        ServerLevel level = bot.level();
        BlockPos center = bot.blockPosition();
        BlockPos nearest = null;
        BlockPos visible = null;
        double nearestDistance = Double.MAX_VALUE;
        double visibleDistance = Double.MAX_VALUE;
        int count = 0;
        int minY = Math.max(level.getMinY(), center.getY() - r);
        int maxY = Math.min(level.getMaxY() - 1, center.getY() + r);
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

    private void broadcastPosition() {
        server.getPlayerList().broadcastAll(ClientboundEntityPositionSyncPacket.of(bot));
    }

    private ItemStack findItem(String item) {
        if (item == null || item.isBlank()) {
            return bot.getMainHandItem();
        }
        Identifier id = Identifier.parse(normalize(item));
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
}
