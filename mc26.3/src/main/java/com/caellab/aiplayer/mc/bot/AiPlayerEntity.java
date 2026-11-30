package com.caellab.aiplayer.mc.bot;

import com.caellab.aiplayer.mc.AiPlayerMod;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import java.util.Set;
import java.util.UUID;

/**
 * 假玩家：继承 ServerPlayer，走 PlayerList.placeNewPlayer 正常进世界。
 * 26.3 的 ServerPlayer 构造需要 ClientInformation，入场 cookie 也变了。
 */
public final class AiPlayerEntity extends ServerPlayer {
    private AiPlayerEntity(MinecraftServer server, ServerLevel level, GameProfile profile) {
        super(server, level, profile, ClientInformation.createDefault());
    }

    public static AiPlayerEntity create(MinecraftServer server, ServerLevel level, String name, Vec3 pos, float yaw) {
        UUID uuid = UUIDUtil.createOfflinePlayerUUID(name);
        GameProfile profile = new GameProfile(uuid, name);
        AiPlayerEntity bot = new AiPlayerEntity(server, level, profile);
        bot.snapTo(pos.x, pos.y, pos.z, yaw, 0f);
        server.getPlayerList().placeNewPlayer(new FakeClientConnection(PacketFlow.SERVERBOUND), bot,
                new CommonListenerCookie(profile, 0, bot.clientInformation(), false));
        bot.unsetRemoved();
        bot.teleportTo(level, pos.x, pos.y, pos.z, Set.<Relative>of(), yaw, 0f, true);
        bot.setHealth(bot.getMaxHealth());
        bot.getFoodData().setFoodLevel(20);
        bot.getAttribute(Attributes.STEP_HEIGHT).setBaseValue(0.6f);
        bot.setGameMode(GameType.SURVIVAL);
        bot.level().getChunkSource().move(bot);
        server.getPlayerList().broadcastAll(new ClientboundRotateHeadPacket(bot, (byte) (bot.getYHeadRot() * 256f / 360f)));
        server.getPlayerList().broadcastAll(ClientboundEntityPositionSyncPacket.of(bot));
        return bot;
    }

    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float damage) {
        float before = this.getHealth();
        boolean result = super.hurtServer(level, source, damage);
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
    public void tick() {
        MinecraftServer server = this.level().getServer();
        if (server != null && server.getTickCount() % 10 == 0) {
            this.connection.resetPosition();
            this.level().getChunkSource().move(this);
        }
        super.tick();
        // 26.3 把玩家物理（重力/拾取/饥饿）移到了 doTick()，它只在网络监听器 tick 时被调用；
        // 假连接没有 channel，不会触发监听器，必须像 Carpet 一样手动补一次。
        this.doTick();
    }
}
