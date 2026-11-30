package com.caellab.aiplayer.mc.bot;

import com.caellab.aiplayer.mc.AiPlayerMod;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 假玩家：继承 ServerPlayer，走 PlayerList.placeNewPlayer 正常进世界，
 * 这样背包、生命、掉落、玩家列表都是原版行为。网络侧由 FakeClientConnection 吞掉。
 */
public final class AiPlayerEntity extends ServerPlayer {
    private AiPlayerEntity(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile);
    }

    public static AiPlayerEntity create(MinecraftServer server, ServerLevel level, String name, Vec3 pos, float yaw) {
        UUID uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(uuid, name);
        AiPlayerEntity bot = new AiPlayerEntity(server, level, profile);
        bot.setPos(pos.x, pos.y, pos.z);
        bot.setYRot(yaw);
        bot.setYHeadRot(yaw);
        bot.setXRot(0f);
        bot.setHealth(bot.getMaxHealth());
        bot.getFoodData().setFoodLevel(20);
        server.getPlayerList().placeNewPlayer(new FakeClientConnection(PacketFlow.SERVERBOUND), bot);
        bot.setMaxUpStep(0.6f);
        return bot;
    }

    @Override
    public void tick() {
        // 假玩家没有真正的网络层，靠这里把区块跟踪推给附近的真实玩家
        if (this.getServer() != null && this.getServer().getTickCount() % 10 == 0) {
            this.connection.resetPosition();
            this.serverLevel().getChunkSource().move(this);
        }
        super.tick();
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        float before = this.getHealth();
        boolean result = super.hurt(source, amount);
        float after = this.getHealth();
        if (after < before && this == AiPlayerMod.BOT) {
            AiPlayerMod.onBotDamaged(source, before - after, after);
        }
        return result;
    }

    @Override
    public void die(DamageSource source) {
        // 趁背包还没掉一地，先把死亡现场交给 Agent（会写进时间线、journal 和对话）
        if (this == AiPlayerMod.BOT) {
            AiPlayerMod.onBotDeath(this, source);
        }
        super.die(source);
    }

    @Override
    public String getIpAddress() {
        return "127.0.0.1";
    }

    @Override
    public boolean allowsListing() {
        return true;
    }
}
