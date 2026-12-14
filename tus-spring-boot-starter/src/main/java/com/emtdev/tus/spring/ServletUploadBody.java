package com.emtdev.tus.spring;

import com.emtdev.tus.core.http.Chunk;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.UploadBody;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Request body read with non-blocking servlet I/O ({@link ReadListener}) into a bounded queue, which
 * the tus core drains on its own thread. Non-blocking reads are what make {@link #cancel()} work:
 * a blocking {@code InputStream.read()} on a dead connection cannot be woken up.
 * <p>
 * Reading starts on the first {@link #next()}, so {@code 100 Continue} goes out only after the core
 * accepted the request headers. Tomcat (with {@code continueResponseTiming=onRead}) sends it on the
 * first real read only, which a non-blocking reader never reaches while the client is still waiting:
 * so for {@code Expect: 100-continue} the first read blocks, and only then does reading switch to
 * non-blocking. That one read cannot be cancelled; a client vanishing at exactly that moment is
 * released by the container's read timeout.
 */
final class ServletUploadBody implements UploadBody {

    private static final Object END = new Object();
    private static final Object CANCELLED = new Object();
    private static final int READ_SIZE = 64 * 1024;

    private final HttpServletRequest request;
    private final OptionalLong contentLength;
    private final Duration idleTimeout;
    private final long highWatermark;
    private final long lowWatermark;
    private final boolean expectContinue;

    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final AtomicLong queuedBytes = new AtomicLong();
    private final AtomicBoolean started = new AtomicBoolean();
    private final ReentrantLock reading = new ReentrantLock(); // one reader at a time: container or consumer
    private volatile boolean paused;
    private volatile boolean done;
    private volatile boolean ended;
    private volatile TusHeaders trailers = TusHeaders.empty();
    private ServletInputStream input;

    ServletUploadBody(HttpServletRequest request, Duration idleTimeout, long highWatermark, long lowWatermark) {
        this.request = request;
        this.idleTimeout = idleTimeout;
        this.highWatermark = highWatermark;
        this.lowWatermark = lowWatermark;
        long length = request.getContentLengthLong();
        boolean chunked = "chunked".equalsIgnoreCase(request.getHeader("Transfer-Encoding"));
        this.contentLength = chunked ? OptionalLong.empty() : OptionalLong.of(Math.max(0, length));
        this.expectContinue = "100-continue".equalsIgnoreCase(request.getHeader("Expect"));
    }

    // ------------------------------------------------------------ consumer (the core's thread)

    @Override
    public Chunk next() throws IOException {
        if (done) {
            return null;
        }
        if (started.compareAndSet(false, true)) {
            input = request.getInputStream();
            boolean more = !expectContinue || firstReadBlocking();
            if (more) {
                input.setReadListener(new Listener());
            }
        }
        Object item;
        try {
            item = queue.poll(idleTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done = true;
            throw new InterruptedIOException("Interrupted while waiting for the request body");
        }
        if (item == null) {
            done = true;
            throw new IOException("No request body data for " + idleTimeout);
        }
        if (item == END) {
            done = true;
            return null;
        }
        if (item == CANCELLED) {
            done = true;
            throw new IOException("Request body cancelled: another request took over this upload");
        }
        if (item instanceof Throwable failure) {
            done = true;
            throw failure instanceof IOException io ? io : new IOException(failure);
        }
        ByteBuffer bytes = (ByteBuffer) item;
        long left = queuedBytes.addAndGet(-bytes.remaining());
        if (paused && left <= lowWatermark) {
            pump(); // the container will not call back while isReady() was true: resume reading here
        }
        return Chunk.of(bytes);
    }

    @Override
    public OptionalLong contentLength() {
        return contentLength;
    }

    @Override
    public void cancel() {
        queue.add(CANCELLED);
    }

    @Override
    public boolean trailersSupported() {
        return true;
    }

    @Override
    public TusHeaders trailers() {
        return trailers;
    }

    /** Whether the whole body arrived. */
    boolean ended() {
        return ended;
    }

    void fail(Throwable failure) {
        queue.add(failure);
    }

    /**
     * Blocking first read for {@code Expect: 100-continue}; the container sends the interim response.
     * The bytes are queued like any other; if they were the whole body, the end is queued too,
     * because the container will not call a listener registered afterwards.
     *
     * @return whether more body follows (then reading continues non-blocking)
     */
    private boolean firstReadBlocking() throws IOException {
        byte[] buffer = new byte[READ_SIZE];
        int n = input.read(buffer);
        if (n > 0) {
            queuedBytes.addAndGet(n);
            queue.add(ByteBuffer.wrap(buffer, 0, n));
        }
        if (n < 0 || input.isFinished()) {
            readTrailers();
            ended = true;
            queue.add(END);
            return false;
        }
        return true;
    }

    private void readTrailers() {
        if (request.isTrailerFieldsReady()) {
            TusHeaders.Builder builder = TusHeaders.builder();
            for (Map.Entry<String, String> field : request.getTrailerFields().entrySet()) {
                builder.add(field.getKey(), field.getValue());
            }
            trailers = builder.build();
        }
    }

    // ------------------------------------------------------------ producer

    /** Reads while data is ready and the queue has room. */
    private void pump() {
        if (!reading.tryLock()) {
            return; // someone else is reading
        }
        try {
            paused = false;
            while (!done && input.isReady()) {
                if (queuedBytes.get() >= highWatermark) {
                    paused = true; // resumed by the consumer once drained
                    return;
                }
                byte[] buffer = new byte[READ_SIZE];
                int n = input.read(buffer);
                if (n < 0) {
                    return; // onAllDataRead follows
                }
                if (n > 0) {
                    queuedBytes.addAndGet(n);
                    queue.add(ByteBuffer.wrap(buffer, 0, n));
                }
            }
        } catch (IOException e) {
            queue.add(e);
        } finally {
            reading.unlock();
        }
    }

    private final class Listener implements ReadListener {

        @Override
        public void onDataAvailable() {
            pump();
        }

        @Override
        public void onAllDataRead() {
            readTrailers();
            ended = true;
            queue.add(END);
        }

        @Override
        public void onError(Throwable failure) {
            queue.add(failure);
        }
    }
}
