package dev.vesly.autologin;

import com.zenith.network.client.ClientSession;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import org.geysermc.mcprotocollib.network.tcp.TcpPacketCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;

final class DialogWire {
    private static final boolean LEGACY = MinecraftCodec.CODEC.getMinecraftVersion().equals("1.21.11");

    static ChannelFuture send(ClientSession session, ServerboundCustomClickActionPacket packet) {
        if (!LEGACY) return session.sendDirect(packet);

        // MCProtocolLib 1.21.11.13 writes a second copy of the NBT after the length-prefixed payload.
        // Write the corrected packet at its encoder's output so framing, compression and encryption still apply.
        var codec = session.getChannel().pipeline().context(TcpPacketCodec.ID);
        if (codec == null) return null;
        int id = session.getPacketProtocol().getOutboundPacketRegistry().getServerboundId(packet);
        ByteBuf body = codec.alloc().buffer();
        try {
            MinecraftTypes.writeVarInt(body, id);
            serialize(body, packet);
        } catch (RuntimeException failure) {
            body.release();
            return null;
        }
        return codec.writeAndFlush(body);
    }

    static void serialize(ByteBuf out, ServerboundCustomClickActionPacket packet) {
        if (!LEGACY) {
            packet.serialize(out);
            return;
        }
        MinecraftTypes.writeResourceLocation(out, packet.getId());
        MinecraftTypes.writeLengthPrefixed(out, 65_536, packet.getPayload(), MinecraftTypes::writeMNBT);
    }

    private DialogWire() {}
}
