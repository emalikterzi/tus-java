package com.emtdev.tus.examples.netty;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.netty.TusNettyHandler;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpDecoderConfig;
import io.netty.handler.codec.http.HttpServerCodec;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A standalone tus server: a Netty {@link ServerBootstrap} whose pipeline is an HTTP codec followed
 * by {@link TusNettyHandler}. To serve tus inside an existing Netty server, use the handler alone.
 *
 * <pre>{@code
 * TusServer tus = TusServer.builder(new FileUploadStore(Path.of("uploads"))).build();
 * try (TusNettyServer server = TusNettyServer.builder(tus).port(1080).start()) {
 *     server.awaitClose();
 * }
 * }</pre>
 */
public final class TusNettyServer implements AutoCloseable {

    private final EventLoopGroup boss;
    private final EventLoopGroup workers;
    private final Channel channel;

    private TusNettyServer(EventLoopGroup boss, EventLoopGroup workers, Channel channel) {
        this.boss = boss;
        this.workers = workers;
        this.channel = channel;
    }

    public static Builder builder(TusServer server) {
        return new Builder(server);
    }

    public int port() {
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    /** Blocks until the server channel is closed. */
    public void awaitClose() throws InterruptedException {
        channel.closeFuture().sync();
    }

    /** Stops accepting connections and shuts the event loops down without a quiet period. */
    @Override
    public void close() {
        close(Duration.ZERO, Duration.ofSeconds(10));
    }

    /**
     * @param quietPeriod time without new tasks before the event loops stop (Netty's graceful shutdown)
     * @param timeout     upper bound for the whole shutdown
     */
    public void close(Duration quietPeriod, Duration timeout) {
        channel.close().syncUninterruptibly();
        workers.shutdownGracefully(quietPeriod.toMillis(), timeout.toMillis(), TimeUnit.MILLISECONDS).syncUninterruptibly();
        boss.shutdownGracefully(quietPeriod.toMillis(), timeout.toMillis(), TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    public static final class Builder {

        private final TusServer server;
        private InetSocketAddress address = new InetSocketAddress(1080);
        private TusNettyHandler.Settings settings;
        private int workerThreads; // 0: Netty's default (2 x cores)
        private Supplier<HttpServerCodec> codec = Builder::defaultCodec;
        private Consumer<ChannelPipeline> beforeTus = pipeline -> { };
        private Consumer<ChannelPipeline> afterTus = pipeline -> { };

        private Builder(TusServer server) {
            this.server = Objects.requireNonNull(server, "server");
        }

        /** Port on all interfaces; 0 picks a free one. Default 1080. */
        public Builder port(int port) {
            this.address = new InetSocketAddress(port);
            return this;
        }

        public Builder address(InetSocketAddress address) {
            this.address = Objects.requireNonNull(address, "address");
            return this;
        }

        /** Handler settings; defaults to {@code TusNettyHandler.settings(server).build()}. */
        public Builder handlerSettings(TusNettyHandler.Settings settings) {
            this.settings = Objects.requireNonNull(settings, "settings");
            return this;
        }

        public Builder workerThreads(int workerThreads) {
            this.workerThreads = workerThreads;
            return this;
        }

        /**
         * HTTP codec per channel. The default allows 16 KiB of headers (Upload-Metadata can be
         * several KiB) and hands over body chunks of up to 64 KiB.
         */
        public Builder codec(Supplier<HttpServerCodec> codec) {
            this.codec = Objects.requireNonNull(codec, "codec");
            return this;
        }

        /** Handlers in front of the HTTP codec, e.g. an {@code SslHandler}. */
        public Builder beforeTus(Consumer<ChannelPipeline> beforeTus) {
            this.beforeTus = Objects.requireNonNull(beforeTus, "beforeTus");
            return this;
        }

        /** Handlers behind tus; they receive the requests the tus handler does not serve. */
        public Builder afterTus(Consumer<ChannelPipeline> afterTus) {
            this.afterTus = Objects.requireNonNull(afterTus, "afterTus");
            return this;
        }

        public TusNettyServer start() throws InterruptedException {
            TusNettyHandler.Settings handlerSettings = settings != null ? settings : TusNettyHandler.settings(server).build();
            EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
            EventLoopGroup workers = new MultiThreadIoEventLoopGroup(workerThreads, NioIoHandler.newFactory());
            try {
                Channel channel = new ServerBootstrap()
                        .group(boss, workers)
                        .channel(NioServerSocketChannel.class)
                        .option(ChannelOption.SO_BACKLOG, 1024)
                        .childOption(ChannelOption.TCP_NODELAY, true)
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel ch) {
                                ChannelPipeline pipeline = ch.pipeline();
                                beforeTus.accept(pipeline);
                                pipeline.addLast("http-codec", codec.get());
                                pipeline.addLast("tus", new TusNettyHandler(handlerSettings));
                                afterTus.accept(pipeline);
                            }
                        })
                        .bind(address).sync().channel();
                return new TusNettyServer(boss, workers, channel);
            } catch (RuntimeException | InterruptedException e) {
                boss.shutdownGracefully();
                workers.shutdownGracefully();
                throw e;
            }
        }

        private static HttpServerCodec defaultCodec() {
            return new HttpServerCodec(new HttpDecoderConfig()
                    .setMaxInitialLineLength(8192)
                    .setMaxHeaderSize(16 * 1024)
                    .setMaxChunkSize(64 * 1024));
        }
    }
}
