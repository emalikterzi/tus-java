package com.emtdev.tus.core.http;

import java.io.IOException;
import java.util.OptionalLong;

/**
 * Blocking, pull-based request body that hands over buffer ownership chunk by chunk, so bytes can
 * travel from socket to store without copying. Meant to be read on a virtual thread.
 * <p>
 * Not thread-safe: one consumer.
 */
public interface UploadBody {

    /**
     * Blocks until the next chunk is available.
     *
     * @return the next chunk, which the caller must close; {@code null} once the body has ended
     * @throws IOException when the connection fails or times out before the body ended
     */
    Chunk next() throws IOException;

    /** Body length if the transport knows it up front (e.g. {@code Content-Length}). */
    OptionalLong contentLength();

    /**
     * Makes a blocked or later {@link #next()} end promptly, by returning {@code null} or throwing
     * {@link IOException}. The core calls it from another thread when a newer request needs this
     * upload's lock, e.g. a client resuming while the server still waits on a dead connection.
     * Must be idempotent and must not block. A network adapter wakes the reader and stops reading;
     * since the rest of the body will not be consumed, it closes the connection after the response.
     */
    void cancel();

    /**
     * Whether this body can deliver HTTP trailers. With {@code false}, the core refuses checksums
     * announced as trailers rather than committing unverified data.
     */
    default boolean trailersSupported() {
        return false;
    }

    /** Trailer fields; only meaningful after {@link #next()} returned {@code null}. */
    default TusHeaders trailers() {
        return TusHeaders.empty();
    }

    /** A body with no bytes. */
    static UploadBody empty() {
        return new UploadBody() {
            @Override
            public Chunk next() {
                return null;
            }

            @Override
            public OptionalLong contentLength() {
                return OptionalLong.of(0);
            }

            @Override
            public void cancel() {
                // nothing to wake up
            }
        };
    }
}
