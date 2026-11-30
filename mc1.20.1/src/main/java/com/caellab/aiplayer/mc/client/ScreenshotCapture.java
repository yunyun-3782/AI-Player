package com.caellab.aiplayer.mc.client;

import com.caellab.aiplayer.mc.net.ScreenshotBridge;
import com.mojang.blaze3d.platform.NativeImage;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.network.FriendlyByteBuf;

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
        ClientPlayNetworking.registerGlobalReceiver(ScreenshotBridge.REQUEST, (client, handler, buf, sender) -> {
            int id = buf.readVarInt();
            int maxWidth = buf.readVarInt();
            client.execute(() -> capture(client, id, maxWidth));
        });
    }

    private static void capture(Minecraft client, int id, int maxWidth) {
        NativeImage image = null;
        NativeImage scaled = null;
        try {
            if (client.getMainRenderTarget() == null) {
                sendFailure(id, "客户端截图失败（还没有可用的画面）");
                return;
            }
            image = Screenshot.takeScreenshot(client.getMainRenderTarget());
            if (image == null) {
                sendFailure(id, "客户端截图失败（渲染目标为空）");
                return;
            }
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
            if (image != null) {
                image.close();
            }
        }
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
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeVarInt(id);
            buf.writeVarInt(i);
            buf.writeVarInt(total);
            buf.writeVarInt(width);
            buf.writeVarInt(height);
            buf.writeByteArray(part);
            ClientPlayNetworking.send(ScreenshotBridge.CHUNK, buf);
        }
    }

    private static void sendFailure(int id, String message) {
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeVarInt(id);
            buf.writeVarInt(0);
            buf.writeVarInt(0);
            buf.writeVarInt(0);
            buf.writeVarInt(0);
            buf.writeByteArray(message.getBytes(StandardCharsets.UTF_8));
            ClientPlayNetworking.send(ScreenshotBridge.CHUNK, buf);
        } catch (Throwable ignored) {
            // 已经断线就发不回去了
        }
    }

    private static String messageOf(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
