package com.caellab.aiplayer.mc.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;
import org.lwjgl.glfw.GLFW;

public final class AiPlayerClient implements ClientModInitializer {
    private static KeyMapping openConfig;

    @Override
    public void onInitializeClient() {
        ScreenshotCapture.register();
        openConfig = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.aiplayer.config",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                "category.aiplayer"));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfig.consumeClick()) {
                if (client.screen == null && client.player != null) {
                    client.setScreen(new AiConfigScreen());
                }
            }
        });
    }
}
