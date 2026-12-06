package com.illiad.proxy.handler.udp;

import com.illiad.proxy.ParamBus;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.timeout.IdleStateEvent;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

/**
 * Decodes multiplexed UDP frames arriving over the upstream TLS/TCP tunnel
 * and routes each datagram back to its originating local client UDP address.
 */
@Slf4j
public class UdpBackendHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private final ParamBus bus;

    public UdpBackendHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
        Channel frontend = bus.udp.getFrontend();
        if (frame.readableBytes() < 4 || frontend == null || !frontend.isActive()) {
            return;
        }

        int sessionId = frame.readInt();
        InetSocketAddress clientAddr = bus.udp.resolveClientAddr(sessionId);
        if (clientAddr == null) {
            log.debug("Dropping return UDP frame for expired or unknown sessionId={}", sessionId);
            return;
        }

        // Retain the remaining slice (SOCKS5 UDP header + payload) and send back to the local app
        DatagramPacket response = new DatagramPacket(frame.retainedSlice(), clientAddr);
        frontend.writeAndFlush(response, frontend.voidPromise());
    }

    // Inside UdpBackendHandler.java:
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            log.debug("Closing idle UDP_MUX backend TCP channel");
            ctx.close(); // closeFuture() in UdpConAckHandler resets bus.udp.state to DISCONNECTED
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }


    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in UdpBackendHandler: {}", cause.getMessage());
        ctx.close();
    }
}


