package com.illiad.proxy.handler.udp;

import com.illiad.proxy.ParamBus;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class UdpConAckHandler extends SimpleChannelInboundHandler<Socks5CommandResponse> {

    private final ParamBus bus;

    public UdpConAckHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Socks5CommandResponse response) {
        if (response.status() == Socks5CommandStatus.SUCCESS) {
            Channel backend = ctx.channel();
            bus.udp.setBackend(backend);

            // Reset shared UDP tunnel state automatically when the TCP channel closes
            backend.closeFuture().addListener(f -> {
                if (bus.udp.getBackend() == backend) {
                    bus.udp.setBackend(null);
                    bus.udp.setState(SessionState.DISCONNECTED);
                }
            });

            String prefix = bus.namer.getPrefix();
            final ChannelPipeline backendPipeline = backend.pipeline();

            // In UdpConAckHandler.channelRead0():
            backendPipeline
                    .addLast("idleStateHandler", new IdleStateHandler(0, 0, 60))
                    .addLast("udpFrameDecoder", new LengthFieldBasedFrameDecoder(65535, 0, 2, 0, 2))
                    .addLast("udpFrameEncoder", new LengthFieldPrepender(2))
                    .addLast("udpBackendHandler", new UdpBackendHandler(bus));


            // Remove temporary SOCKS5 handshake codecs from backendPipeline
            for (String name : backendPipeline.names()) {
                if (name.startsWith(prefix)) {
                    backendPipeline.remove(name);
                }
            }

            bus.udp.setState(SessionState.CONNECTED);
            bus.udp.flushQueue();
        } else {
            log.warn("Server rejected UDP_MUX setup: {}", response.status());
            bus.udp.clearBufferQueue();
            bus.udp.setState(SessionState.DISCONNECTED);
            bus.utils.closeOnFlush(ctx.channel());
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in UdpConAckHandler: {}", cause.getMessage());
        bus.udp.clearBufferQueue();
        bus.udp.setState(SessionState.DISCONNECTED);
        ctx.close();
    }
}

