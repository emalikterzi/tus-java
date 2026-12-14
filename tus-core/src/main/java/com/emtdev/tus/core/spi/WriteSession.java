package com.emtdev.tus.core.spi;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * One write into an upload: stage bytes, then {@link #commit()} or {@link #abort()}.
 * <p>
 * Two phases exist because of the checksum extension: a chunk whose checksum fails, or that cannot
 * be verified because the connection dropped, must leave the offset unchanged. Without a checksum,
 * the core commits whatever arrived, including on a broken connection (spec: store as much as
 * possible).
 */
public interface WriteSession extends AutoCloseable {

    /**
     * Stages all remaining bytes of {@code data}. The store must not keep a reference to
     * {@code data} after returning; the buffer goes back to the network layer. Copy if needed.
     */
    void write(ByteBuffer data) throws IOException;

    /**
     * Makes staged bytes durable. Also called after a {@link #write} failed, to keep what was
     * stored up to that point: commit only bytes that are really held, and report that offset.
     *
     * @return the new durable offset. A store with a minimum granularity (e.g. S3 parts) may
     *         return less than everything written, as long as the next {@code find} agrees.
     */
    long commit() throws IOException;

    /** Discards staged bytes; the offset stays as it was. */
    void abort() throws IOException;

    /** Aborts if neither {@link #commit()} nor {@link #abort()} was called. */
    @Override
    void close() throws IOException;
}
