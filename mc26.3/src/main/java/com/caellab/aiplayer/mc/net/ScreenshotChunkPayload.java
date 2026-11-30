package com.caellab.aiplayer.mc.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * 客户端 → 服务端：截图分块。total=0 时 data 是失败原因。
 */
public record ScreenshotChunkPayload(int requestId, int index, int total, int width, int height, byte[] data)
        implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<ScreenshotChunkPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("aiplayer", "screenshot_chunk"));

    public static final StreamCodec<FriendlyByteBuf, ScreenshotChunkPayload> CODEC =
            CustomPacketPayload.codec(ScreenshotChunkPayload::write, ScreenshotChunkPayload::new);

    public ScreenshotChunkPayload(FriendlyByteBuf buf) {
        this(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                buf.readByteArray());
    }

    public void write(FriendlyByteBuf buf) {
        buf.writeVarInt(requestId);
        buf.writeVarInt(index);
        buf.writeVarInt(total);
        buf.writeVarInt(width);
        buf.writeVarInt(height);
        buf.writeByteArray(data == null ? new byte[0] : data);
    }

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
