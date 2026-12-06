package com.illiad.proxy.handler.udp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.ReferenceCountUtil;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Data
@Slf4j
@Component
public class Udp {

    Channel frontend;
    Channel backend;
    private volatile SessionState state = SessionState.DISCONNECTED;
    private final AtomicInteger idGen = new AtomicInteger(1);

    record MuxSession(int id, InetSocketAddress clientAddr, AtomicLong lastActiveMs) {
    }

    private final Map<InetSocketAddress, MuxSession> addrToSession = new ConcurrentHashMap<>();
    private final Map<Integer, MuxSession> idToSession = new ConcurrentHashMap<>();
    // A thread-safe queue to buffer packets while the upstream handshake is in-flight
    private final Queue<ByteBuf> packetBuffer = new ConcurrentLinkedQueue<>();

    public int getId(InetSocketAddress sender) {
        MuxSession session = addrToSession.computeIfAbsent(sender, addr -> {
            int id = idGen.getAndIncrement();
            MuxSession s = new MuxSession(id, addr, new AtomicLong(System.currentTimeMillis()));
            idToSession.put(id, s);
            return s;
        });
        session.lastActiveMs().set(System.currentTimeMillis());
        return session.id();
    }

    public InetSocketAddress resolveClientAddr(int sessionId) {
        MuxSession session = idToSession.get(sessionId);
        if (session == null) return null;
        session.lastActiveMs().set(System.currentTimeMillis());
        return session.clientAddr();
    }

    public void flushQueue() {
        if (backend == null || !backend.isActive()) {
            this.state = SessionState.DISCONNECTED;
            clearBufferQueue();
            return;
        }

        while (backend.isWritable()) {
            ByteBuf byteBuf = packetBuffer.poll();
            if (byteBuf == null) break;

            if (!sendOutboundPacket(byteBuf)) {
                clearBufferQueue();
                break;
            }
        }
    }

    private boolean sendOutboundPacket(ByteBuf byteBuf) {
        if (backend == null || !backend.isActive()) {
            ReferenceCountUtil.release(byteBuf);
            this.state = SessionState.DISCONNECTED;
            return false;
        }

        backend.writeAndFlush(byteBuf).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                log.warn("Failed forwarding UDP packet via TCP channel {}: {}", backend, future.cause().getMessage());
                this.state = SessionState.DISCONNECTED;
                future.channel().close();
            }
        });
        return true;
    }

    void clearBufferQueue() {
        ByteBuf byteBuf;
        while ((byteBuf = packetBuffer.poll()) != null) {
            ReferenceCountUtil.release(byteBuf);
        }
    }

}
