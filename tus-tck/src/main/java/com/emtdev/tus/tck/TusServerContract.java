package com.emtdev.tus.tck;

import com.emtdev.tus.core.TusExtension;
import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Every extension, end to end: a {@link TusServer} on top of the store under test, driven through
 * the protocol as a client would. Extend it in a store's tests.
 */
public abstract class TusServerContract {

    protected UploadStore store;
    protected TusServer server;
    protected final SettableClock clock = new SettableClock();

    protected abstract UploadStore createStore() throws Exception;

    protected abstract byte[] readCompleted(UploadStore store, String id) throws Exception;

    /** See {@link UploadStoreContract#boundary()}. */
    protected int boundary() {
        return 4096;
    }

    @BeforeEach
    void createServer() throws Exception {
        store = createStore();
        TusServer.Builder builder = TusServer.builder(store).clock(clock);
        if (store instanceof ExpirationSupport) {
            builder.expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(1)));
        }
        server = builder.build();
    }

    // ------------------------------------------------------------ helpers

    protected TusResponse send(TckRequest request) {
        TusResponse response = server.handle(request);
        assertThat(response.headers().first("Tus-Resumable")).contains("1.0.0");
        return response;
    }

    protected String create(long length) {
        TusResponse response = send(TckRequest.of("POST", "/files").header("Upload-Length", length));
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        return response.headers().first("Location").orElseThrow();
    }

    protected long offset(String location) {
        TusResponse head = send(TckRequest.of("HEAD", location));
        assertThat(head.status()).isEqualTo(200);
        return Long.parseLong(head.headers().first("Upload-Offset").orElseThrow());
    }

    protected TusResponse patch(String location, long offset, byte[] data) {
        return send(TckRequest.of("PATCH", location).header("Upload-Offset", offset).body(data));
    }

    protected byte[] content(String location) throws Exception {
        return readCompleted(store, location.substring(location.lastIndexOf('/') + 1));
    }

    protected static byte[] data(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    protected static byte[] slice(byte[] data, long from, long to) {
        return Arrays.copyOfRange(data, (int) from, (int) to);
    }

    protected static String sha1(byte[] data) throws Exception {
        return "sha1 " + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(data));
    }

    /** Clock the tests can move. */
    public static final class SettableClock extends Clock {
        public volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    // ------------------------------------------------------------ scenarios

    @Test
    void optionsAdvertisesWhatTheStoreSupports() {
        String extensions = send(TckRequest.of("OPTIONS", "/files")).headers().first("Tus-Extension").orElseThrow();

        assertThat(extensions).contains("creation", "creation-with-upload", "checksum");
        assertThat(extensions.contains("creation-defer-length")).isEqualTo(store instanceof DeferredLengthSupport);
        assertThat(extensions.contains("termination")).isEqualTo(store instanceof TerminationSupport);
        assertThat(extensions.contains("concatenation")).isEqualTo(store instanceof ConcatenationSupport);
        assertThat(extensions.contains("expiration")).isEqualTo(store instanceof ExpirationSupport);
    }

    @Test
    void interruptedUploadResumesFromTheReportedOffset() throws Exception {
        byte[] data = data(2 * boundary() + 123, 21);
        String location = create(data.length);

        TusResponse broken = send(TckRequest.of("PATCH", location).header("Upload-Offset", 0)
                .failingBody(data.length, slice(data, 0, boundary() / 2), slice(data, boundary() / 2, boundary() + 7)));
        long resumeAt = offset(location);
        TusResponse resumed = patch(location, resumeAt, slice(data, resumeAt, data.length));

        assertThat(broken.status()).as("retryable").isEqualTo(500);
        assertThat(resumeAt).isBetween(0L, boundary() + 7L);
        assertThat(resumed.status()).as(resumed.body()).isEqualTo(204);
        assertThat(resumed.headers().first("Upload-Offset")).contains(Long.toString(data.length));
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void chunkedUploadInManyRequests() throws Exception {
        byte[] data = data(2 * boundary() + boundary() / 2, 22);
        String location = create(data.length);
        int chunk = boundary() / 3 + 11;

        for (long offset = 0; offset < data.length; offset += chunk) {
            TusResponse response = patch(location, offset, slice(data, offset, Math.min(data.length, offset + chunk)));
            assertThat(response.status()).as(response.body()).isEqualTo(204);
        }

        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void creationWithUpload() throws Exception {
        byte[] data = data(boundary() + 50, 23);

        TusResponse created = send(TckRequest.of("POST", "/files").header("Upload-Length", data.length)
                .body(slice(data, 0, boundary() + 1)));
        String location = created.headers().first("Location").orElseThrow();
        patch(location, boundary() + 1, slice(data, boundary() + 1, data.length));

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.headers().first("Upload-Offset")).contains(Long.toString(boundary() + 1));
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void emptyUpload() throws Exception {
        String location = create(0);

        assertThat(offset(location)).isZero();
        assertThat(content(location)).isEmpty();
    }

    @Test
    void deferredLength() throws Exception {
        assumeThat(store).isInstanceOf(DeferredLengthSupport.class);
        byte[] data = data(boundary() + 300, 24);
        TusResponse created = send(TckRequest.of("POST", "/files").header("Upload-Defer-Length", 1));
        String location = created.headers().first("Location").orElseThrow();

        patch(location, 0, slice(data, 0, boundary()));
        TusResponse last = send(TckRequest.of("PATCH", location).header("Upload-Offset", boundary())
                .header("Upload-Length", data.length).body(slice(data, boundary(), data.length)));

        assertThat(last.status()).as(last.body()).isEqualTo(204);
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void deferredLengthDeclaredAfterAllData() throws Exception {
        assumeThat(store).isInstanceOf(DeferredLengthSupport.class);
        byte[] data = data(boundary() + 3, 25);
        String location = send(TckRequest.of("POST", "/files").header("Upload-Defer-Length", 1))
                .headers().first("Location").orElseThrow();
        patch(location, 0, data);

        TusResponse declare = send(TckRequest.of("PATCH", location).header("Upload-Offset", data.length)
                .header("Upload-Length", data.length).body(new byte[0]));

        assertThat(declare.status()).isEqualTo(204);
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void checksumMismatchDiscardsTheChunkAndARetrySucceeds() throws Exception {
        byte[] data = data(2 * boundary() + 5, 26);
        String location = create(data.length);
        patch(location, 0, slice(data, 0, boundary() / 2));
        byte[] chunk = slice(data, boundary() / 2, data.length);

        TusResponse mismatch = send(TckRequest.of("PATCH", location).header("Upload-Offset", boundary() / 2)
                .header("Upload-Checksum", sha1(new byte[]{1, 2, 3})).body(chunk));
        long afterMismatch = offset(location);
        TusResponse retry = send(TckRequest.of("PATCH", location).header("Upload-Offset", boundary() / 2)
                .header("Upload-Checksum", sha1(chunk)).body(chunk));

        assertThat(mismatch.status()).isEqualTo(460);
        assertThat(afterMismatch).isEqualTo(boundary() / 2);
        assertThat(retry.status()).as(retry.body()).isEqualTo(204);
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void concatenation() throws Exception {
        assumeThat(store).isInstanceOf(ConcatenationSupport.class);
        byte[] a = data(boundary() + 9, 27);
        byte[] b = data(100, 28);
        String pa = partial(a);
        String pb = partial(b);

        TusResponse fin = send(TckRequest.of("POST", "/files").header("Upload-Concat", "final;" + pa + " " + pb));
        String location = fin.headers().first("Location").orElseThrow();
        TusResponse head = send(TckRequest.of("HEAD", location));

        assertThat(fin.status()).as(fin.body()).isEqualTo(201);
        assertThat(head.headers().first("Upload-Length")).contains(Long.toString(a.length + b.length));
        assertThat(head.headers().first("Upload-Offset")).contains(Long.toString(a.length + b.length));
        assertThat(content(location)).isEqualTo(UploadStoreContract.concat(a, b));
        assertThat(send(TckRequest.of("PATCH", location).header("Upload-Offset", 0).body(new byte[1])).status())
                .isEqualTo(403);
    }

    private String partial(byte[] data) {
        TusResponse created = send(TckRequest.of("POST", "/files").header("Upload-Length", data.length)
                .header("Upload-Concat", "partial"));
        String location = created.headers().first("Location").orElseThrow();
        assertThat(patch(location, 0, data).status()).isEqualTo(204);
        return location;
    }

    @Test
    void concatenationUnfinished() throws Exception {
        assumeThat(server.extensions()).contains(TusExtension.CONCATENATION_UNFINISHED);
        byte[] a = data(boundary() + 9, 30);
        byte[] b = data(boundary() / 2, 31);
        String pa = send(TckRequest.of("POST", "/files").header("Upload-Length", a.length)
                .header("Upload-Concat", "partial")).headers().first("Location").orElseThrow();
        String pb = send(TckRequest.of("POST", "/files").header("Upload-Length", b.length)
                .header("Upload-Concat", "partial")).headers().first("Location").orElseThrow();
        patch(pa, 0, a);

        TusResponse fin = send(TckRequest.of("POST", "/files").header("Upload-Concat", "final;" + pa + " " + pb));
        String location = fin.headers().first("Location").orElseThrow();
        TusResponse before = send(TckRequest.of("HEAD", location));
        patch(pb, 0, b);
        TusResponse after = send(TckRequest.of("HEAD", location));

        assertThat(fin.status()).as(fin.body()).isEqualTo(201);
        assertThat(before.headers().contains("Upload-Offset")).isFalse();
        assertThat(before.headers().first("Upload-Length")).contains(Long.toString(a.length + b.length));
        assertThat(after.headers().first("Upload-Offset")).contains(Long.toString(a.length + b.length));
        assertThat(content(location)).isEqualTo(UploadStoreContract.concat(a, b));
    }

    @Test
    void checksumTrailer() throws Exception {
        assumeThat(server.extensions()).contains(TusExtension.CHECKSUM_TRAILER);
        byte[] data = data(boundary() + 77, 32);
        String location = create(data.length);
        byte[] first = slice(data, 0, boundary());

        TusResponse mismatch = send(TckRequest.of("PATCH", location).header("Upload-Offset", 0)
                .chunkedBody(first, "Upload-Checksum", sha1(new byte[]{9})));
        TusResponse match = send(TckRequest.of("PATCH", location).header("Upload-Offset", 0)
                .chunkedBody(first, "Upload-Checksum", sha1(first)));
        patch(location, boundary(), slice(data, boundary(), data.length));

        assertThat(mismatch.status()).isEqualTo(460);
        assertThat(match.status()).as(match.body()).isEqualTo(204);
        assertThat(content(location)).isEqualTo(data);
    }

    @Test
    void termination() {
        assumeThat(store).isInstanceOf(TerminationSupport.class);
        String location = create(2L * boundary());
        patch(location, 0, data(boundary() + 1, 29));

        TusResponse deleted = send(TckRequest.of("DELETE", location));

        assertThat(deleted.status()).isEqualTo(204);
        assertThat(send(TckRequest.of("HEAD", location)).status()).isIn(404, 410);
    }

    @Test
    void expirationSweep() throws Exception {
        assumeThat(store).isInstanceOf(ExpirationSupport.class);
        String stale = create(10);
        clock.now = clock.now.plus(Duration.ofMinutes(50));
        String active = create(10);
        String done = create(3);
        patch(done, 0, new byte[]{1, 2, 3});
        clock.now = clock.now.plus(Duration.ofMinutes(20));

        int removed = server.expireUploads(100);

        assertThat(removed).isEqualTo(1);
        assertThat(send(TckRequest.of("HEAD", stale)).status()).isIn(404, 410);
        assertThat(send(TckRequest.of("HEAD", active)).status()).isEqualTo(200);
        assertThat(send(TckRequest.of("HEAD", done)).status()).isEqualTo(200);
    }

    @Test
    void allImplementedExtensionsAreOfferedForAFullStore() {
        assumeThat(store).isInstanceOf(DeferredLengthSupport.class).isInstanceOf(TerminationSupport.class)
                .isInstanceOf(ConcatenationSupport.class).isInstanceOf(ExpirationSupport.class);
        assumeThat(((ConcatenationSupport) store).supportsUnfinishedPartials()).isTrue();

        assertThat(server.extensions()).containsExactly(TusExtension.values()); // every extension of tus 1.0.0
    }
}
