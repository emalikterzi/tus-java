package com.emtdev.tus.tck;

import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.http.Chunk;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.UploadBody;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** In-process {@link TusRequest} for contract tests. Sends {@code Tus-Resumable: 1.0.0}. */
public final class TckRequest implements TusRequest {

    private final String method;
    private final String uri;
    private final TusHeaders.Builder headers = TusHeaders.builder();
    private final Attributes attributes = new Attributes();
    private UploadBody body = UploadBody.empty();

    private TckRequest(String method, String uri) {
        this.method = method;
        this.uri = uri;
        if (!method.equals("OPTIONS")) {
            headers.set("Tus-Resumable", "1.0.0");
        }
    }

    public static TckRequest of(String method, String uri) {
        return new TckRequest(method, uri);
    }

    public TckRequest header(String name, Object value) {
        headers.set(name, String.valueOf(value));
        return this;
    }

    /** Body in the given pieces, known length, offset+octet-stream. */
    public TckRequest body(byte[]... pieces) {
        long length = 0;
        for (byte[] piece : pieces) {
            length += piece.length;
        }
        return body(new PieceBody(List.of(pieces), OptionalLong.of(length), false));
    }

    /**
     * Chunked body (no length) with trailer fields; announces them in {@code Trailer} as HTTP
     * requires.
     */
    public TckRequest chunkedBody(byte[] data, String... trailerPairs) {
        TusHeaders.Builder trailers = TusHeaders.builder();
        for (int i = 0; i < trailerPairs.length; i += 2) {
            trailers.add(trailerPairs[i], trailerPairs[i + 1]);
            headers.set("Trailer", trailerPairs[i]);
        }
        PieceBody piece = new PieceBody(List.of(data), OptionalLong.empty(), false);
        piece.trailers = trailers.build();
        return body(piece);
    }

    /** Delivers the pieces, then fails as if the connection dropped; declares {@code declaredLength}. */
    public TckRequest failingBody(long declaredLength, byte[]... pieces) {
        return body(new PieceBody(List.of(pieces), OptionalLong.of(declaredLength), true));
    }

    private TckRequest body(UploadBody body) {
        this.body = body;
        headers.set("Content-Type", "application/offset+octet-stream");
        return this;
    }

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
        return headers.build();
    }

    @Override
    public Optional<InetSocketAddress> remoteAddress() {
        return Optional.empty();
    }

    @Override
    public Attributes attributes() {
        return attributes;
    }

    @Override
    public UploadBody body() {
        return body;
    }

    private static final class PieceBody implements UploadBody {

        private final Deque<byte[]> pieces;
        private final OptionalLong contentLength;
        private final boolean failAtEnd;
        private TusHeaders trailers = TusHeaders.empty();

        PieceBody(List<byte[]> pieces, OptionalLong contentLength, boolean failAtEnd) {
            this.pieces = new ArrayDeque<>(pieces);
            this.contentLength = contentLength;
            this.failAtEnd = failAtEnd;
        }

        @Override
        public Chunk next() throws IOException {
            byte[] piece = pieces.poll();
            if (piece == null) {
                if (failAtEnd) {
                    throw new IOException("connection reset (simulated)");
                }
                return null;
            }
            return Chunk.of(ByteBuffer.wrap(piece));
        }

        @Override
        public OptionalLong contentLength() {
            return contentLength;
        }

        @Override
        public void cancel() {
            // never blocks
        }

        @Override
        public boolean trailersSupported() {
            return true;
        }

        @Override
        public TusHeaders trailers() {
            return trailers;
        }
    }
}
