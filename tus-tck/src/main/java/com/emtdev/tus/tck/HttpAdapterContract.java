package com.emtdev.tus.tck;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.spi.UploadStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What every HTTP adapter must get right on the wire, over a real socket. The protocol decisions
 * are the core's; these tests check the translation: bodies streamed in pieces, connections
 * dropped or stalled mid-body, {@code Expect: 100-continue}, chunked bodies with trailers,
 * keep-alive, HEAD responses and non-standard status codes.
 * <p>
 * An adapter's tests extend this class and start the adapter on a free port around the given
 * {@link TusServer}, which serves {@code /files}.
 */
@Timeout(30)
public abstract class HttpAdapterContract {

    protected UploadStore store;
    protected TusServer server;

    /** Starts the adapter for {@code server} and returns its port. */
    protected abstract int startServer(TusServer server) throws Exception;

    protected abstract void stopServer() throws Exception;

    /** Store behind the server; defaults to the in-memory store. */
    protected UploadStore createStore() throws Exception {
        return new InMemoryUploadStore();
    }

    /** Bytes of a complete upload. */
    protected byte[] readCompleted(UploadStore store, String id) throws Exception {
        return ((InMemoryUploadStore) store).content(id).orElseThrow();
    }

    /** Customize the server under test; called before {@link #startServer}. */
    protected TusServer.Builder configure(TusServer.Builder builder) {
        return builder;
    }

    private int port;

    @BeforeEach
    void startAdapter() throws Exception {
        store = createStore();
        server = configure(TusServer.builder(store)).build();
        port = startServer(server);
    }

    @AfterEach
    void stopAdapter() throws Exception {
        stopServer();
    }

    // ------------------------------------------------------------ helpers

    protected RawHttpConnection connect() throws Exception {
        return new RawHttpConnection("127.0.0.1", port);
    }

    protected static Map<String, Object> tus(Object... pairs) {
        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("Tus-Resumable", "1.0.0");
        for (int i = 0; i < pairs.length; i += 2) {
            headers.put((String) pairs[i], pairs[i + 1]);
        }
        return headers;
    }

    protected static Map<String, Object> patchHeaders(long offset, Object... more) {
        Map<String, Object> headers = tus("Upload-Offset", offset, "Content-Type", "application/offset+octet-stream");
        for (int i = 0; i < more.length; i += 2) {
            headers.put((String) more[i], more[i + 1]);
        }
        return headers;
    }

    protected String create(RawHttpConnection connection, long length) throws Exception {
        connection.send("POST", "/files", tus("Upload-Length", length), new byte[0]);
        RawHttpConnection.Response response = connection.read();
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        return response.header("Location");
    }

    protected long offset(String location) throws Exception {
        try (RawHttpConnection connection = connect()) {
            connection.send("HEAD", location, tus(), new byte[0]);
            RawHttpConnection.Response head = connection.read(true);
            assertThat(head.status()).isEqualTo(200);
            return Long.parseLong(head.header("Upload-Offset"));
        }
    }

    protected byte[] content(String location) throws Exception {
        return readCompleted(store, location.substring(location.lastIndexOf('/') + 1));
    }

    protected static byte[] data(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    protected static String sha1(byte[] data) throws Exception {
        return "sha1 " + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(data));
    }

    // ------------------------------------------------------------ scenarios

    @Test
    void optionsAndKeepAlive() throws Exception {
        try (RawHttpConnection connection = connect()) {
            connection.send("OPTIONS", "/files", Map.of(), new byte[0]);
            RawHttpConnection.Response options = connection.read();
            connection.send("OPTIONS", "/files", Map.of(), new byte[0]);
            RawHttpConnection.Response again = connection.read();

            assertThat(options.status()).isEqualTo(204);
            assertThat(options.header("Tus-Version")).isEqualTo("1.0.0");
            assertThat(options.header("Tus-Resumable")).isEqualTo("1.0.0");
            assertThat(options.header("Tus-Extension")).contains("creation", "checksum-trailer");
            assertThat(again.status()).as("connection kept alive").isEqualTo(204);
        }
    }

    @Test
    void uploadInPiecesOverOneConnection() throws Exception {
        byte[] data = data(3 * 4096 + 17, 1);
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, data.length);
            for (int offset = 0; offset < data.length; offset += 5000) {
                byte[] piece = Arrays.copyOfRange(data, offset, Math.min(data.length, offset + 5000));
                connection.sendHeaders("PATCH", location, patchHeaders(offset, "Content-Length", piece.length));
                for (int i = 0; i < piece.length; i += 1000) { // the body arrives in several TCP writes
                    connection.sendBytes(Arrays.copyOfRange(piece, i, Math.min(piece.length, i + 1000)));
                }
                RawHttpConnection.Response response = connection.read();
                assertThat(response.status()).as(response.body()).isEqualTo(204);
                assertThat(response.header("Upload-Offset")).isEqualTo(Long.toString(offset + piece.length));
            }
            assertThat(content(location)).isEqualTo(data);
        }
    }

    @Test
    void headHasNoBodyAndKeepsTheConnectionUsable() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 10);
            connection.send("HEAD", location, tus(), new byte[0]);
            RawHttpConnection.Response head = connection.read(true);
            connection.send("HEAD", "/files/unknown", tus(), new byte[0]);
            RawHttpConnection.Response missing = connection.read(true);
            connection.send("OPTIONS", "/files", Map.of(), new byte[0]);

            assertThat(head.status()).isEqualTo(200);
            assertThat(head.header("Upload-Offset")).isEqualTo("0");
            assertThat(head.header("Cache-Control")).isEqualTo("no-store");
            assertThat(missing.status()).isEqualTo(404);
            assertThat(connection.read().status()).isEqualTo(204);
        }
    }

    @Test
    void errorsCarryTusResumableAndMethodOverrideWorks() throws Exception {
        try (RawHttpConnection connection = connect()) {
            connection.send("POST", "/files", Map.of("Upload-Length", 1), new byte[0]);
            RawHttpConnection.Response unsupported = connection.read();
            String location = create(connection, 3);
            connection.send("POST", location, patchHeaders(0, "X-HTTP-Method-Override", "PATCH"), "abc".getBytes());
            RawHttpConnection.Response overridden = connection.read();

            assertThat(unsupported.status()).isEqualTo(412);
            assertThat(unsupported.header("Tus-Version")).isEqualTo("1.0.0");
            assertThat(unsupported.header("Tus-Resumable")).isEqualTo("1.0.0");
            assertThat(overridden.status()).isEqualTo(204);
        }
    }

    @Test
    void nonStandardStatus460() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 3);
            connection.send("PATCH", location, patchHeaders(0, "Upload-Checksum", sha1(new byte[]{1})), "abc".getBytes());

            RawHttpConnection.Response mismatch = connection.read();

            assertThat(mismatch.status()).isEqualTo(460);
            assertThat(mismatch.header("Tus-Resumable")).isEqualTo("1.0.0");
        }
    }

    @Test
    void expectContinueIsAnsweredOnlyWhenTheBodyIsWanted() throws Exception {
        byte[] data = "hello".getBytes();
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, data.length);
            connection.sendHeaders("PATCH", location, patchHeaders(0, "Content-Length", data.length, "Expect", "100-continue"));
            RawHttpConnection.Response interim = connection.read();
            connection.sendBytes(data);
            RawHttpConnection.Response done = connection.read();

            assertThat(interim.status()).isEqualTo(100);
            assertThat(done.status()).isEqualTo(204);
        }
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 5);
            connection.sendHeaders("PATCH", location, patchHeaders(3, "Content-Length", 2, "Expect", "100-continue"));
            RawHttpConnection.Response rejected = connection.read();

            assertThat(rejected.status()).as("no 100 Continue for a rejected request").isEqualTo(409);
        }
    }

    @Test
    void chunkedBodyWithChecksumTrailer() throws Exception {
        byte[] data = data(10_000, 2);
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, data.length);
            Map<String, Object> headers = patchHeaders(0, "Transfer-Encoding", "chunked", "Trailer", "Upload-Checksum");

            connection.sendHeaders("PATCH", location, headers);
            connection.sendChunk(Arrays.copyOfRange(data, 0, 4000));
            connection.sendChunk(Arrays.copyOfRange(data, 4000, data.length));
            connection.sendLastChunk(Map.of("Upload-Checksum", sha1(new byte[]{7})));
            RawHttpConnection.Response mismatch = connection.read();

            connection.sendHeaders("PATCH", location, headers);
            connection.sendChunk(data);
            connection.sendLastChunk(Map.of("Upload-Checksum", sha1(data)));
            RawHttpConnection.Response match = connection.read();

            assertThat(mismatch.status()).isEqualTo(460);
            assertThat(match.status()).as(match.body()).isEqualTo(204);
            assertThat(content(location)).isEqualTo(data);
        }
    }

    @Test
    void droppedConnectionKeepsWhatArrived() throws Exception {
        byte[] data = data(10_000, 3);
        String location;
        try (RawHttpConnection connection = connect()) {
            location = create(connection, data.length);
            connection.sendHeaders("PATCH", location, patchHeaders(0, "Content-Length", data.length));
            connection.sendBytes(Arrays.copyOfRange(data, 0, 3000));
        } // the client goes away mid-body

        long stored = awaitOffset(location, 3000);
        try (RawHttpConnection connection = connect()) {
            connection.send("PATCH", location, patchHeaders(stored), Arrays.copyOfRange(data, (int) stored, data.length));
            assertThat(connection.read().status()).isEqualTo(204);
        }
        assertThat(stored).isEqualTo(3000);
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void resumeOverAStalledConnection() throws Exception {
        byte[] data = data(10_000, 4);
        try (RawHttpConnection stalled = connect(); RawHttpConnection fresh = connect()) {
            String location = create(fresh, data.length);
            stalled.sendHeaders("PATCH", location, patchHeaders(0, "Content-Length", data.length));
            stalled.sendBytes(Arrays.copyOfRange(data, 0, 2500)); // then nothing: a dead network
            Thread.sleep(200);

            fresh.send("PATCH", location, patchHeaders(0), data);
            RawHttpConnection.Response conflict = fresh.read(); // its body is unread: the adapter may close
            long stored = offset(location);
            RawHttpConnection.Response resumed;
            try (RawHttpConnection again = connect()) {
                again.send("PATCH", location, patchHeaders(stored), Arrays.copyOfRange(data, (int) stored, data.length));
                resumed = again.read();
            }

            assertThat(conflict.status()).as("the stale writer was stopped and committed").isEqualTo(409);
            assertThat(stored).isEqualTo(2500);
            assertThat(resumed.status()).isEqualTo(204);
            assertThat(content(location)).isEqualTo(data);
        }
    }

    @Test
    void largeBodyIsStreamed() throws Exception {
        byte[] data = data(8 * 1024 * 1024 + 3, 5);
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, data.length);
            connection.sendHeaders("PATCH", location, patchHeaders(0, "Content-Length", data.length));
            for (int i = 0; i < data.length; i += 64 * 1024) {
                connection.sendBytes(Arrays.copyOfRange(data, i, Math.min(data.length, i + 64 * 1024)));
            }
            RawHttpConnection.Response response = connection.read();

            assertThat(response.status()).isEqualTo(204);
            assertThat(content(location)).isEqualTo(data);
        }
    }

    @Test
    void creationWithUpload() throws Exception {
        try (RawHttpConnection connection = connect()) {
            connection.send("POST", "/files", tus("Upload-Length", 11, "Content-Type", "application/offset+octet-stream"),
                    "hello".getBytes());
            RawHttpConnection.Response response = connection.read();

            assertThat(response.status()).isEqualTo(201);
            assertThat(response.header("Upload-Offset")).isEqualTo("5");
        }
    }

    @Test
    void rejectedBodyClosesOrDrainsTheConnection() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 3);
            connection.send("PATCH", location, patchHeaders(0, "Content-Type", "text/plain"), "abc".getBytes());
            RawHttpConnection.Response rejected = connection.read();
            connection.send("OPTIONS", "/files", Map.of(), new byte[0]);

            assertThat(rejected.status()).isEqualTo(415);
            // either the adapter drained the unread body and the connection still works,
            // or it closed the connection; both are correct, mixing them up is not
            boolean usable;
            try {
                usable = connection.read().status() == 204;
            } catch (java.io.IOException closed) {
                usable = false;
            }
            assertThat(usable || connection.closedByServer(1000)).isTrue();
        }
    }

    @Test
    void pipelinedRequestsAreAnsweredInOrder() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 7);
            String head = "HEAD " + location + " HTTP/1.1\r\nHost: x\r\nTus-Resumable: 1.0.0\r\n\r\n";
            String options = "OPTIONS /files HTTP/1.1\r\nHost: x\r\n\r\n";
            connection.sendBytes((head + head + options).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));

            assertThat(connection.read(true).header("Upload-Length")).isEqualTo("7");
            assertThat(connection.read(true).header("Upload-Length")).isEqualTo("7");
            assertThat(connection.read().status()).isEqualTo(204);
        }
    }

    @Test
    void earlyRejectionOfALargeBodyReachesTheClient() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 10);
            byte[] large = data(2 * 1024 * 1024, 6);
            connection.sendHeaders("PATCH", location, patchHeaders(0, "Content-Type", "text/plain", "Content-Length", large.length));
            connection.sendBytes(large); // the server answers before reading it all

            assertThat(connection.read().status()).as("a status, not a connection reset").isEqualTo(415);
        }
    }

    private long awaitOffset(String location, long expected) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        long current = offset(location);
        while (current != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            current = offset(location);
        }
        return current;
    }

    // ------------------------------------------------------------ downloads, shutdown

    /** Uploads {@code data} as a complete upload with downloads enabled on a fresh server. */
    private String uploadedForDownload(RawHttpConnection connection, byte[] data) throws Exception {
        connection.send("POST", "/files", tus("Upload-Length", data.length,
                "Upload-Metadata", "filename " + Base64.getEncoder().encodeToString("a.txt".getBytes())
                        + ",filetype " + Base64.getEncoder().encodeToString("text/plain".getBytes()),
                "Content-Type", "application/offset+octet-stream"), data);
        RawHttpConnection.Response created = connection.read();
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        return created.header("Location");
    }

    private void restartWithDownloads() throws Exception {
        stopServer();
        server = configure(TusServer.builder(store).downloads(
                com.emtdev.tus.core.customize.DownloadPolicy.safeDefaults())).build();
        port = startServer(server);
    }

    @Test
    void downloadsAreStreamedWithRangesAndKeepAlive() throws Exception {
        if (!(store instanceof com.emtdev.tus.core.spi.DownloadSupport)) {
            return;
        }
        restartWithDownloads();
        byte[] large = new byte[3 * 1024 * 1024 + 17];
        Random random = new Random(7);
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) ('a' + random.nextInt(26));
        }
        try (RawHttpConnection connection = connect()) {
            String location = uploadedForDownload(connection, large);

            connection.send("GET", location, Map.of(), new byte[0]);
            RawHttpConnection.Response full = connection.read();
            connection.send("GET", location, Map.of("Range", "bytes=10-19"), new byte[0]);
            RawHttpConnection.Response part = connection.read();

            assertThat(full.status()).isEqualTo(200);
            assertThat(full.header("Content-Type")).startsWith("text/plain");
            assertThat(full.header("Content-Disposition")).startsWith("inline; filename=\"a.txt\"");
            assertThat(full.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(full.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(large);
            assertThat(part.status()).as("same connection, after a streamed body").isEqualTo(206);
            assertThat(part.header("Content-Range")).isEqualTo("bytes 10-19/" + large.length);
            assertThat(part.body()).isEqualTo(new String(large, 10, 10, java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test
    void pipelinedRequestsWaitForAStreamedDownload() throws Exception {
        if (!(store instanceof com.emtdev.tus.core.spi.DownloadSupport)) {
            return;
        }
        restartWithDownloads();
        byte[] data = new byte[1024 * 1024];
        Arrays.fill(data, (byte) 'x');
        try (RawHttpConnection connection = connect()) {
            String location = uploadedForDownload(connection, data);

            connection.send("GET", location, Map.of(), new byte[0]);
            connection.send("HEAD", location, tus(), new byte[0]);
            RawHttpConnection.Response download = connection.read();
            RawHttpConnection.Response head = connection.read(true);

            assertThat(download.body()).hasSize(data.length);
            assertThat(head.status()).isEqualTo(200);
            assertThat(head.header("Upload-Offset")).isEqualTo(String.valueOf(data.length));
        }
    }

    @Test
    void shutdownInterruptsRunningUploadsWithARetryableAnswer() throws Exception {
        try (RawHttpConnection connection = connect()) {
            String location = create(connection, 100);
            connection.sendHeaders("PATCH", location, patchHeaders(0, "Content-Length", 100));
            connection.sendBytes(new byte[40]);
            Thread.sleep(300); // the core is now waiting for the rest of the body

            boolean drained = server.shutdown(java.time.Duration.ofSeconds(5));
            RawHttpConnection.Response interrupted = connection.read();

            assertThat(drained).isTrue();
            assertThat(interrupted.status()).isEqualTo(503);
        }
        try (RawHttpConnection later = connect()) {
            later.send("OPTIONS", "/files", Map.of(), new byte[0]);
            assertThat(later.read().status()).isEqualTo(503);
        }
    }
}
