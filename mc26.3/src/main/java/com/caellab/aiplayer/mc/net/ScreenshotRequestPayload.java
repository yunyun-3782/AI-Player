package com.caellab.aiplayer.mc.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** 服务端 → 客户端：请截一张图。 */
public record ScreenshotRequestPayload(int requestId, int maxWidth) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<ScreenshotRequestPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("aiplayer", "screenshot_request"));

    public static final StreamCodec<FriendlyByteBuf, ScreenshotRequestPayload> CODEC =
            CustomPacketPayload.codec(ScreenshotRequestPayload::write, ScreenshotRequestPayload::new);

    public ScreenshotRequestPayload(FriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readVarInt());
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeVarInt(requestId);
        buf.writeVarInt(maxWidth);
    }

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
