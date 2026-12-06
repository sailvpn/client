package com.illiad.proxy.handler.socks;

import com.illiad.proxy.ParamBus;
import io.netty.channel.*;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandRequest;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

/**
 * UDP_ASSOCIATE handler on the client side.
 * Returns the shared local UDP port without tying the shared UDP channel's lifecycle to this TCP socket.
 */
@Slf4j
public class AssociateHandler extends SimpleChannelInboundHandler<Socks5CommandRequest> {

    private final ParamBus bus;

    public AssociateHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final Socks5CommandRequest request) {
        Channel bind = bus.udp.getFrontend();
        if (bind == null || !bind.isActive()) {
            bus.utils.closeOnFlush(ctx.channel());
            return;
        }

        InetSocketAddress localUdpAddr = (InetSocketAddress) bind.localAddress();
        String host = localUdpAddr.getHostString();

        // If UDP listener is bound to wildcard 0.0.0.0 / ::, return the local TCP interface IP (e.g., 127.0.0.1)
        if ("0.0.0.0".equals(host) || "::".equals(host) || "0:0:0:0:0:0:0:0".equals(host)) {
            if (ctx.channel().localAddress() instanceof InetSocketAddress localTcpAddr) {
                host = localTcpAddr.getHostString();
            } else {
                host = "127.0.0.1";
            }
        }

        // Build compliant SOCKS5 success response
        Socks5CommandResponse response = new DefaultSocks5CommandResponse(
                Socks5CommandStatus.SUCCESS,
                bus.utils.addressType(host),
                host,
                localUdpAddr.getPort()
        );

        // Send success status back down the client TCP link
        ctx.channel().writeAndFlush(response);

        ChannelPipeline pipeline = ctx.pipeline();

        // Keep the TCP control channel open until the client closes it (RFC 1928),
        // while catching abrupt client resets silently at the tail of the pipeline.
        pipeline.addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                log.debug("Local SOCKS5 UDP_ASSOCIATE control channel closed: {}", cause.getMessage());
                ctx.close();
            }
        });

        // Remove temporary SOCKS5 protocol codecs
        String prefix = bus.namer.getPrefix();
        for (String name : pipeline.names()) {
            if (name.startsWith(prefix)) {
                pipeline.remove(name);
            }
        }
        pipeline.remove(this);

    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        bus.utils.closeOnFlush(ctx.channel());
    }
}

