package com.caellab.aiplayer.mc.mixin;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.mc.AiPlayerMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * AI 在场时让单机世界像开了 LAN 一样不暂停：打开菜单、切窗口，服务器照常 tick。
 * 只改暂停判定，不真的对外开放端口。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Redirect(method = "runTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/server/IntegratedServer;isPublished()Z"))
    private boolean aiplayer$keepRunningInMenu(IntegratedServer server) {
        return aiplayer$keepRunning(server);
    }

    @Redirect(method = "pauseGame", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/server/IntegratedServer;isPublished()Z"))
    private boolean aiplayer$keepRunningOnPause(IntegratedServer server) {
        return aiplayer$keepRunning(server);
    }

    private static boolean aiplayer$keepRunning(IntegratedServer server) {
        try {
            if (AiConfig.get().keepRunningWhenPaused
                    && AiPlayerMod.BOT != null && !AiPlayerMod.BOT.isRemoved()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return server != null && server.isPublished();
    }
}
