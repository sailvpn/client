package com.illiad.proxy.handler.dtls;

import com.illiad.proxy.ParamBus;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NEED_TASK;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NEED_UNWRAP;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NEED_WRAP;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;

/**
 * A Netty handler that manages DTLS communication over UDP using SSLEngine.
 * Handles DTLS handshakes, JSSE-level record fragmentation, flight retransmission,
 * reusable handshake deadlines, and application data encryption/decryption.
 */
@Slf4j
public class DtlsHandler extends ChannelDuplexHandler {

    private static final int FRAGMENT_SIZE = 900;
    private static final int MAX_PENDING_HANDSHAKE_PACKETS = 32;
    private static final long RETRANSMIT_INTERVAL_MS = 1000;
    private static final long HANDSHAKE_TIMEOUT_SEC = 10;

    private static final ExecutorService sslTaskExecutor = Executors.newCachedThreadPool();

    private final ParamBus bus;
    private final ByteBuffer emptyBuffer = ByteBuffer.allocate(0);
    private final Promise<Channel> handshakePromise = new LazyChannelPromise();
    private final Object outboundLock = new Object();

    private SSLEngine sslEngine;
    private volatile ChannelHandlerContext context;
    private ScheduledFuture<?> timeoutFuture;

    // Queue for inbound packets arriving while delegated SSL tasks run on background threads
    private boolean taskRunning = false;
    private final Queue<DatagramPacket> pendingHandshakePackets = new ArrayDeque<>();


    // DTLS retransmission state (RFC 6347 Section 4.2.4)
    private ScheduledFuture<?> retransmitFuture;
    private List<ByteBuf> outboundMessageFragments; // Completed flight kept for retransmission
    private List<ByteBuf> currentFlightFragments;   // Accumulator for an in-progress handshake flight
    private volatile InetSocketAddress lastRecipient;
    private volatile InetSocketAddress lastSender;

    public DtlsHandler(ParamBus bus) {
        this.bus = bus;
    }

    /**
     * DtlsHandler is added AFTER the channel is already active,
     * so channelActive() will not be triggered automatically.
     */
    @Override
    public void handlerAdded(final ChannelHandlerContext ctx) {
        this.context = ctx;
        try {
            sslEngine = bus.cert.dtlsCtx.createSSLEngine();

            String sni = bus.params.getSni();
            if (sni == null || sni.isEmpty()) {
                sni = bus.params.getRemoteHost();
            }
            if (sni == null || sni.isEmpty()) {
                context.fireExceptionCaught(new IllegalArgumentException("Invalid SNI or hostname"));
                return;
            }

            List<SNIServerName> serverNames = Collections.singletonList(new SNIHostName(sni));
            SSLParameters params = sslEngine.getSSLParameters();
            params.setServerNames(serverNames);
            // Let JSSE fragment DTLS records cleanly at valid record boundaries
            params.setMaximumPacketSize(FRAGMENT_SIZE);
            sslEngine.setSSLParameters(params);

            sslEngine.setUseClientMode(true);
            sslEngine.beginHandshake();

            // Kick off initial ClientHello flight (arms handshake timeout automatically)
            doHandshake(null);

        } catch (Exception e) {
            cleanup();
            context.fireExceptionCaught(e);
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        cleanup();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof DatagramPacket packet)) {
            ctx.fireChannelRead(msg);
            return;
        }

        if (sslEngine.getHandshakeStatus() == NOT_HANDSHAKING) {
            decrypt(packet);
        } else {
            doHandshake(packet);
        }
    }

    /**
     * Decrypts application data datagrams and forwards plaintexts downstream.
     * Ignores SSLException from residual/stale handshake datagrams over UDP
     * instead of tearing down the active session.
     */
    private void decrypt(DatagramPacket packet) {
        ByteBuffer netIn = packet.content().nioBuffer();
        int maxAppSize = sslEngine.getSession().getApplicationBufferSize();

        try {
            while (netIn.hasRemaining()) {
                ByteBuf appInBuf = context.alloc().directBuffer(maxAppSize);
                ByteBuffer appIn = appInBuf.nioBuffer(0, maxAppSize);

                try {
                    SSLEngineResult result = sslEngine.unwrap(netIn, appIn);
                    Status status = result.getStatus();
                    HandshakeStatus hsStatus = result.getHandshakeStatus();

                    if (status == Status.OK) {
                        int bytesProduced = result.bytesProduced();
                        if (bytesProduced > 0) {
                            appInBuf.writerIndex(bytesProduced);
                            context.fireChannelRead(new DatagramPacket(appInBuf, packet.recipient(), packet.sender()));
                            appInBuf = null; // Ownership transferred to next handler
                        }
                    } else if (status == Status.BUFFER_OVERFLOW) {
                        maxAppSize = sslEngine.getSession().getApplicationBufferSize();
                        continue;
                    } else if (status == Status.CLOSED) {
                        log.info("DTLS session closed by peer");
                        cleanup();
                        context.close();
                        break;
                    } else if (status == Status.BUFFER_UNDERFLOW) {
                        // Incomplete trailing DTLS record in datagram; discard remainder
                        break;
                    }

                    // Handle peer's retransmitted final Finished flight (NEED_WRAP)
                    // or post-handshake messages (e.g., TLS 1.3 NewSessionTicket / KeyUpdate)
                    if (hsStatus != NOT_HANDSHAKING) {
                        doHandshake(null);
                        break;
                    }
                } finally {
                    if (appInBuf != null) {
                        appInBuf.release();
                    }
                }
            }
        } catch (SSLException e) {
            // Do NOT close the channel on inbound UDP unwrap errors:
            // residual handshake packets, replays, or corrupt datagrams are expected over UDP.
            log.debug("Ignoring inbound DTLS unwrap error (likely residual/stale packet): {}", e.getMessage());
        } finally {
            packet.release();
        }
    }

    /**
     * Advances the DTLS handshake state machine using a unified FIFO queue for all inbound datagrams.
     *
     * @param incomingPacket Incoming DatagramPacket, or null when initiated locally or resuming after NEED_TASK.
     */
    private void doHandshake(DatagramPacket incomingPacket) {
        if (incomingPacket != null) {
            if (pendingHandshakePackets.size() >= MAX_PENDING_HANDSHAKE_PACKETS) {
                log.debug("Dropping excess handshake datagram: queue full");
                incomingPacket.release();
                return;
            }
            pendingHandshakePackets.offer(incomingPacket);
        }

        if (taskRunning) {
            return;
        }

        armHandshakeTimeout();

        DatagramPacket currentPacket = null;
        ByteBuffer netIn = null;
        // Client: (InetSocketAddress) context.channel().remoteAddress(); Server: peerAddress
        InetSocketAddress peer = (InetSocketAddress) context.channel().remoteAddress();
        InetSocketAddress local = null;

        int maxAppSize = sslEngine.getSession().getApplicationBufferSize();
        ByteBuf appInBuf = context.alloc().directBuffer(maxAppSize);

        try {
            HandshakeStatus hsStatus = sslEngine.getHandshakeStatus();

            while (hsStatus != NOT_HANDSHAKING) {
                if (hsStatus == NEED_UNWRAP) {
                    // Pull next queued datagram only when the current datagram is fully drained
                    while (netIn == null || !netIn.hasRemaining()) {
                        if (currentPacket != null) {
                            currentPacket.release();
                            currentPacket = null;
                        }
                        currentPacket = pendingHandshakePackets.poll();
                        if (currentPacket == null) {
                            break;
                        }
                        netIn = currentPacket.content().nioBuffer();
                        if (currentPacket.sender() != null) {
                            peer = currentPacket.sender();
                        }
                    }

                    if (netIn == null || !netIn.hasRemaining()) {
                        break; // Queue is empty; wait for the next inbound datagram
                    }

                    ByteBuffer appIn = appInBuf.nioBuffer(0, maxAppSize);
                    SSLEngineResult result = sslEngine.unwrap(netIn, appIn);
                    Status uStatus = result.getStatus();

                    if (uStatus == Status.BUFFER_UNDERFLOW) {
                        // Incomplete trailing record; discard remainder and try next queued packet
                        netIn.position(netIn.limit());
                        continue;
                    } else if (uStatus == Status.BUFFER_OVERFLOW) {
                        appInBuf.release();
                        maxAppSize = sslEngine.getSession().getApplicationBufferSize();
                        appInBuf = context.alloc().directBuffer(maxAppSize);
                        continue;
                    } else if (uStatus == Status.CLOSED) {
                        log.info("DTLS engine closed during handshake");
                        cleanup();
                        context.close();
                        return;
                    }

                    int bytesProduced = result.bytesProduced();
                    if (bytesProduced > 0) {
                        // In-flight application datagram decrypted during a post-handshake phase
                        appInBuf.writerIndex(bytesProduced);
                        context.fireChannelRead(new DatagramPacket(appInBuf, local, peer));
                        appInBuf = context.alloc().directBuffer(maxAppSize);
                    } else {
                        // Valid handshake record processed — stop retransmitting our previous flight
                        cancelRetransmission();
                    }

                } else if (hsStatus == NEED_UNWRAP_AGAIN) {
                    ByteBuffer appIn = appInBuf.nioBuffer(0, maxAppSize);
                    SSLEngineResult result = sslEngine.unwrap(emptyBuffer, appIn);
                    Status uStatus = result.getStatus();

                    if (uStatus == Status.BUFFER_UNDERFLOW) {
                        break;
                    } else if (uStatus == Status.BUFFER_OVERFLOW) {
                        appInBuf.release();
                        maxAppSize = sslEngine.getSession().getApplicationBufferSize();
                        appInBuf = context.alloc().directBuffer(maxAppSize);
                        continue;
                    } else if (uStatus == Status.CLOSED) {
                        log.info("DTLS engine closed during handshake unwrap_again");
                        cleanup();
                        context.close();
                        return;
                    }

                    int bytesProduced = result.bytesProduced();
                    if (bytesProduced > 0) {
                        appInBuf.writerIndex(bytesProduced);
                        context.fireChannelRead(new DatagramPacket(appInBuf, local, peer));
                        appInBuf = context.alloc().directBuffer(maxAppSize);
                    }

                } else if (hsStatus == NEED_WRAP) {
                    wrapAndSendHandshakeRecord(peer, local);

                } else if (hsStatus == NEED_TASK) {
                    List<Runnable> tasks = new ArrayList<>();
                    Runnable task;
                    while ((task = sslEngine.getDelegatedTask()) != null) {
                        tasks.add(task);
                    }

                    if (!tasks.isEmpty()) {
                        taskRunning = true;
                        AtomicInteger remainingTasks = new AtomicInteger(tasks.size());
                        for (Runnable currentTask : tasks) {
                            sslTaskExecutor.execute(() -> {
                                try {
                                    currentTask.run();
                                } finally {
                                    if (remainingTasks.decrementAndGet() == 0) {
                                        context.executor().execute(() -> {
                                            taskRunning = false;
                                            doHandshake(null);
                                        });
                                    }
                                }
                            });
                        }
                        // Exit loop immediately while background tasks run
                        return;
                    }
                }

                hsStatus = sslEngine.getHandshakeStatus();
            }

            // If this turn generated outbound handshake records, flush and arm retransmission
            commitFlightRetransmission(peer, local);

            // Check if handshake (initial or post-handshake) is completely finished
            if (hsStatus == NOT_HANDSHAKING) {
                // Note: On server side, use stopRetransmitTimer() here to keep RFC 6347 last-flight retention
                cancelRetransmission();
                cancelHandshakeTimeout();

                if (handshakePromise.trySuccess(context.channel())) {
                    log.info("DTLS handshake completed for channel {}", context.channel());
                }

                // Forward any early application packets that arrived right behind Finished
                DatagramPacket earlyAppPacket;
                while ((earlyAppPacket = pendingHandshakePackets.poll()) != null) {
                    decrypt(earlyAppPacket);
                }
            }

        } catch (SSLException e) {
            log.debug("Ignoring DTLS exception during handshake: {}", e.getMessage());
        } finally {
            appInBuf.release();
            if (currentPacket != null) {
                currentPacket.release();
            }
        }
    }

    /**
     * Wraps a single JSSE-sized DTLS handshake record, writes it to the channel,
     * and records a copy in the current handshake flight for retransmission.
     */
    private void wrapAndSendHandshakeRecord(InetSocketAddress recipient, InetSocketAddress sender) throws SSLException {
        synchronized (outboundLock) {
            int maxPacketSize = sslEngine.getSession().getPacketBufferSize();
            ByteBuf netOutBuf = context.alloc().directBuffer(maxPacketSize);
            ByteBuffer netOut = netOutBuf.nioBuffer(0, maxPacketSize);

            try {
                SSLEngineResult result = sslEngine.wrap(emptyBuffer, netOut);
                Status wStatus = result.getStatus();

                if (wStatus == Status.OK) {
                    int bytesProduced = result.bytesProduced();
                    if (bytesProduced > 0) {
                        netOutBuf.writerIndex(bytesProduced);
                        if (currentFlightFragments == null) {
                            currentFlightFragments = new ArrayList<>();
                        }
                        currentFlightFragments.add(netOutBuf.retainedDuplicate());
                        context.write(new DatagramPacket(netOutBuf, recipient, sender));
                        netOutBuf = null; // Ownership transferred to Netty outbound pipeline
                    }
                } else if (wStatus == Status.BUFFER_OVERFLOW) {
                    throw new SSLException("Handshake output buffer overflow");
                } else if (wStatus == Status.CLOSED) {
                    throw new SSLException("SSL engine closed during handshake wrap");
                }
            } finally {
                if (netOutBuf != null) {
                    netOutBuf.release();
                }
            }
        }
    }

    /**
     * Encrypts outgoing application data datagrams and sends them over the channel.
     * Loops until all bytes in packet.content() are wrapped into JSSE-sized DTLS records.
     */
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof DatagramPacket packet)) {
            ctx.write(msg, promise);
            return;
        }

        synchronized (outboundLock) {
            try {
                if (sslEngine.getHandshakeStatus() != NOT_HANDSHAKING) {
                    promise.setFailure(new IllegalStateException("DTLS handshake not completed"));
                    return;
                }

                ByteBuffer appOut = packet.content().nioBuffer();
                if (!appOut.hasRemaining()) {
                    promise.setSuccess();
                    return;
                }

                int maxPacketSize = sslEngine.getSession().getPacketBufferSize();

                while (appOut.hasRemaining()) {
                    ByteBuf netOutBuf = ctx.alloc().directBuffer(maxPacketSize);
                    ByteBuffer netOut = netOutBuf.nioBuffer(0, maxPacketSize);

                    try {
                        SSLEngineResult result = sslEngine.wrap(appOut, netOut);
                        Status status = result.getStatus();

                        if (status == Status.OK) {
                            int bytesProduced = result.bytesProduced();
                            if (bytesProduced > 0) {
                                netOutBuf.writerIndex(bytesProduced);
                                // Complete caller's promise only on the final DTLS record
                                ChannelPromise writePromise = appOut.hasRemaining() ? ctx.voidPromise() : promise;
                                ctx.write(new DatagramPacket(netOutBuf, packet.recipient(), null), writePromise);
                                netOutBuf = null; // Ownership transferred to Netty outbound pipeline
                            } else if (!appOut.hasRemaining()) {
                                promise.setSuccess();
                            }
                        } else if (status == Status.BUFFER_OVERFLOW) {
                            maxPacketSize = sslEngine.getSession().getPacketBufferSize();
                            continue;
                        } else {
                            promise.setFailure(new SSLException("Encryption failed: " + status));
                            break;
                        }
                    } finally {
                        if (netOutBuf != null) {
                            netOutBuf.release();
                        }
                    }
                }
            } catch (SSLException e) {
                promise.setFailure(e);
                ctx.fireExceptionCaught(e);
            } finally {
                packet.release();
            }
        }
    }

    // =================================================================
    // DTLS Handshake Deadline & Retransmission (RFC 6347 Section 4.2.4)
    // =================================================================

    /**
     * Arms the handshake deadline timer if one is not already active.
     * Applies to both initial handshakes and post-handshake renegotiations/key updates.
     */
    private void armHandshakeTimeout() {
        if (timeoutFuture != null && !timeoutFuture.isDone()) {
            return; // Timer is already running for the current handshake phase
        }

        timeoutFuture = context.executor().schedule(() -> {
            if (sslEngine.getHandshakeStatus() != NOT_HANDSHAKING) {
                SSLException timeout = new SSLHandshakeException("DTLS handshake timeout");
                log.error("DTLS handshake timeout for channel {}", context.channel());
                handshakePromise.tryFailure(timeout);
                cleanup();
                context.close();
            }
        }, HANDSHAKE_TIMEOUT_SEC, TimeUnit.SECONDS);
    }

    /**
     * Cancels the active handshake deadline timer once NOT_HANDSHAKING is reached.
     */
    private void cancelHandshakeTimeout() {
        if (timeoutFuture != null) {
            timeoutFuture.cancel(false);
            timeoutFuture = null;
        }
    }

    /**
     * Flushes any outbound handshake records generated during this turn and
     * arms the periodic retransmission timer for the complete flight.
     */
    private void commitFlightRetransmission(InetSocketAddress recipient, InetSocketAddress sender) {
        if (currentFlightFragments == null || currentFlightFragments.isEmpty()) {
            return;
        }

        context.flush();

        // Cancel and release the previous flight BEFORE assigning the new one
        cancelRetransmission();

        outboundMessageFragments = currentFlightFragments;
        currentFlightFragments = null;
        lastRecipient = recipient;
        lastSender = sender;

        if (sslEngine.getHandshakeStatus() != NOT_HANDSHAKING) {
            retransmitFuture = context.executor().scheduleAtFixedRate(() -> {
                if (sslEngine.getHandshakeStatus() != NOT_HANDSHAKING) {
                    retransmitLastMessage();
                }
            }, RETRANSMIT_INTERVAL_MS, RETRANSMIT_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Retransmits all DTLS records belonging to the last outbound handshake flight.
     */
    private void retransmitLastMessage() {
        if (outboundMessageFragments == null || lastRecipient == null) {
            return;
        }

        for (ByteBuf fragment : outboundMessageFragments) {
            context.write(new DatagramPacket(fragment.retainedDuplicate(), lastRecipient, lastSender));
        }
        context.flush();
    }

    /**
     * Cancels the retransmission timer and releases all retained flight buffers.
     */
    private void cancelRetransmission() {
        if (retransmitFuture != null) {
            retransmitFuture.cancel(false);
            retransmitFuture = null;
        }
        if (outboundMessageFragments != null) {
            for (ByteBuf buf : outboundMessageFragments) {
                buf.release();
            }
            outboundMessageFragments = null;
        }
    }

    /**
     * Releases all timers, retained buffers, and SSLEngine resources.
     */
    private void cleanup() {
        taskRunning = false;
        DatagramPacket pending;
        while ((pending = pendingHandshakePackets.poll()) != null) {
            pending.release();
        }
        cancelHandshakeTimeout();
        cancelRetransmission();
        if (currentFlightFragments != null) {
            for (ByteBuf buf : currentFlightFragments) {
                buf.release();
            }
            currentFlightFragments = null;
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cleanup();
        try {
            if (sslEngine != null) {
                sslEngine.closeOutbound();
            }
        } catch (Exception e) {
            log.warn("Error closing SSL engine", e);
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        cleanup();
        log.error("Exception in DTLS handler", cause);
        ctx.close();
    }

    public Future<Channel> handshakeFuture() {
        return handshakePromise;
    }

    /**
     * Lazy promise that delays executor resolution until handler is added to the pipeline.
     */
    private final class LazyChannelPromise extends DefaultPromise<Channel> {

        @Override
        protected EventExecutor executor() {
            if (context == null) {
                throw new IllegalStateException("Handler not added to pipeline");
            }
            return context.executor();
        }

        @Override
        protected void checkDeadLock() {
            if (context == null) {
                return;
            }
            super.checkDeadLock();
        }
    }
}
