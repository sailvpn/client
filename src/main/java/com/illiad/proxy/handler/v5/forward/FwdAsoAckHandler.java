package com.illiad.proxy.handler.v5.forward;

import com.illiad.proxy.ParamBus;
import com.illiad.proxy.handler.dtls.DtlsHandler;
import com.illiad.proxy.handler.udp.Aso;
import com.illiad.proxy.handler.udp.ResHandler;
import com.illiad.proxy.handler.udp.SessionState;
import com.illiad.proxy.handler.udp.UdpRelayHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

/**
 * Handles the SOCKS5 UDP_ASSOCIATE acknowledgment and spins up the DTLS-secured UDP forwarding leg.
 */
@Slf4j
public class FwdAsoAckHandler extends SimpleChannelInboundHandler<Socks5CommandResponse> {

    private final ParamBus bus;

    public FwdAsoAckHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Socks5CommandResponse res) {
        Aso aso = bus.asos.getAsobyFwdAssociate(ctx.channel());
        if (aso == null) {
            ctx.close();
            return;
        }

        if (res == null || res.status() != Socks5CommandStatus.SUCCESS) {
            String statusMsg = (res != null) ? res.status().toString() : "Null response packet payload";
            handleFailure(ctx, aso, new Exception("Server SOCKS5 UDP_ASSOCIATE Rejected: " + statusMsg));
            ctx.close();
            return;
        }

        ctx.channel().closeFuture().addListener((ChannelFutureListener) closeFuture ->
                bus.asos.debindFwdAssociate(aso, ctx.channel()));

        // Remove temporary SOCKS5 handshake codecs and add a clean tail exception handler
        final ChannelPipeline pipeline = ctx.pipeline();
        String prefix = bus.namer.getPrefix();
        for (String name : pipeline.names()) {
            if (name.startsWith(prefix)) {
                pipeline.remove(name);
            }
        }
        pipeline.addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                log.debug("Upstream TCP associate channel error: {}", cause.getMessage());
                ctx.close();
            }
        });

        // Resolve relay host: fall back to TCP associate server IP if server returned wildcard 0.0.0.0 / ::
        String relayHost = res.bndAddr();
        if (relayHost == null || relayHost.isEmpty() || "0.0.0.0".equals(relayHost) || "::".equals(relayHost)) {
            if (ctx.channel().remoteAddress() instanceof InetSocketAddress remote) {
                relayHost = remote.getHostString();
            } else {
                relayHost = bus.params.getRemoteHost();
            }
        }

        Bootstrap fwdBootStrap = new Bootstrap();
        fwdBootStrap.group(ctx.channel().eventLoop())
                .channel(NioDatagramChannel.class)
                .handler(new ChannelInitializer<DatagramChannel>() {
                    @Override
                    protected void initChannel(DatagramChannel ch) {
                        // Added downstream handlers post-connect
                    }
                });

        fwdBootStrap.connect(relayHost, res.bndPort()).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                handleFailure(ctx, aso, future.cause());
                return;
            }

            Channel fwdUdpChannel = future.channel();
            DtlsHandler dtlsHandler = new DtlsHandler(bus);

            fwdUdpChannel.pipeline().addLast(dtlsHandler);
            dtlsHandler.handshakeFuture().addListener(dtlsFuture -> {
                if (!dtlsFuture.isSuccess()) {
                    fwdUdpChannel.close();
                    log.debug("dtlsHandler handshake failed: ({})", dtlsFuture.cause().toString());
                    handleFailure(ctx, aso, dtlsFuture.cause());
                    return;
                }

                fwdUdpChannel.pipeline().addLast(new ResHandler(bus));
                bus.asos.bindForward(aso, fwdUdpChannel);

                // Ensure forward channel closure resets UdpRelayHandler cleanly
                fwdUdpChannel.closeFuture().addListener(closeFuture -> {
                    bus.asos.debindForward(aso, fwdUdpChannel);
                    resetBindState(aso.getBind());
                });

                Channel bindChannel = aso.getBind();
                if (bindChannel != null) {
                    bindChannel.eventLoop().execute(() -> {
                        UdpRelayHandler relayHandler = bindChannel.pipeline().get(UdpRelayHandler.class);
                        if (relayHandler != null) {
                            relayHandler.setState(SessionState.CONNECTED);
                            relayHandler.flushQueue(aso);
                        }
                    });
                }
            });
        });
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in FwdAsoAckHandler: {}", cause.getMessage());
        Aso aso = bus.asos.getAsobyFwdAssociate(ctx.channel());
        if (aso != null) {
            handleFailure(ctx, aso, cause);
        }
        ctx.close();
    }

    /**
     * Centralized cleanup to prevent descriptor leaks, drain queues, and revert state machines safely.
     */
    private void handleFailure(ChannelHandlerContext ctx, Aso aso, Throwable cause) {
        if (cause != null) {
            log.warn("UDP associate / DTLS setup failed: {}", cause.getMessage());
        }
        bus.asos.removeAsobyFwdAssociate(ctx.channel());

        Channel bindChannel = aso.getBind();
        if (bindChannel != null && bindChannel.isOpen()) {
            bindChannel.eventLoop().execute(() -> {
                ByteBuf byteBuf;
                while ((byteBuf = aso.getPacketBuffer().poll()) != null) {
                    ReferenceCountUtil.release(byteBuf);
                }
                resetBindState(bindChannel);
            });
        }
    }

    private void resetBindState(Channel bindChannel) {
        if (bindChannel != null && bindChannel.isOpen()) {
            bindChannel.eventLoop().execute(() -> {
                UdpRelayHandler relayHandler = bindChannel.pipeline().get(UdpRelayHandler.class);
                if (relayHandler != null) {
                    relayHandler.setState(SessionState.DISCONNECTED);
                }
            });
        }
    }
}

