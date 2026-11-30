package com.caellab.aiplayer.mc.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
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
    private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MinecraftServer server;
    private final AiPlayerEntity bot;

    private List<BlockPos> path = List.of();
    private int pathIndex;
    private int moveTicks;
    private int moveBroadcast;
    private BlockPos moveGoal;
    private CompletableFuture<String> moveFuture;

    private BlockPos minePos;
    private int mineTicks;
    private int mineNeeded;
    private CompletableFuture<String> mineFuture;

    private final List<WaitTask> waits = new ArrayList<>();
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
    }

    public void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        failMove("AI 玩家已移除");
        failMine("AI 玩家已移除");
        for (WaitTask task : waits) {
            task.future.completeExceptionally(new IllegalStateException("AI 玩家已移除"));
        }
        waits.clear();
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
        moveFuture = new CompletableFuture<>();
        return moveFuture;
    }

    private void tickMove() {
        if (moveFuture == null) {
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
        bot.setPos(nx, ty, nz);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.setDeltaMovement(Vec3.ZERO);
        bot.resetFallDistance();
        if (++moveBroadcast % 2 == 0) {
            broadcastPosition();
        }
    }

    private void cancelMove(String reason) {
        if (moveFuture != null) {
            moveFuture.completeExceptionally(new IllegalStateException(reason));
            moveFuture = null;
            path = List.of();
            pathIndex = 0;
        }
    }

    private void completeMove(String message) {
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
        path = List.of();
        pathIndex = 0;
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

    public CompletableFuture<String> mine(BlockPos pos) {
        if (closed) {
            return failed("AI 玩家已移除");
        }
        ServerLevel level = bot.serverLevel();
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > 36.0) {
            return failed("离目标超过 6 格，先 move_to 过去再挖");
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return failed("那里是空气");
        }
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness < 0) {
            return failed("这个方块挖不动");
        }
        if (mineFuture != null) {
            mineFuture.completeExceptionally(new IllegalStateException("被新的挖掘任务打断"));
            mineFuture = null;
        }
        minePos = pos.immutable();
        mineTicks = 0;
        mineNeeded = Math.max(5, Math.min(200, (int) (hardness * 30)));
        mineFuture = new CompletableFuture<>();
        face(Vec3.atCenterOf(pos).x, Vec3.atCenterOf(pos).y, Vec3.atCenterOf(pos).z);
        broadcastPosition();
        return mineFuture;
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
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(minePos)) > 100.0) {
            failMine("离目标太远了，挖掘取消");
            return;
        }
        if (++mineTicks < mineNeeded) {
            return;
        }
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        level.destroyBlock(minePos, true, bot);
        completeMine("已挖掉 " + id + " @ (" + minePos.getX() + ", " + minePos.getY() + ", " + minePos.getZ() + ")");
    }

    private void completeMine(String message) {
        if (mineFuture != null) {
            mineFuture.complete(message);
            mineFuture = null;
        }
        minePos = null;
    }

    private void failMine(String message) {
        if (mineFuture != null) {
            mineFuture.completeExceptionally(new IllegalStateException(message));
            mineFuture = null;
        }
        minePos = null;
    }

    public String place(int x, int y, int z, String item) {
        if (closed) {
            return "AI 玩家已移除";
        }
        ServerLevel level = bot.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        if (bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > 36.0) {
            return "离目标超过 6 格，先 move_to 过去再放";
        }
        BlockState existing = level.getBlockState(pos);
        if (!existing.isAir() && !existing.canBeReplaced()) {
            return "那里已经有方块了";
        }
        ItemStack stack = findItem(item);
        if (stack.isEmpty()) {
            return item == null || item.isBlank() ? "主手没有拿东西" : "背包里没有 " + item;
        }
        if (!(stack.getItem() instanceof BlockItem blockItem)) {
            return "这个物品不是方块";
        }
        level.setBlockAndUpdate(pos, blockItem.getBlock().defaultBlockState());
        stack.shrink(1);
        return "已放置 " + BuiltInRegistries.BLOCK.getKey(blockItem.getBlock()) + " @ ("
                + x + ", " + y + ", " + z + ")，背包剩余 " + stack.getCount();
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
        return "已发送";
    }

    public CompletableFuture<String> waitTicks(int ticks) {
        int wait = Math.max(1, Math.min(200, ticks));
        CompletableFuture<String> future = new CompletableFuture<>();
        waits.add(new WaitTask(tickCount + wait, wait, future));
        return future;
    }

    private void tickWaits() {
        if (waits.isEmpty()) {
            return;
        }
        Iterator<WaitTask> iterator = waits.iterator();
        while (iterator.hasNext()) {
            WaitTask task = iterator.next();
            if (tickCount >= task.deadline) {
                task.future.complete("等了 " + task.ticks + " tick");
                iterator.remove();
            }
        }
    }

    // ------------------------------------------------------------------
    // 背包 / 装备 / 交互
    // ------------------------------------------------------------------

    /** 取消当前移动和挖掘。 */
    public String stop() {
        boolean stopped = false;
        if (moveFuture != null) {
            failMove("被 stop 取消");
            stopped = true;
        }
        if (mineFuture != null) {
            failMine("被 stop 取消");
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

    public String eat() {
        if (closed) {
            return "AI 玩家已移除";
        }
        if (bot.getFoodData().getFoodLevel() >= 20) {
            return "现在不饿（饱食度 20/20）";
        }
        Inventory inventory = bot.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty() || !stack.isEdible()) {
                continue;
            }
            FoodProperties food = stack.getItem().getFoodProperties();
            if (food == null) {
                continue;
            }
            String name = itemId(stack);
            stack.shrink(1);
            bot.getFoodData().eat(food.getNutrition(), food.getSaturationModifier());
            return "吃了 " + name + "，饱食度 " + bot.getFoodData().getFoodLevel() + "/20";
        }
        return "背包里没有能吃的";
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
        StringBuilder sb = new StringBuilder("半径 ").append(r).append(" 内的活物：");
        int limit = Math.min(20, entities.size());
        for (int i = 0; i < limit; i++) {
            LivingEntity entity = entities.get(i);
            sb.append("\n- ").append(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()))
                    .append("「").append(entity.getName().getString()).append("」 距 ")
                    .append(fmt(Math.sqrt(entity.distanceToSqr(bot)))).append(" 格，生命 ")
                    .append(fmt(entity.getHealth())).append("/").append(fmt(entity.getMaxHealth()))
                    .append(" @ (").append(entity.getBlockX()).append(", ").append(entity.getBlockY())
                    .append(", ").append(entity.getBlockZ()).append(")");
        }
        if (entities.size() > limit) {
            sb.append("\n……还有 ").append(entities.size() - limit).append(" 个");
        }
        return sb.toString();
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
    // 信息
    // ------------------------------------------------------------------

    public String status() {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 玩家 ").append(bot.getName().getString())
                .append(" @ (").append(fmt(bot.getX())).append(", ").append(fmt(bot.getY())).append(", ").append(fmt(bot.getZ())).append(")")
                .append("，维度 ").append(bot.level().dimension().location())
                .append("，").append(bot.level().canSeeSky(bot.blockPosition()) ? "露天" : "有遮挡")
                .append("，生命 ").append(fmt(bot.getHealth())).append("/").append(fmt(bot.getMaxHealth()))
                .append("，饱食度 ").append(bot.getFoodData().getFoodLevel())
                .append("，主手 ").append(itemId(bot.getMainHandItem()));
        long dayTime = bot.serverLevel().getDayTime();
        long day = dayTime / 24000L;
        int clock = (int) ((dayTime % 24000L + 6000L) % 24000L);
        sb.append("，游戏时间 第").append(day + 1).append("天 ")
                .append(String.format(Locale.ROOT, "%02d:%02d", clock / 1000, clock % 1000 * 60 / 1000))
                .append("，现实时间 ").append(LocalDateTime.now().format(CLOCK_FORMAT))
                .append("，朝向 ").append(facing());
        if (moveFuture != null) {
            sb.append("，正在移动（还剩 ").append(Math.max(0, path.size() - pathIndex)).append(" 格）");
        }
        if (mineFuture != null) {
            sb.append("，正在挖掘 (").append(minePos.getX()).append(", ").append(minePos.getY()).append(", ").append(minePos.getZ()).append(")");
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
        ServerLevel level = bot.serverLevel();
        BlockPos center = bot.blockPosition();
        BlockPos nearest = null;
        double nearestDistance = Double.MAX_VALUE;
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
                }
            }
        }
        if (nearest == null) {
            return "半径 " + r + " 内没找到 " + target;
        }
        return "找到 " + target + " 共 " + count + " 个，最近在 (" + nearest.getX() + ", "
                + nearest.getY() + ", " + nearest.getZ() + ")，距你 "
                + fmt(Math.sqrt(nearestDistance)) + " 格";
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
        server.getPlayerList().broadcastAll(new ClientboundTeleportEntityPacket(bot));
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
}
