package com.illiad.proxy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.illiad.proxy.socks.codec.V5InitReqDecoder;
import com.illiad.proxy.http.FrontHandler;
import com.illiad.proxy.udp.UdpFrontendHandler;
import com.illiad.proxy.socks.handler.V5CommandHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class Starter {

    private final ParamBus bus;
    private final List<Channel> channels = new ArrayList<>();

    // Create separate, independent EventLoopGroups for each server
    private final EventLoopGroup socksBossGroup = new NioEventLoopGroup(1);
    private final EventLoopGroup socksWorkerGroup = new NioEventLoopGroup(2);

    private final EventLoopGroup udpWorkerGroup = new NioEventLoopGroup(2);

    private final EventLoopGroup httpBossGroup = new NioEventLoopGroup(1);
    private final EventLoopGroup httpWorkerGroup = new NioEventLoopGroup(2);

    public Starter(ParamBus bus) {
        this.bus = bus;

    }

    @PostConstruct
    public void startServers() throws InterruptedException, JsonProcessingException {
        // Initialize JWT token manager (acquire token and start renewal if needed)
        bus.tokenManager.initialize();

        startSocks();
        startHttp();
        startUdp();
    }

    @PreDestroy
    public void stopServers() {
        System.out.println("Shutting down Netty servers...");
        channels.forEach(Channel::close);
        socksWorkerGroup.shutdownGracefully();
        socksBossGroup.shutdownGracefully();
        httpWorkerGroup.shutdownGracefully();
        httpBossGroup.shutdownGracefully();
        udpWorkerGroup.shutdownGracefully();

        // Shutdown token manager
        bus.tokenManager.shutdown();
    }

    /**
     * Socks5 starter
     */
    private void startSocks() throws InterruptedException {
        ServerBootstrap bs = new ServerBootstrap();
        bs.group(socksBossGroup, socksWorkerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<NioSocketChannel>() {
                    @Override
                    protected void initChannel(NioSocketChannel ch) {
                        ChannelPipeline pipeline = ch.pipeline();
                        pipeline.addLast(bus.namer.generateName(), bus.v5ServerEncoder);
                        pipeline.addLast(bus.namer.generateName(), new V5InitReqDecoder());
                        pipeline.addLast(bus.namer.generateName(), new V5CommandHandler(bus));
                    }
                });

        Channel channel = bs.bind(bus.params.getLocalPort()).sync().channel();
        channels.add(channel);
        System.out.println("SOCKS5 server started on port " + bus.params.getLocalPort());
    }

    /**
     * HTTP starter
     */
    private void startHttp() throws InterruptedException {
        ServerBootstrap bh = new ServerBootstrap();
        bh.group(httpBossGroup, httpWorkerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("frontHandler", new FrontHandler(bus));
                    }
                });

        Channel channel = bh.bind(bus.params.getHttpPort()).sync().channel();
        channels.add(channel);
        System.out.println("HTTP server started on port " + bus.params.getHttpPort());
    }

    private void startUdp() throws InterruptedException {
        Bootstrap ub = new Bootstrap();
        ub.group(udpWorkerGroup)
                .channel(NioDatagramChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<NioDatagramChannel>() {
                    @Override
                    protected void initChannel(NioDatagramChannel ch) {
                        ch.pipeline().addLast(new UdpFrontendHandler(bus));
                    }
                });

        Channel channel = ub.bind(bus.params.getUdpport()).sync().channel();
        bus.udp.setFrontend(channel); // Initialize Frontend for UDP MUX
        channels.add(channel);
        System.out.println("UDP server started on port " + bus.params.getUdpport());
    }
}
