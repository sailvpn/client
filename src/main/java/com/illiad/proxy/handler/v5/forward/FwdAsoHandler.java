package com.illiad.proxy.handler.v5.forward;

import com.illiad.proxy.ParamBus;
import com.illiad.proxy.codec.v5.PseudoResDecoder;
import com.illiad.proxy.codec.v5.V5ClientDecoder;
import com.illiad.proxy.handler.udp.Aso;
import com.illiad.proxy.handler.udp.SessionState;
import com.illiad.proxy.handler.udp.UdpRelayHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandRequest;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.handler.codec.socksx.v5.Socks5CommandType;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * UDP_ASSOCIATE handler facing the upstream SOCKS5 server.
 * Intercepts the UPSTREAM_SETUP trigger token and launches the asynchronous
 * upstream TCP/TLS + SOCKS5 UDP_ASSOCIATE handshake.
 */
@Slf4j
public class FwdAsoHandler extends ChannelInboundHandlerAdapter {
    private final ParamBus bus;

    public FwdAsoHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!bus.utils.UPSTREAM_SETUP.equals(msg)) {
            ctx.fireChannelRead(msg);
            return;
        }

        final Channel udpBindChannel = ctx.channel();
        ctx.pipeline().remove(this);

        Aso aso = bus.asos.getAsoByBind(udpBindChannel);
        if (aso == null) {
            resetAndPurgeSession(udpBindChannel, null);
            return;
        }

        String rawSni = bus.params.getSni();
        final String sni = (rawSni == null || rawSni.isEmpty()) ? bus.params.getRemoteHost() : rawSni;

        Bootstrap cb = new Bootstrap();
        cb.group(udpBindChannel.eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel sc) {
                        // Attach SslHandler before connect() so TLS handshake starts cleanly on channelActive
                        SslHandler sslHandler = bus.cert.sslCtx.newHandler(sc.alloc(), sni, bus.params.getRemotePort());
                        sc.pipeline().addLast("ssl", sslHandler);
                    }
                });

        cb.connect(bus.params.getRemoteHost(), bus.params.getRemotePort())
                .addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        log.warn("Failed to connect upstream TCP associate: {}", future.cause().getMessage());
                        resetAndPurgeSession(udpBindChannel, aso);
                        return;
                    }

                    Channel ch = future.channel();
                    bus.asos.bindFwdAssociate(aso, ch);

                    // Ensure UdpRelayHandler resets if the TCP associate channel closes unexpectedly
                    ch.closeFuture().addListener(closeFuture -> {
                        bus.asos.debindFwdAssociate(aso, ch);
                        if (aso.getForward() != null) {
                            bus.asos.debindForward(aso, aso.getForward());
                        }
                        resetAndPurgeSession(udpBindChannel, aso);
                    });

                    ChannelPipeline pipeline = ch.pipeline();
                    SslHandler sslHandler = pipeline.get(SslHandler.class);

                    sslHandler.handshakeFuture().addListener(tlsFuture -> {
                        if (!tlsFuture.isSuccess()) {
                            log.warn("Upstream TLS handshake failed: {}", tlsFuture.cause().getMessage());
                            resetAndPurgeSession(udpBindChannel, aso);
                            ch.close();
                            return;
                        }

                        DefaultSocks5CommandRequest asoReq = new DefaultSocks5CommandRequest(
                                Socks5CommandType.UDP_ASSOCIATE,
                                Socks5AddressType.IPv4,
                                bus.utils.IPV4_ZERO_Addr,
                                bus.utils.IPV4_ZERO_PORT
                        );

                        pipeline.addFirst(new IdleStateHandler(0, 0, 60), new ChannelDuplexHandler() {
                            @Override
                            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                                if (evt instanceof IdleStateEvent) {
                                    ctx.close(); // Triggers closeFuture cleanup automatically
                                } else {
                                    super.userEventTriggered(ctx, evt);
                                }
                            }
                        });

                        pipeline.addLast(new PseudoResDecoder())
                                .addLast(bus.namer.generateName(), bus.v5ClientEncoder)
                                .addLast(bus.namer.generateName(), new V5ClientDecoder(bus))
                                .addLast(bus.namer.generateName(), new FwdAsoAckHandler(bus))
                                .channel()
                                .writeAndFlush(asoReq)
                                .addListener((ChannelFutureListener) writeFuture -> {
                                    if (!writeFuture.isSuccess()) {
                                        log.warn("Failed to send SOCKS5 UDP_ASSOCIATE request: {}", writeFuture.cause().getMessage());
                                        resetAndPurgeSession(udpBindChannel, aso);
                                        ch.close();
                                    }
                                });
                    });
                });
    }

    /**
     * Reverts the UDP state machine safely and clears out cached packets
     * to eliminate memory leaks and stale tracking buffers on handshake failure.
     */
    private void resetAndPurgeSession(Channel udpBindChannel, Aso aso) {
        if (aso != null) {
            ByteBuf byteBuf;
            while ((byteBuf = aso.getPacketBuffer().poll()) != null) {
                ReferenceCountUtil.release(byteBuf);
            }
        }

        if (udpBindChannel != null && udpBindChannel.isOpen()) {
            udpBindChannel.eventLoop().execute(() -> {
                UdpRelayHandler relayHandler = udpBindChannel.pipeline().get(UdpRelayHandler.class);
                if (relayHandler != null) {
                    relayHandler.setState(SessionState.DISCONNECTED);
                }
            });
        }
    }
}

