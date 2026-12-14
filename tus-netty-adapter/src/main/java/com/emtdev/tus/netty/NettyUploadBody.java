package com.emtdev.tus.netty;

import com.emtdev.tus.core.http.Chunk;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.UploadBody;
import io.netty.buffer.ByteBuf;
import io.netty.util.ReferenceCountUtil;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Body of one request, bridging the event loop (producer) and the request's virtual thread
 * (consumer). The event loop hands over {@link ByteBuf}s without copying; the consumer releases
 * each one through {@link Chunk#close()}. Queued bytes are counted so the handler can pause
 * reading above the high watermark (backpressure).
 */
final class NettyUploadBody implements UploadBody {

    private static final Object END = new Object();
    private static final Object CANCELLED = new Object();

    /** Callbacks into the handler; always invoked off the event loop, so they must hop onto it. */
    interface Events {
        /** The consumer wants the first bytes: send {@code 100 Continue} if expected. */
        void bodyWanted();

        /** Queued bytes dropped below the low watermark. */
        void drained();
    }

    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final AtomicLong queuedBytes = new AtomicLong();
    private final AtomicBoolean asked = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
    private final OptionalLong contentLength;
    private final Duration idleTimeout;
    private final int lowWatermark;
    private final Events events;

    private volatile TusHeaders trailers = TusHeaders.empty();
    private volatile boolean producerEnded;   // the network delivered the whole body
    private volatile boolean consumerDone;    // the core will read no further
    private volatile boolean cancelled;

    NettyUploadBody(OptionalLong contentLength, Duration idleTimeout, int lowWatermark, Events events) {
        this.contentLength = contentLength;
        this.idleTimeout = idleTimeout;
        this.lowWatermark = lowWatermark;
        this.events = events;
    }

    // ------------------------------------------------------------ consumer side (virtual thread)

    @Override
    public Chunk next() throws IOException {
        if (consumerDone) {
            return null;
        }
        if (asked.compareAndSet(false, true)) {
            events.bodyWanted();
        }
        Object item;
        try {
            item = queue.poll(idleTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            consumerDone = true;
            throw new InterruptedIOException("Interrupted while waiting for the request body");
        }
        if (item == null) {
            consumerDone = true;
            throw new IOException("No request body data for " + idleTimeout);
        }
        if (item == END) {
            consumerDone = true;
            return null;
        }
        if (item == CANCELLED) {
            consumerDone = true;
            throw new IOException("Request body cancelled: another request took over this upload");
        }
        if (item instanceof Throwable failure) {
            consumerDone = true;
            throw failure instanceof IOException io ? io : new IOException(failure);
        }
        ByteBuf buffer = (ByteBuf) item;
        long left = queuedBytes.addAndGet(-buffer.readableBytes());
        if (left <= lowWatermark && paused.compareAndSet(true, false)) {
            events.drained(); // once per pause, not per chunk
        }
        return new ByteBufChunk(buffer);
    }

    @Override
    public OptionalLong contentLength() {
        return contentLength;
    }

    @Override
    public TusHeaders trailers() {
        return trailers;
    }

    @Override
    public void cancel() {
        cancelled = true;
        queue.add(CANCELLED);
    }

    // ------------------------------------------------------------ producer side (event loop)

    /**
     * Takes ownership of {@code content}.
     *
     * @return queued bytes after adding it
     */
    long offer(ByteBuf content) {
        if (consumerDone || cancelled || !content.isReadable()) {
            ReferenceCountUtil.release(content);
            return queuedBytes.get();
        }
        long queued = queuedBytes.addAndGet(content.readableBytes());
        queue.add(content);
        return queued;
    }

    /**
     * Asks to pause reading; the consumer then signals {@link Events#drained()} once at or below
     * the low watermark.
     *
     * @return false if the consumer already drained the queue meanwhile, so no pause is needed
     *         (otherwise its signal could have been missed and reading would never resume)
     */
    boolean pauseIfAboveLowWatermark() {
        paused.set(true);
        return !(queuedBytes.get() <= lowWatermark && paused.compareAndSet(true, false));
    }

    @Override
    public boolean trailersSupported() {
        return true;
    }

    void end(TusHeaders trailers) {
        this.trailers = trailers;
        producerEnded = true;
        queue.add(END);
    }

    void fail(IOException failure) {
        queue.add(failure);
    }

    /** After the core answered: frees whatever it did not read. */
    void releaseRemaining() {
        consumerDone = true;
        for (Object item = queue.poll(); item != null; item = queue.poll()) {
            ReferenceCountUtil.release(item);
        }
        queuedBytes.set(0);
    }

    boolean producerEnded() {
        return producerEnded;
    }

    private static final class ByteBufChunk implements Chunk {

        private final ByteBuf buffer;
        private final ByteBuffer view;
        private boolean closed;

        ByteBufChunk(ByteBuf buffer) {
            this.buffer = buffer;
            this.view = buffer.nioBuffer().asReadOnlyBuffer();
        }

        @Override
        public ByteBuffer buffer() {
            return view;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                buffer.release();
            }
        }
    }
}
