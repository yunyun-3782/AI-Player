package com.caellab.aiplayer.mc.client;

import com.caellab.aiplayer.mc.net.ScreenshotChunkPayload;
import com.caellab.aiplayer.mc.net.ScreenshotRequestPayload;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 客户端截图并把 PNG 分块回传给服务端。只在真实客户端里生效。
 */
public final class ScreenshotCapture {
    private static final int CHUNK_SIZE = 24 * 1024;

    private ScreenshotCapture() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(ScreenshotRequestPayload.TYPE, (payload, context) ->
                context.client().execute(() -> capture(context.client(), payload.requestId(), payload.maxWidth())));
    }

    private static void capture(Minecraft client, int id, int maxWidth) {
        RenderTarget target = client.gameRenderer == null ? null : client.gameRenderer.mainRenderTarget();
        if (target == null) {
            sendFailure(id, "客户端截图失败（还没有可用的画面）");
            return;
        }
        Screenshot.takeScreenshot(target, image -> {
            if (image == null) {
                sendFailure(id, "客户端截图失败（渲染目标为空）");
                return;
            }
            NativeImage scaled = null;
            try {
                int width = image.getWidth();
                int height = image.getHeight();
                int targetWidth = Math.max(1, Math.min(maxWidth, width));
                int targetHeight = Math.max(1, (int) Math.round(height * (targetWidth / (double) width)));
                if (targetWidth == width) {
                    scaled = image;
                } else {
                    scaled = new NativeImage(targetWidth, targetHeight, false);
                    image.resizeSubRectTo(0, 0, width, height, scaled);
                }
                byte[] png = toPng(scaled);
                sendChunks(id, targetWidth, targetHeight, png);
            } catch (Throwable t) {
                sendFailure(id, "客户端截图异常：" + messageOf(t));
            } finally {
                if (scaled != null && scaled != image) {
                    scaled.close();
                }
                image.close();
            }
        });
    }

    private static byte[] toPng(NativeImage image) throws Exception {
        Path temp = Files.createTempFile("aiplayer-shot", ".png");
        try {
            image.writeToFile(temp);
            return Files.readAllBytes(temp);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void sendChunks(int id, int width, int height, byte[] png) {
        int total = Math.max(1, (png.length + CHUNK_SIZE - 1) / CHUNK_SIZE);
        for (int i = 0; i < total; i++) {
            int start = i * CHUNK_SIZE;
            int length = Math.min(CHUNK_SIZE, png.length - start);
            byte[] part = new byte[length];
            System.arraycopy(png, start, part, 0, length);
            ClientPlayNetworking.send(new ScreenshotChunkPayload(id, i, total, width, height, part));
        }
    }

    private static void sendFailure(int id, String message) {
        try {
            ClientPlayNetworking.send(new ScreenshotChunkPayload(id, 0, 0, 0, 0,
                    message.getBytes(StandardCharsets.UTF_8)));
        } catch (Throwable ignored) {
            // 已经断线就发不回去了
        }
    }

    private static String messageOf(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
