package com.emtdev.tus.netty;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.context.AttributeKey;
import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.http.UploadBody;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.socket.DuplexChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Predicate;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * tus for Netty, as a single handler: add it to your pipeline after your HTTP codec, and it serves
 * tus on its path while every other request passes on to your handlers unchanged.
 *
 * <pre>{@code
 * TusServer tus = TusServer.builder(new FileUploadStore(Path.of("uploads"))).build();
 * TusNettyHandler.Settings settings = TusNettyHandler.settings(tus).build(); // once, shared
 *
 * protected void initChannel(SocketChannel channel) {
 *     channel.pipeline()
 *            .addLast(new HttpServerCodec())
 *            .addLast(new TusNettyHandler(settings))   // serves /files, the tus base path
 *            .addLast(new MyApplicationHandler());     // everything else
 * }
 * }</pre>
 *
 * One instance per channel (it is stateful), right after the HTTP codec, without an
 * {@code HttpObjectAggregator} in front: bodies are streamed.
 * <p>
 * The event loop never blocks. Each request runs {@code TusServer.handle} on the configured
 * executor (a virtual thread by default); body chunks flow to it through a queue, and reading
 * pauses while more than the high watermark is queued. Requests on one connection are answered in
 * order: messages of a pipelined request that arrive before the previous response are held back
 * and replayed afterwards. Requests the config does not accept are passed to the next handler.
 * <p>
 * When a response leaves part of the body on the wire (an early 409, a cancelled upload), the
 * response goes out, the output is shut down, the rest is read and dropped within limits, and the
 * connection closes, so clients see the status instead of a connection reset.
 */
public class TusNettyHandler extends ChannelInboundHandlerAdapter {

    /**
     * The connection, for customization points ({@code TusRequestContext.attributes()}), e.g. to
     * read the TLS session. Do not read from or write to it: the handler owns both directions.
     */
    public static final AttributeKey<Channel> CHANNEL = AttributeKey.of("netty.channel", Channel.class);

    /** The request head as Netty decoded it, for customization points. */
    public static final AttributeKey<HttpRequest> HTTP_REQUEST = AttributeKey.of("netty.httpRequest", HttpRequest.class);

    private static final System.Logger LOG = System.getLogger(TusNettyHandler.class.getName());

    /** Runs requests when no executor is set: a virtual thread each, nothing idle to shut down. */
    private static final ExecutorService VIRTUAL_THREADS = Executors.newVirtualThreadPerTaskExecutor();

    private final Settings config;

    // everything below is confined to the event loop
    private ChannelHandlerContext ctx;
    private final ArrayDeque<Object> pending = new ArrayDeque<>();
    private NettyUploadBody body;
    private boolean passThrough;
    private boolean inFlight;
    private boolean keepAlive;
    private boolean headRequest;
    private HttpVersion version = HttpVersion.HTTP_1_1;
    private boolean expectContinue;
    private boolean continueSent;
    private boolean pausedForBackpressure;
    private boolean pausedForResponse;
    private boolean discarding;
    private long discarded;
    private ScheduledFuture<?> discardDeadline;

    /** Handler with default settings; the tus base path decides which requests it serves. */
    public TusNettyHandler(TusServer server) {
        this(settings(server).build());
    }

    /** Handler with shared settings; create the settings once, a handler per channel. */
    public TusNettyHandler(Settings settings) {
        this.config = Objects.requireNonNull(settings, "settings");
    }

    public static Settings.Builder settings(TusServer server) {
        return new Settings.Builder(server);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (discarding) {
            discard(msg);
        } else if (pausedForResponse || !pending.isEmpty()) {
            // the decoder keeps decoding buffered bytes even with autoRead off: hold a pipelined
            // request back until the current one is answered
            pending.add(msg);
        } else {
            dispatch(msg);
        }
    }

    private void dispatch(Object msg) {
        if (msg instanceof HttpRequest request) {
            boolean consumed = onRequest(request);
            if (consumed) {
                return; // handed on or answered, including a FullHttpRequest's content
            }
        }
        if (msg instanceof HttpContent content) {
            onContent(content);
        } else if (!(msg instanceof HttpRequest)) {
            ctx.fireChannelRead(msg);
        }
    }

    /** @return whether {@code msg} is fully dealt with (its content too, if it carries any) */
    private boolean onRequest(HttpRequest request) {
        if (inFlight) {
            // impossible with the pending queue; never interleave two requests
            ReferenceCountUtil.release(request);
            ctx.close();
            return true;
        }
        if (!config.accepts().test(request)) {
            passThrough = !(request instanceof LastHttpContent);
            ctx.fireChannelRead(request); // ownership passes on, content included
            return true;
        }
        passThrough = false;
        version = request.protocolVersion();
        keepAlive = HttpUtil.isKeepAlive(request);
        headRequest = request.method().equals(HttpMethod.HEAD);
        if (request.decoderResult().isFailure()) {
            TusResponse error = config.server().errorResponse(toTusRequest(request, UploadBody.empty()), 400,
                    "Malformed HTTP request");
            ReferenceCountUtil.release(request);
            respondAndClose(toHttpResponse(error, true));
            return true;
        }
        inFlight = true;
        expectContinue = HttpUtil.is100ContinueExpected(request);
        continueSent = false;

        OptionalLong length = HttpUtil.isTransferEncodingChunked(request)
                ? OptionalLong.empty()
                : OptionalLong.of(Math.max(0, HttpUtil.getContentLength(request, 0L)));
        NettyUploadBody uploadBody = new NettyUploadBody(length, config.bodyIdleTimeout(), config.lowWatermark(),
                new NettyUploadBody.Events() {
                    @Override
                    public void bodyWanted() {
                        ctx.executor().execute(() -> sendContinueIfExpected(self()));
                    }

                    @Override
                    public void drained() {
                        ctx.executor().execute(() -> resumeAfterDrain());
                    }
                });
        body = uploadBody;
        TusRequest tusRequest = toTusRequest(request, uploadBody);
        try {
            config.executor().execute(() -> handle(tusRequest, uploadBody));
        } catch (RejectedExecutionException e) {
            body = null;
            inFlight = false;
            uploadBody.releaseRemaining();
            respondAndClose(toHttpResponse(config.server().errorResponse(tusRequest, 503, "Server is shutting down"), true));
        }
        return false; // a FullHttpRequest's content still goes to onContent
    }

    private NettyUploadBody self() {
        return body;
    }

    /** Runs off the event loop; always ends in respond() or a closed channel, so nothing leaks. */
    private void handle(TusRequest request, NettyUploadBody uploadBody) {
        TusResponse response;
        try {
            response = config.server().handle(request);
        } catch (Throwable t) { // handle() never throws by contract; an Error still must not strand the connection
            LOG.log(System.Logger.Level.ERROR, "TusServer.handle failed", t);
            response = TusResponse.status(500).header("Tus-Resumable", TusServer.PROTOCOL_VERSION)
                    .body("Internal server error").build();
        }
        if (response.content() != null && !headRequest) {
            java.io.InputStream stream;
            try {
                stream = response.content().open(); // blocking: here, not on the event loop
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Download could not be opened", e);
                stream = null;
                response = config.server().errorResponse(request, 500, "Content could not be read");
            }
            if (stream != null) {
                java.io.InputStream content = stream;
                TusResponse head = response;
                try {
                    ctx.executor().execute(() -> respondStreaming(uploadBody, head, content));
                } catch (RejectedExecutionException e) {
                    closeQuietly(content);
                    uploadBody.releaseRemaining();
                    ctx.channel().close();
                }
                return;
            }
        }
        TusResponse answer = response;
        try {
            ctx.executor().execute(() -> respond(uploadBody, answer));
        } catch (RejectedExecutionException e) {
            uploadBody.releaseRemaining(); // the event loop is gone: the channel goes with it
            ctx.channel().close();
        }
    }

    private void onContent(HttpContent content) {
        if (passThrough) {
            if (content instanceof LastHttpContent) {
                passThrough = false;
            }
            ctx.fireChannelRead(content);
            return;
        }
        NettyUploadBody current = body;
        if (current == null) {
            ReferenceCountUtil.release(content); // body of a request already answered
            return;
        }
        if (content.decoderResult().isFailure()) {
            ReferenceCountUtil.release(content);
            current.fail(new IOException("Malformed request body: " + content.decoderResult().cause()));
            return;
        }
        ByteBuf bytes = content.content();
        long queued = current.offer(bytes.retain());
        if (content instanceof LastHttpContent last) {
            current.end(toTusHeaders(last.trailingHeaders()));
            pausedForResponse = true; // the next request waits for this response
        }
        ReferenceCountUtil.release(content);
        if (queued > config.highWatermark() && !pausedForBackpressure && current.pauseIfAboveLowWatermark()) {
            pausedForBackpressure = true;
        }
        updateAutoRead();
    }

    /** Only while the request is still unanswered: never a 100 after the final response. */
    private void sendContinueIfExpected(NettyUploadBody current) {
        if (current != null && inFlight && expectContinue && !continueSent && ctx.channel().isActive()) {
            continueSent = true;
            ctx.writeAndFlush(new DefaultFullHttpResponse(version, HttpResponseStatus.CONTINUE));
        }
    }

    private void resumeAfterDrain() {
        if (pausedForBackpressure) {
            pausedForBackpressure = false;
            updateAutoRead();
        }
    }

    private void updateAutoRead() {
        boolean read = discarding || (!pausedForBackpressure && !pausedForResponse);
        if (ctx.channel().config().isAutoRead() != read) {
            ctx.channel().config().setAutoRead(read);
        }
    }

    // ------------------------------------------------------------ response

    private void respond(NettyUploadBody answered, TusResponse response) {
        answered.releaseRemaining();
        if (body != answered) {
            return; // the channel closed meanwhile
        }
        body = null;
        inFlight = false;
        // reusable only once this request's body fully arrived (bytes the core skipped were
        // released); otherwise the rest is still on the wire
        boolean reusable = keepAlive && answered.producerEnded();
        FullHttpResponse httpResponse = toHttpResponse(response, !reusable);
        if (!reusable) {
            if (answered.producerEnded()) {
                releasePending(); // nothing left on the wire: plain close
                ctx.writeAndFlush(httpResponse).addListener(io.netty.channel.ChannelFutureListener.CLOSE);
            } else {
                respondAndClose(httpResponse);
            }
            return;
        }
        ctx.writeAndFlush(httpResponse);
        continueWithNextRequest();
    }

    private void continueWithNextRequest() {
        pausedForResponse = false;
        pausedForBackpressure = false;
        while (!pausedForResponse && !discarding && !pending.isEmpty()) {
            dispatch(pending.poll()); // pipelined requests, in order
        }
        updateAutoRead();
    }

    /**
     * A streamed body (downloads): headers on the event loop, then the bytes are copied on the
     * executor, each chunk waiting for the previous write, so a slow client never fills memory.
     * Pipelined requests wait until the last chunk is out.
     */
    private void respondStreaming(NettyUploadBody answered, TusResponse response, java.io.InputStream content) {
        answered.releaseRemaining();
        if (body != answered) {
            closeQuietly(content);
            return;
        }
        body = null;
        inFlight = false;
        boolean reusable = keepAlive && answered.producerEnded();
        long length = response.content().length();
        io.netty.handler.codec.http.HttpResponse head =
                new io.netty.handler.codec.http.DefaultHttpResponse(version, status(response.status()));
        for (String name : response.headers().names()) {
            head.headers().add(name, response.headers().all(name));
        }
        HttpUtil.setContentLength(head, length);
        HttpUtil.setKeepAlive(head, reusable);
        ctx.writeAndFlush(head);
        try {
            config.executor().execute(() -> copy(content, length, reusable));
        } catch (RejectedExecutionException e) {
            closeQuietly(content);
            ctx.close();
        }
    }

    private void copy(java.io.InputStream content, long length, boolean reusable) {
        long left = length;
        try (content) {
            byte[] chunk = new byte[64 * 1024];
            while (left > 0) {
                int read = content.read(chunk, 0, (int) Math.min(chunk.length, left));
                if (read < 0) {
                    throw new IOException("Content ended " + left + " bytes early");
                }
                left -= read;
                io.netty.channel.ChannelFuture written = ctx.writeAndFlush(
                        new io.netty.handler.codec.http.DefaultHttpContent(Unpooled.copiedBuffer(chunk, 0, read)));
                if (!written.await().isSuccess()) {
                    return; // the client went away; the channel is closing
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Download failed after the headers were sent; closing", e);
            ctx.close(); // the status is out: a short body plus a closed connection tells the client
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ctx.close();
            return;
        }
        ctx.executor().execute(() -> {
            if (!reusable) {
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(io.netty.channel.ChannelFutureListener.CLOSE);
                return;
            }
            ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            continueWithNextRequest();
        });
    }

    private static void closeQuietly(java.io.InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    /** Sends a final response, shuts the output down, drops what the client still sends, closes. */
    private void respondAndClose(FullHttpResponse response) {
        releasePending();
        body = null;
        inFlight = false;
        discarding = true;
        discarded = 0;
        ctx.writeAndFlush(response).addListener(written -> {
            if (!written.isSuccess() || !(ctx.channel() instanceof DuplexChannel duplex) || config.discardLimit() == 0) {
                ctx.close();
                return;
            }
            duplex.shutdownOutput().addListener(shut -> {
                if (!shut.isSuccess()) {
                    ctx.close();
                    return;
                }
                discardDeadline = ctx.executor().schedule(() -> {
                    ctx.close();
                }, config.discardTimeout().toMillis(), TimeUnit.MILLISECONDS);
                updateAutoRead();
            });
        });
        updateAutoRead();
    }

    private void discard(Object msg) {
        if (msg instanceof HttpContent content) {
            discarded += content.content().readableBytes();
        }
        boolean last = msg instanceof LastHttpContent;
        ReferenceCountUtil.release(msg);
        if (last || discarded > config.discardLimit()) {
            ctx.close();
        }
    }

    private FullHttpResponse toHttpResponse(TusResponse response, boolean close) {
        byte[] content = headRequest ? new byte[0] : response.body().getBytes(StandardCharsets.UTF_8);
        FullHttpResponse httpResponse = new DefaultFullHttpResponse(version, status(response.status()),
                content.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(content));
        HttpHeaders headers = httpResponse.headers();
        for (String name : response.headers().names()) {
            headers.add(name, response.headers().all(name));
        }
        if (content.length > 0) {
            headers.set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        }
        if (!headRequest && response.status() != 204 && response.status() >= 200) {
            HttpUtil.setContentLength(httpResponse, content.length);
        }
        HttpUtil.setKeepAlive(httpResponse, !close); // Connection: close, or keep-alive for HTTP/1.0
        return httpResponse;
    }

    /** Netty knows most reason phrases; tus adds 460. Override for custom phrases. */
    protected HttpResponseStatus status(int code) {
        return code == 460 ? new HttpResponseStatus(460, "Checksum Mismatch") : HttpResponseStatus.valueOf(code);
    }

    // ------------------------------------------------------------ lifecycle

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        reset(new ClosedChannelException());
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.log(System.Logger.Level.DEBUG, "Closing channel after error", cause);
        reset(cause instanceof IOException io ? io : new IOException(cause));
        ctx.close();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        reset(new IOException("tus handler removed"));
    }

    private void reset(IOException cause) {
        NettyUploadBody current = body;
        body = null;
        if (current != null && !current.producerEnded()) {
            current.fail(cause); // the request commits what arrived (spec: store as much as possible)
        }
        releasePending();
        if (discardDeadline != null) {
            discardDeadline.cancel(false);
        }
    }

    private void releasePending() {
        for (Object msg = pending.poll(); msg != null; msg = pending.poll()) {
            ReferenceCountUtil.release(msg);
        }
    }

    // ------------------------------------------------------------ translation

    private TusRequest toTusRequest(HttpRequest request, UploadBody uploadBody) {
        TusHeaders headers = toTusHeaders(request.headers());
        Attributes attributes = new Attributes();
        attributes.put(CHANNEL, ctx.channel());
        attributes.put(HTTP_REQUEST, request);
        SocketAddress remote = ctx.channel().remoteAddress();
        Optional<InetSocketAddress> remoteAddress = remote instanceof InetSocketAddress inet
                ? Optional.of(inet) : Optional.empty();
        String method = request.method().name();
        String uri = request.uri();
        String scheme = ctx.pipeline().get(SslHandler.class) != null ? "https" : "http"; // TLS in this pipeline
        return new TusRequest() {
            @Override
            public String method() {
                return method;
            }

            @Override
            public String uri() {
                return uri;
            }

            @Override
            public TusHeaders headers() {
                return headers;
            }

            @Override
            public String scheme() {
                return scheme;
            }

            @Override
            public Optional<InetSocketAddress> remoteAddress() {
                return remoteAddress;
            }

            @Override
            public Attributes attributes() {
                return attributes;
            }

            @Override
            public UploadBody body() {
                return uploadBody;
            }
        };
    }

    private static TusHeaders toTusHeaders(HttpHeaders headers) {
        TusHeaders.Builder builder = TusHeaders.builder();
        for (Map.Entry<String, String> header : headers) {
            builder.add(header.getKey(), header.getValue());
        }
        return builder.build();
    }

    /**
     * How the handler behaves; immutable, so one instance serves all channels.
     *
     * @param server          the tus engine
     * @param accepts         which requests are tus requests; the rest pass to the next handler
     * @param executor        runs {@code TusServer.handle}, which blocks on the body; never an event loop
     * @param highWatermark   queued body bytes above which the channel stops reading (backpressure)
     * @param lowWatermark    queued body bytes at or below which it reads again
     * @param bodyIdleTimeout how long a body may send nothing before the request fails (spec P-06)
     * @param discardLimit    body bytes still read and dropped after an early response, before the
     *                        connection closes, so the client sees the status instead of a reset
     * @param discardTimeout  how long to keep reading and dropping them
     */
    public record Settings(TusServer server,
                           Predicate<HttpRequest> accepts,
                           ExecutorService executor,
                           int highWatermark,
                           int lowWatermark,
                           Duration bodyIdleTimeout,
                           long discardLimit,
                           Duration discardTimeout) {

        public Settings {
            Objects.requireNonNull(server, "server");
            Objects.requireNonNull(accepts, "accepts");
            Objects.requireNonNull(executor, "executor");
            Objects.requireNonNull(bodyIdleTimeout, "bodyIdleTimeout");
            Objects.requireNonNull(discardTimeout, "discardTimeout");
            if (lowWatermark < 0 || highWatermark <= lowWatermark) {
                throw new IllegalArgumentException("Need 0 <= lowWatermark < highWatermark");
            }
            if (discardLimit < 0) {
                throw new IllegalArgumentException("discardLimit must not be negative");
            }
        }

        public static final class Builder {

            private final TusServer server;
            private Predicate<HttpRequest> accepts;
            private ExecutorService executor = VIRTUAL_THREADS;
            private int highWatermark = 1024 * 1024;
            private int lowWatermark = 256 * 1024;
            private Duration bodyIdleTimeout = Duration.ofSeconds(30);
            private long discardLimit = 4L * 1024 * 1024;
            private Duration discardTimeout = Duration.ofSeconds(2);

            private Builder(TusServer server) {
                this.server = Objects.requireNonNull(server, "server");
            }

            /**
             * Serve only requests under {@code prefix}, e.g. {@code "/files"}. Defaults to the base
             * path of the server's {@code PathUploadUrlResolver}; with another resolver, to every
             * request.
             */
            public Builder pathPrefix(String prefix) {
                this.accepts = underPath(prefix);
                return this;
            }

            /** Any filter; replaces {@link #pathPrefix}. */
            public Builder accepts(Predicate<HttpRequest> accepts) {
                this.accepts = Objects.requireNonNull(accepts, "accepts");
                return this;
            }

            /** Defaults to a virtual thread per request. */
            public Builder executor(ExecutorService executor) {
                this.executor = Objects.requireNonNull(executor, "executor");
                return this;
            }

            public Builder watermarks(int lowWatermark, int highWatermark) {
                this.lowWatermark = lowWatermark;
                this.highWatermark = highWatermark;
                return this;
            }

            public Builder bodyIdleTimeout(Duration bodyIdleTimeout) {
                this.bodyIdleTimeout = Objects.requireNonNull(bodyIdleTimeout, "bodyIdleTimeout");
                return this;
            }

            /** See {@link Settings#discardLimit()} and {@link Settings#discardTimeout()}. */
            public Builder discard(long limit, Duration timeout) {
                this.discardLimit = limit;
                this.discardTimeout = Objects.requireNonNull(timeout, "timeout");
                return this;
            }

            public Settings build() {
                Predicate<HttpRequest> filter = accepts;
                if (filter == null) {
                    filter = server.urlResolver() instanceof PathUploadUrlResolver path
                            ? underPath(path.basePath()) : request -> true;
                }
                return new Settings(server, filter, executor, highWatermark, lowWatermark, bodyIdleTimeout,
                        discardLimit, discardTimeout);
            }

            private static Predicate<HttpRequest> underPath(String prefix) {
                Objects.requireNonNull(prefix, "prefix");
                String base = prefix.endsWith("/") && prefix.length() > 1 ? prefix.substring(0, prefix.length() - 1) : prefix;
                return request -> {
                    String uri = request.uri();
                    int query = uri.indexOf('?');
                    String path = query < 0 ? uri : uri.substring(0, query);
                    return base.equals("/") || path.equals(base) || path.startsWith(base + "/");
                };
            }
        }
    }
}
