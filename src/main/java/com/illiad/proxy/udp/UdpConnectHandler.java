package com.illiad.proxy.udp;

import com.illiad.proxy.ParamBus;
import com.illiad.proxy.socks.codec.PseudoResDecoder;
import com.illiad.proxy.socks.codec.V5ClientDecoder;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.socksx.v5.Socks5CommandRequest;
import io.netty.handler.ssl.SslHandler;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class UdpConnectHandler extends SimpleChannelInboundHandler<Socks5CommandRequest> {

    private final ParamBus bus;

    public UdpConnectHandler(ParamBus bus) {
        this.bus = bus;
    }

    @Override
    public void channelRead0(final ChannelHandlerContext ctx, final Socks5CommandRequest request) {
        // Remove this one-shot setup handler immediately so reconnects don't stack duplicates
        ctx.pipeline().remove(this);

        new Bootstrap().group(ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel sc) {
                    }
                })
                .connect(bus.params.getRemoteHost(), bus.params.getRemotePort())
                .addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        log.warn("Failed to connect upstream UDP_MUX TCP channel: {}", future.cause().getMessage());
                        resetUdpState();
                        return;
                    }

                    Channel ch = future.channel();
                    String sni = bus.params.getSni();
                    if (sni == null || sni.isEmpty()) {
                        sni = bus.params.getRemoteHost();
                    }
                    SslHandler sslHandler = bus.cert.sslCtx.newHandler(ch.alloc(), sni, bus.params.getRemotePort());
                    ChannelPipeline pipeline = ch.pipeline();
                    pipeline.addLast(sslHandler);

                    sslHandler.handshakeFuture().addListener(future1 -> {
                        if (!future1.isSuccess()) {
                            log.warn("TLS handshake failed for UDP_MUX channel: {}", future1.cause().getMessage());
                            bus.utils.closeOnFlush(ch);
                            resetUdpState();
                            return;
                        }

                        pipeline.addLast(bus.namer.generateName(), bus.v5ClientEncoder)
                                .addLast(new PseudoResDecoder())
                                .addLast(bus.namer.generateName(), new V5ClientDecoder(bus))
                                .addLast(bus.namer.generateName(), new UdpConAckHandler(bus))
                                .channel()
                                .writeAndFlush(request).addListener((ChannelFutureListener) future2 -> {
                                    if (!future2.isSuccess()) {
                                        log.warn("Failed to write UDP_MUX request: {}", future2.cause().getMessage());
                                        bus.utils.closeOnFlush(ch);
                                        resetUdpState();
                                    }
                                });
                    });
                });
    }

    private void resetUdpState() {
        bus.udp.clearBufferQueue();
        bus.udp.setState(SessionState.DISCONNECTED);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in UdpConnectHandler: {}", cause.getMessage());
        resetUdpState();
        // Do NOT close ctx.channel() — it is the shared local UDP listener socket
    }
}


