package com.caellab.aiplayer.mc.bot;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 周围感知：怪靠近、玩家出现在附近/受伤/走远，整理成一句话主动告诉 AI，
 * 省得玩家每次自己报坐标。只看同一维度，不扫别的世界。
 */
public final class McPerception {
    private static final int THREAT_RADIUS = 12;
    private static final double PLAYER_RADIUS = 64;
    private static final double PLAYER_REPORT_MOVE_SQR = 12 * 12;
    private static final int THREAT_COOLDOWN = 20 * 12;
    private static final int PLAYER_COOLDOWN = 20 * 15;

    private int lastThreatCount;
    private int threatReadyTick;
    private int playerReadyTick;
    private final Map<UUID, PlayerMemo> players = new HashMap<>();

    public List<String> tick(ServerLevel level, AiPlayerEntity bot, int tickCount) {
        List<String> alerts = new ArrayList<>();
        tickThreats(level, bot, tickCount, alerts);
        tickPlayers(level, bot, tickCount, alerts);
        return alerts;
    }

    private void tickThreats(ServerLevel level, AiPlayerEntity bot, int tickCount, List<String> alerts) {
        List<LivingEntity> threats = level.getEntitiesOfClass(LivingEntity.class,
                bot.getBoundingBox().inflate(THREAT_RADIUS),
                entity -> entity != bot && entity.isAlive() && !entity.isSpectator()
                        && entity instanceof Enemy
                        && entity.distanceToSqr(bot) <= (double) THREAT_RADIUS * THREAT_RADIUS);
        int count = threats.size();
        if (count == 0) {
            lastThreatCount = 0;
            return;
        }
        threats.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
        boolean targeting = threats.stream().anyMatch(entity -> entity instanceof Mob mob && mob.getTarget() == bot);
        boolean more = count > lastThreatCount;
        lastThreatCount = count;
        // 有怪盯上你就一定报；只是数量变多也报一次，免得一堆怪围上来没人知道
        if (!targeting && !more) {
            return;
        }
        if (tickCount < threatReadyTick) {
            return;
        }
        threatReadyTick = tickCount + THREAT_COOLDOWN;
        StringBuilder sb = new StringBuilder("你周围 ").append(THREAT_RADIUS).append(" 格有 ").append(count)
                .append(" 只敌对生物：");
        for (int i = 0; i < Math.min(3, count); i++) {
            LivingEntity entity = threats.get(i);
            if (i > 0) {
                sb.append("、");
            }
            sb.append(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString().replace("minecraft:", ""))
                    .append(' ').append(fmt(Math.sqrt(entity.distanceToSqr(bot)))).append(" 格 @ (")
                    .append(entity.getBlockX()).append(", ").append(entity.getBlockY()).append(", ")
                    .append(entity.getBlockZ()).append(")");
            if (entity instanceof Mob mob && mob.getTarget() == bot) {
                sb.append("·正追你");
            }
        }
        if (count > 3) {
            sb.append("……");
        }
        alerts.add(sb.toString());
    }

    private void tickPlayers(ServerLevel level, ServerPlayer bot, int tickCount, List<String> alerts) {
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            if (player == bot || player.level() != level) {
                continue;
            }
            double distance = Math.sqrt(player.distanceToSqr(bot));
            if (distance > PLAYER_RADIUS) {
                players.remove(player.getUUID());
                continue;
            }
            PlayerMemo memo = players.get(player.getUUID());
            boolean moved = memo == null || player.distanceToSqr(memo.x, memo.y, memo.z) > PLAYER_REPORT_MOVE_SQR;
            boolean hurt = memo != null && player.getHealth() < memo.health - 0.5f;
            if (!moved && !hurt) {
                continue;
            }
            if (tickCount < playerReadyTick) {
                return;
            }
            playerReadyTick = tickCount + PLAYER_COOLDOWN;
            players.put(player.getUUID(), new PlayerMemo(player.getX(), player.getY(), player.getZ(), player.getHealth()));
            StringBuilder sb = new StringBuilder("玩家 ").append(player.getName().getString())
                    .append(" 在 (").append(player.getBlockX()).append(", ").append(player.getBlockY())
                    .append(", ").append(player.getBlockZ()).append(")，距你 ").append(fmt(distance))
                    .append(" 格，生命 ").append(fmt(player.getHealth())).append("/")
                    .append(fmt(player.getMaxHealth()));
            if (hurt) {
                sb.append("（刚挨打，从 ").append(fmt(memo.health)).append(" 掉到 ")
                        .append(fmt(player.getHealth())).append("）");
            }
            int mobs = level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(6),
                    entity -> entity != bot && entity != player && entity.isAlive() && entity instanceof Enemy)
                    .size();
            if (mobs > 0) {
                sb.append("，他旁边 6 格有 ").append(mobs).append(" 只敌对");
            }
            alerts.add(sb.toString());
        }
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private record PlayerMemo(double x, double y, double z, float health) {
    }
}
