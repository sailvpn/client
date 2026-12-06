package com.illiad.proxy.handler.udp;

import com.illiad.proxy.ParamBus;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandRequest;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.handler.codec.socksx.v5.Socks5CommandRequest;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.TimeUnit;


/**
 * High-performance, thread-safe UDP proxy data router driven by a strict state enum.
 * Implements a bounded chronological FIFO queue buffer to prevent out-of-order data corruption.
 */
@Slf4j
public class UdpFrontendHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final int MAX_BUFFER_PACKETS = 256;
    private static final long SESSION_IDLE_MS = 60_000L;

    private final ParamBus bus;

    public UdpFrontendHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.executor().scheduleAtFixedRate(this::evictIdleSessions, 30, 30, TimeUnit.SECONDS);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        if (bus.udp.getPacketBuffer().size() >= MAX_BUFFER_PACKETS) {
            log.warn("Dropping UDP packet: outbound buffer queue full ({} packets)", MAX_BUFFER_PACKETS);
            return;
        }

        // Prepend 4-byte sessionId so server replies can be routed back to packet.sender()
        ByteBuf payload = packet.content();
        ByteBuf frame = ctx.alloc().buffer(4 + payload.readableBytes());
        frame.writeInt(bus.udp.getId(packet.sender()));
        frame.writeBytes(payload);
        bus.udp.getPacketBuffer().add(frame);

        switch (bus.udp.getState()) {
            case CONNECTING -> { /* Buffered in FIFO queue */ }
            case DISCONNECTED -> reconnect(ctx);
            case CONNECTED -> {
                Channel backend = bus.udp.getBackend();
                if (backend == null || !backend.isActive()) {
                    reconnect(ctx);
                } else {
                    bus.udp.flushQueue();
                }
            }
        }
    }


    private void reconnect(ChannelHandlerContext ctx) {
        bus.udp.setState(SessionState.CONNECTING);
        ctx.pipeline().addLast(new UdpConnectHandler(bus));
        Socks5CommandRequest request = new DefaultSocks5CommandRequest(
                bus.utils.UDP_MUX, Socks5AddressType.IPv4, "0.0.0.0", 0);
        ctx.fireChannelRead(request);
    }

    private void evictIdleSessions() {
        long now = System.currentTimeMillis();
        bus.udp.getAddrToSession().values().removeIf(s -> {
            if (now - s.lastActiveMs().get() > SESSION_IDLE_MS) {
                bus.udp.getIdToSession().remove(s.id());
                return true;
            }
            return false;
        });
    }


    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        bus.udp.clearBufferQueue();
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in UdpFrontendHandler: {}", cause.getMessage());
        bus.udp.clearBufferQueue();
        bus.udp.setState(SessionState.DISCONNECTED);
    }
}
