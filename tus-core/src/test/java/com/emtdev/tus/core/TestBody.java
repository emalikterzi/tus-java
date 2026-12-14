package com.emtdev.tus.core;

import com.emtdev.tus.core.http.Chunk;
import com.emtdev.tus.core.http.UploadBody;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.OptionalLong;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Test bodies that count chunk releases, so tests can assert nothing leaks. */
public class TestBody implements UploadBody {

    private final Deque<String> chunks;
    private final OptionalLong contentLength;
    private final IOException failAtEnd;
    private com.emtdev.tus.core.http.TusHeaders trailers = com.emtdev.tus.core.http.TusHeaders.empty();
    final AtomicInteger handedOut = new AtomicInteger();
    final AtomicInteger released = new AtomicInteger();
    final AtomicInteger nextCalls = new AtomicInteger();

    private TestBody(Deque<String> chunks, OptionalLong contentLength, IOException failAtEnd) {
        this.chunks = chunks;
        this.contentLength = contentLength;
        this.failAtEnd = failAtEnd;
    }

    /** Known length, one chunk per argument. */
    public static TestBody of(String... chunks) {
        long length = 0;
        for (String c : chunks) {
            length += c.getBytes(StandardCharsets.UTF_8).length;
        }
        return new TestBody(new ArrayDeque<>(java.util.List.of(chunks)), OptionalLong.of(length), null);
    }

    /** Unknown length (chunked transfer encoding). */
    public static TestBody chunked(String... chunks) {
        return new TestBody(new ArrayDeque<>(java.util.List.of(chunks)), OptionalLong.empty(), null);
    }

    /** Delivers the chunks, then fails as if the connection dropped. */
    public static TestBody failingAfter(long declaredLength, String... chunks) {
        return new TestBody(new ArrayDeque<>(java.util.List.of(chunks)), OptionalLong.of(declaredLength),
                new IOException("connection reset"));
    }

    @Override
    public Chunk next() throws IOException {
        nextCalls.incrementAndGet();
        String next = chunks.poll();
        if (next == null) {
            if (failAtEnd != null) {
                throw failAtEnd;
            }
            return null;
        }
        return track(next);
    }

    Chunk track(String data) {
        handedOut.incrementAndGet();
        ByteBuffer buffer = ByteBuffer.wrap(data.getBytes(StandardCharsets.UTF_8)).asReadOnlyBuffer();
        return new Chunk() {
            private boolean closed;

            @Override
            public ByteBuffer buffer() {
                return buffer;
            }

            @Override
            public void close() {
                if (closed) {
                    throw new AssertionError("chunk closed twice");
                }
                closed = true;
                released.incrementAndGet();
            }
        };
    }

    @Override
    public OptionalLong contentLength() {
        return contentLength;
    }

    @Override
    public void cancel() {
        // in-memory chunks never block
    }

    /** Trailer fields delivered after the last chunk (chunked transfer encoding). */
    public TestBody withTrailers(String... pairs) {
        com.emtdev.tus.core.http.TusHeaders.Builder builder = com.emtdev.tus.core.http.TusHeaders.builder();
        for (int i = 0; i < pairs.length; i += 2) {
            builder.add(pairs[i], pairs[i + 1]);
        }
        trailers = builder.build();
        return this;
    }

    @Override
    public boolean trailersSupported() {
        return true;
    }

    @Override
    public com.emtdev.tus.core.http.TusHeaders trailers() {
        return trailers;
    }

    boolean allReleased() {
        return handedOut.get() == released.get();
    }

    /**
     * Body fed by the test while the request runs, like a slow or stalled client. A dead connection
     * is simulated by never calling {@link #end()}.
     */
    public static final class Live extends TestBody {

        private static final String END = new String("<end>");
        private static final String CANCELLED = new String("<cancelled>");

        private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
        final CountDownLatch delivered;

        public Live(int expectedChunks) {
            super(new ArrayDeque<>(), OptionalLong.empty(), null);
            this.delivered = new CountDownLatch(expectedChunks);
        }

        public void send(String data) {
            queue.add(data);
        }

        public void end() {
            queue.add(END);
        }

        /** Like a network adapter: wake the blocked reader, which then fails. */
        @Override
        public void cancel() {
            queue.add(CANCELLED);
        }

        @Override
        public Chunk next() throws IOException {
            nextCalls.incrementAndGet();
            String next;
            try {
                next = queue.take();
            } catch (InterruptedException e) {
                throw new InterruptedIOException("interrupted while waiting for body");
            }
            if (next == END) {
                return null;
            }
            if (next == CANCELLED) {
                throw new IOException("body cancelled");
            }
            Chunk chunk = track(next);
            delivered.countDown();
            return chunk;
        }
    }
}
