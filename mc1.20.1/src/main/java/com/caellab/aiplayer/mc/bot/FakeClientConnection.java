package com.caellab.aiplayer.mc.bot;

import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

/**
 * 没有真实网络的连接：所有写包直接丢掉，但保持“已连接”状态，避免假玩家被当成掉线。
 */
public final class FakeClientConnection extends Connection {
    public FakeClientConnection(PacketFlow flow) {
        super(flow);
    }

    @Override
    public void setListener(PacketListener listener) {
    }

    @Override
    public void send(Packet<?> packet) {
    }

    @Override
    public void send(Packet<?> packet, PacketSendListener listener) {
    }

    @Override
    public void setReadOnly() {
    }

    @Override
    public void handleDisconnection() {
    }

    @Override
    public boolean isConnected() {
        return true;
    }

    @Override
    public String toString() {
        return "FakeClientConnection";
    }
}
