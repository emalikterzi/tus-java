package com.emtdev.tus.examples.netty.advanced;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.http.TusHeaderNames;
import com.emtdev.tus.examples.customizations.AdvancedSetup;
import com.emtdev.tus.netty.TusNettyHandler;
import com.emtdev.tus.store.file.FileUploadStore;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.cors.CorsConfig;
import io.netty.handler.codec.http.cors.CorsConfigBuilder;
import io.netty.handler.codec.http.cors.CorsHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The advanced Netty example: an application's own Netty server with tus on {@code /files} next to
 * its other routes, and every customization point in use ({@link AdvancedSetup}). Shows what a
 * production pipeline adds around {@link TusNettyHandler}: connection idle timeout, CORS, an
 * expiration sweep and a graceful shutdown.
 *
 * <pre>
 * curl -X POST localhost:1080/files -H 'Tus-Resumable: 1.0.0' -H 'Authorization: Bearer alice-key' \
 *      -H 'Upload-Length: 5' -H "Upload-Metadata: filename $(printf a.txt | base64)"
 * curl localhost:1080/admin/metrics
 * </pre>
 */
public final class AdvancedNettyServer implements AutoCloseable {

    private final AdvancedSetup setup;
    private final TusServer tus;
    private final EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final EventLoopGroup workers = new MultiThreadIoEventLoopGroup(0, NioIoHandler.newFactory());
    private final ScheduledExecutorService sweeper =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("tus-expiration").factory());
    private final Channel channel;

    public AdvancedNettyServer(InetSocketAddress address, Path directory, String allowedOrigin,
                               Duration progressInterval) throws IOException, InterruptedException {
        setup = new AdvancedSetup("/files", directory, "change-me: a stable secret from your configuration",
                progressInterval);
        FileUploadStore store = FileUploadStore.builder(directory)
                .filePermissions(PosixFilePermissions.fromString("rw-r-----"))
                .directoryPermissions(PosixFilePermissions.fromString("rwxr-x---"))
                .build();
        tus = setup.applyAll(TusServer.builder(store)).build();

        TusNettyHandler.Settings tusSettings = TusNettyHandler.settings(tus)
                .pathPrefix("/files") // a custom UploadUrlResolver: tell the handler which paths are tus
                .executor(Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("tus-", 0).factory()))
                .watermarks(256 * 1024, 2 * 1024 * 1024)
                .bodyIdleTimeout(Duration.ofSeconds(30))
                .discard(8L << 20, Duration.ofSeconds(5))
                .build();
        CorsConfig cors = CorsConfigBuilder.forOrigin(allowedOrigin)
                .allowedRequestMethods(TusHeaderNames.CORS_ALLOWED_METHODS.stream().map(HttpMethod::valueOf)
                        .toArray(HttpMethod[]::new))
                .allowedRequestHeaders(TusHeaderNames.CORS_ALLOWED_HEADERS.toArray(String[]::new))
                .exposeHeaders(TusHeaderNames.CORS_EXPOSED_HEADERS.toArray(String[]::new))
                .maxAge(3600)
                .build();

        channel = new ServerBootstrap()
                .group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new IdleStateHandler(0, 0, 120, TimeUnit.SECONDS)) // connection timeout
                                .addLast(new CloseWhenIdle())
                                .addLast(new HttpServerCodec())
                                .addLast(new CorsHandler(cors))
                                .addLast(new TusNettyHandler(tusSettings)) // streams /files, passes the rest on
                                .addLast(new HttpObjectAggregator(64 * 1024)) // fine for the small admin routes
                                .addLast(new AdminRoutes());
                    }
                })
                .bind(address).sync().channel();

        sweeper.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.MINUTES);
    }

    public int port() {
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    public AdvancedSetup setup() {
        return setup;
    }

    /** Graceful: running uploads keep their bytes and answer 503, then the event loops stop. */
    @Override
    public void close() {
        sweeper.shutdownNow();
        try {
            tus.shutdown(Duration.ofSeconds(10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        channel.close().syncUninterruptibly();
        boss.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        workers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        setup.assembly.shutdown();
    }

    private void sweep() {
        try {
            tus.expireUploads(1000);
        } catch (IOException e) {
            System.getLogger(AdvancedNettyServer.class.getName()).log(System.Logger.Level.WARNING, "Expiration sweep failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws Exception {
        AdvancedNettyServer server = new AdvancedNettyServer(new InetSocketAddress(1080), Path.of("uploads"),
                "http://localhost:8080", Duration.ofSeconds(1));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "tus-shutdown"));
        System.out.println("advanced tus server on port " + server.port() + "; API keys: "
                + String.join(", ", AdvancedSetup.USERS.keySet()));
        server.channel.closeFuture().sync();
    }

    /** Closes connections that sent nothing for the IdleStateHandler's time. */
    private static final class CloseWhenIdle extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
            if (event instanceof IdleStateEvent) {
                ctx.close();
            } else {
                super.userEventTriggered(ctx, event);
            }
        }
    }

    /** The application's other routes: {@code GET /admin/metrics}, 404 for anything else. */
    private final class AdminRoutes extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
            boolean metrics = request.method().equals(HttpMethod.GET) && request.uri().equals("/admin/metrics");
            String body = metrics
                    ? setup.metrics.snapshot().entrySet().stream()
                            .map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining("\n", "", "\n"))
                    : "Not found\n";
            FullHttpResponse response = new DefaultFullHttpResponse(request.protocolVersion(),
                    metrics ? HttpResponseStatus.OK : HttpResponseStatus.NOT_FOUND,
                    Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
            HttpUtil.setContentLength(response, response.content().readableBytes());
            boolean keepAlive = HttpUtil.isKeepAlive(request);
            HttpUtil.setKeepAlive(response, keepAlive);
            var written = ctx.writeAndFlush(response);
            if (!keepAlive) {
                written.addListener(ChannelFutureListener.CLOSE);
            }
        }
    }
}
