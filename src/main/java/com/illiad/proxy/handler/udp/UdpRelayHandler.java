package com.illiad.proxy.handler.udp;

import com.illiad.proxy.ParamBus;
import com.illiad.proxy.handler.v5.forward.FwdAsoHandler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.ReferenceCountUtil;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

/**
 * High-performance, thread-safe UDP proxy data router driven by a strict state enum.
 * Implements a bounded chronological FIFO queue buffer to prevent out-of-order data corruption.
 */
@Slf4j
public class UdpRelayHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final int MAX_BUFFER_PACKETS = 256;

    private final ParamBus bus;

    @Setter
    private volatile SessionState state = SessionState.DISCONNECTED;

    public UdpRelayHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        Aso aso = bus.asos.getAsoByBind(ctx.channel());
        if (aso == null) {
            ctx.fireExceptionCaught(new RuntimeException("UDPRelayHandler, Aso null..."));
            return;
        }

        // Prevent unbounded direct-memory growth while CONNECTING
        if (aso.getPacketBuffer().size() >= MAX_BUFFER_PACKETS) {
            log.warn("Dropping UDP packet: outbound buffer queue full ({} packets)", MAX_BUFFER_PACKETS);
            return;
        }

        // Always buffer current packet first
        aso.getPacketBuffer().add(packet.content().retainedDuplicate());

        try {
            // 1. Bind local client source address
            InetSocketAddress sender = packet.sender();
            if (aso.getSource() == null && sender != null) {
                bus.asos.bindSource(aso, sender);
            }

            // 2. Renew associate channel (TCP) idle timers
            Channel associate = aso.getAssociate();
            if (associate != null && associate.isActive()) {
                associate.writeAndFlush(Unpooled.EMPTY_BUFFER);
            }
            Channel fwdAssociate = aso.getFwdAssociate();
            if (fwdAssociate != null && fwdAssociate.isActive()) {
                fwdAssociate.writeAndFlush(Unpooled.EMPTY_BUFFER);
            }

            // 3. State machine enforcement
            switch (this.state) {
                case CONNECTING:
                    // Handshake in-flight; packets accumulate safely in the FIFO queue
                    return;

                case DISCONNECTED:
                    reconnect(ctx, aso);
                    return;

                case CONNECTED:
                    Channel forward = aso.getForward();
                    if (forward == null || !forward.isActive()) {
                        reconnect(ctx, aso);
                        return;
                    }
                    flushQueue(aso);
                    break;
            }
        } catch (Throwable t) {
            ctx.fireExceptionCaught(t);
        }
    }

    private void reconnect(ChannelHandlerContext ctx, Aso aso) {
        this.state = SessionState.CONNECTING;
        if (aso.getForward() != null) {
            bus.asos.debindForward(aso, aso.getForward());
        }
        ctx.pipeline().addLast(new FwdAsoHandler(bus));
        ctx.fireChannelRead(bus.utils.UPSTREAM_SETUP);
    }

    public void flushQueue(Aso aso) {
        Channel forward = aso.getForward();
        if (forward == null || !forward.isActive()) {
            this.state = SessionState.DISCONNECTED;
            clearBufferQueue(aso);
            return;
        }

        while (forward.isWritable()) {
            ByteBuf byteBuf = aso.getPacketBuffer().poll();
            if (byteBuf == null) {
                break;
            }
            // sendOutboundPacket takes full ownership of byteBuf (releases on failure)
            if (!sendOutboundPacket(forward, byteBuf)) {
                clearBufferQueue(aso);
                break;
            }
        }
    }

    private boolean sendOutboundPacket(Channel forward, ByteBuf byteBuf) {
        if (forward == null || !forward.isActive()) {
            ReferenceCountUtil.release(byteBuf);
            this.state = SessionState.DISCONNECTED;
            return false;
        }

        InetSocketAddress recipient = (forward.remoteAddress() instanceof InetSocketAddress remote)
                ? remote : null;

        if (recipient == null) {
            ReferenceCountUtil.release(byteBuf);
            log.error("Cannot forward UDP packet: relay recipient address is null");
            this.state = SessionState.DISCONNECTED;
            return false;
        }

        DatagramPacket fwdPacket = new DatagramPacket(byteBuf, recipient);
        forward.writeAndFlush(fwdPacket).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                log.warn("Failed to write UDP packet to relay {}: {}", recipient, future.cause().getMessage());
                this.state = SessionState.DISCONNECTED;
                future.channel().close();
            }
        });

        return true;
    }

    private void clearBufferQueue(Aso aso) {
        if (aso == null) return;
        ByteBuf byteBuf;
        while ((byteBuf = aso.getPacketBuffer().poll()) != null) {
            ReferenceCountUtil.release(byteBuf);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Aso aso = bus.asos.getAsoByBind(ctx.channel());
        clearBufferQueue(aso);
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in client UdpRelayHandler: {}", cause.getMessage());
        Aso aso = bus.asos.getAsoByBind(ctx.channel());
        clearBufferQueue(aso);
        ctx.close();
    }
}


