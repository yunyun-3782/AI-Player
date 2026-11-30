package com.caellab.aiplayer.mc.net;

import com.caellab.aiplayer.agent.AiAgent;
import com.caellab.aiplayer.mc.AiPlayerMod;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 服务端截图协调：向装了本模组的真实玩家客户端要一张截图，客户端分块回传后拼成 base64。
 * 专用服务端没有画面，所以必须有真实客户端在线。
 */
public final class ScreenshotBridge {
    private static final Map<Integer, Collector> PENDING = new ConcurrentHashMap<>();
    private static final AtomicInteger IDS = new AtomicInteger();

    private ScreenshotBridge() {
    }

    /** 注册负载类型和分块接收器，必须在模组初始化时调用。 */
    public static void register() {
        PayloadTypeRegistry.clientboundPlay().register(ScreenshotRequestPayload.TYPE, ScreenshotRequestPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ScreenshotChunkPayload.TYPE, ScreenshotChunkPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(ScreenshotChunkPayload.TYPE, (payload, context) ->
                handleChunk(payload.requestId(), payload.index(), payload.total(),
                        payload.width(), payload.height(), payload.data()));
    }

    public static CompletableFuture<String> capture(int maxWidth) {
        MinecraftServer server = AiPlayerMod.SERVER;
        if (server == null) {
            return failed("服务器还没启动");
        }
        int width = Math.max(160, Math.min(1280, maxWidth));
        ServerPlayer target = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player != AiPlayerMod.BOT && ServerPlayNetworking.canSend(player, ScreenshotRequestPayload.TYPE)) {
                target = player;
                break;
            }
        }
        if (target == null) {
            return failed("没有可截图的客户端：需要至少一个装了本模组的真实玩家在线（服务端自己画不了画面）");
        }
        int id = IDS.incrementAndGet();
        Collector collector = new Collector();
        PENDING.put(id, collector);
        try {
            ServerPlayNetworking.send(target, new ScreenshotRequestPayload(id, width));
        } catch (Throwable t) {
            PENDING.remove(id);
            return failed("给客户端发截图请求失败：" + messageOf(t));
        }
        collector.future.orTimeout(20, TimeUnit.SECONDS).whenComplete((value, error) -> PENDING.remove(id));
        return collector.future;
    }

    public static void handleChunk(int id, int index, int total, int width, int height, byte[] data) {
        Collector collector = PENDING.get(id);
        if (collector == null) {
            return;
        }
        if (collector.accept(index, total, width, height, data)) {
            PENDING.remove(id);
        }
    }

    private static final class Collector {
        private final CompletableFuture<String> future = new CompletableFuture<>();
        private byte[][] parts;
        private boolean[] received;
        private int receivedCount;
        private int width;
        private int height;

        synchronized boolean accept(int index, int total, int width, int height, byte[] data) {
            if (future.isDone()) {
                return false;
            }
            if (total <= 0) {
                String message = data == null || data.length == 0
                        ? "客户端截图失败"
                        : new String(data, StandardCharsets.UTF_8);
                future.completeExceptionally(new IllegalStateException(message));
                return true;
            }
            if (parts == null) {
                parts = new byte[total][];
                received = new boolean[total];
            }
            if (index < 0 || index >= parts.length) {
                return false;
            }
            if (!received[index]) {
                received[index] = true;
                receivedCount++;
            }
            parts[index] = data;
            this.width = width;
            this.height = height;
            if (receivedCount < parts.length) {
                return false;
            }
            int size = 0;
            for (byte[] part : parts) {
                size += part == null ? 0 : part.length;
            }
            byte[] png = new byte[size];
            int offset = 0;
            for (byte[] part : parts) {
                if (part != null) {
                    System.arraycopy(part, 0, png, offset, part.length);
                    offset += part.length;
                }
            }
            String base64 = Base64.getEncoder().encodeToString(png);
            future.complete("截图完成（" + this.width + "x" + this.height + "）\n"
                    + AiAgent.IMAGE_MARKER + base64);
            return true;
        }
    }

    private static CompletableFuture<String> failed(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }

    private static String messageOf(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
