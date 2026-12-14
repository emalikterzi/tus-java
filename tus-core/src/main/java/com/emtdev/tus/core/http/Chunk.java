package com.emtdev.tus.core.http;

import java.nio.ByteBuffer;

/**
 * One piece of a request body. The buffer stays valid until {@link #close()}; closing hands it
 * back to the adapter (for Netty: {@code ByteBuf.release()}). Close exactly once.
 */
public interface Chunk extends AutoCloseable {

    /** Read-only view of the bytes; position..limit is the payload. */
    ByteBuffer buffer();

    @Override
    void close();

    /** Chunk over a heap or direct buffer that needs no release. */
    static Chunk of(ByteBuffer buffer) {
        ByteBuffer view = buffer.asReadOnlyBuffer();
        return new Chunk() {
            @Override
            public ByteBuffer buffer() {
                return view;
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
    }
}
