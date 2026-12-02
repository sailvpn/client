package com.illiad.proxy.handler.udp;

import com.illiad.proxy.ParamBus;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;

/**
 * Handles processing and high-speed routing of decrypted return UDP packets back to the local client.
 */
@Slf4j
public class ResHandler extends SimpleChannelInboundHandler<DatagramPacket> {
    private static final long IDLE_RENEW_INTERVAL_MS = 5_000L;

    private final ParamBus bus;
    private long lastIdleRenewMs = 0L;

    public ResHandler(ParamBus bus) {
        // Keep autoRelease as false because we manually manage packet reference counts
        super(false);
        this.bus = bus;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket res) {
        if (res == null) return;

        try {
            Aso aso = bus.asos.getAsobyForward(ctx.channel());
            if (aso == null) {
                return;
            }

            Channel bind = aso.getBind();
            InetSocketAddress clientSource = aso.getSource();
            if (bind != null && bind.isActive() && clientSource != null) {

                // Throttle TCP associate idle-timer renewals to once every 5s under heavy UDP load
                long now = System.currentTimeMillis();
                if (now - lastIdleRenewMs >= IDLE_RENEW_INTERVAL_MS) {
                    lastIdleRenewMs = now;
                    Channel fwdAssociate = aso.getFwdAssociate();
                    if (fwdAssociate != null && fwdAssociate.isActive()) {
                        fwdAssociate.writeAndFlush(Unpooled.EMPTY_BUFFER);
                    }
                    Channel associate = aso.getAssociate();
                    if (associate != null && associate.isActive()) {
                        associate.writeAndFlush(Unpooled.EMPTY_BUFFER);
                    }
                }

                DatagramPacket response = new DatagramPacket(
                        res.content().retain(),
                        clientSource
                );

                bind.writeAndFlush(response).addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        log.warn("Failed to relay return UDP packet to local client {}: {}",
                                clientSource, future.cause().getMessage());
                        bus.asos.removeAsoByBind(bind);
                    }
                });
            }
        } catch (Throwable t) {
            ctx.fireExceptionCaught(t);
        } finally {
            // Guaranteed single release of the incoming DatagramPacket
            ReferenceCountUtil.release(res);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("Exception in client ResHandler: {}", cause.getMessage());
        Aso aso = bus.asos.getAsobyForward(ctx.channel());
        if (aso != null) {
            bus.asos.removeAsoByBind(aso.getBind());
        } else {
            ctx.close();
        }
    }
}



