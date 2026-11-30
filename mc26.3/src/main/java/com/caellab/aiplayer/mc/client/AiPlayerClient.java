package com.caellab.aiplayer.mc.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;

public final class AiPlayerClient implements ClientModInitializer {
    private static KeyMapping openConfig;

    @Override
    public void onInitializeClient() {
        ScreenshotCapture.register();
        openConfig = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.aiplayer.config",
                InputConstants.KEY_K,
                KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfig.consumeClick()) {
                if (client.player != null) {
                    client.setScreenAndShow(new AiConfigScreen(client, client.font));
                }
            }
        });
    }
}
