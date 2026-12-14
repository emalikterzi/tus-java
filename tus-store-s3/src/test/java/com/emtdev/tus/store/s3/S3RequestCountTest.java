package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.tck.TckRequest;
import com.emtdev.tus.tck.TusServerContract;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S3 requests per PATCH, measured through the real core with a sliding expiration (the worst case:
 * the expiry is rewritten after every PATCH).
 */
class S3RequestCountTest {

    static final int MIB = 1024 * 1024;

    private final S3TestEnvironment.RequestRecorder recorder = new S3TestEnvironment.RequestRecorder();
    private final TusServerContract.SettableClock clock = new TusServerContract.SettableClock();

    private TusServer server(S3UploadStore.Builder store) {
        return TusServer.builder(store.build()).clock(clock)
                .expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(1))).build();
    }

    private S3UploadStore.Builder storeBuilder() {
        return S3UploadStore.builder(S3TestEnvironment.clientWith(recorder), S3TestEnvironment.bucket())
                .prefix("count-" + UUID.randomUUID() + "/").partSize(S3UploadStore.MIN_PART_SIZE);
    }

    /** Operations of the first PATCH (no tail yet) and of a later one (tail to prepend). */
    private List<List<String>> patchTwice(TusServer server) {
        TusResponse created = server.handle(TckRequest.of("POST", "/files").header("Upload-Length", 3 * MIB));
        assertThat(created.status()).isEqualTo(201);
        String location = created.headers().first("Location").orElseThrow();

        clock.now = clock.now.plusSeconds(60); // the sliding expiry moves on every PATCH
        recorder.reset();
        assertThat(server.handle(TckRequest.of("PATCH", location).header("Upload-Offset", 0)
                .body(new byte[MIB])).status()).isEqualTo(204);
        List<String> first = recorder.operations();

        clock.now = clock.now.plusSeconds(60);
        recorder.reset();
        assertThat(server.handle(TckRequest.of("PATCH", location).header("Upload-Offset", MIB)
                .body(new byte[MIB])).status()).isEqualTo(204);
        return List.of(first, recorder.operations());
    }

    @Test
    void patchReusesTheStateReadUnderTheLock() {
        List<List<String>> ops = patchTwice(server(storeBuilder()));

        assertThat(ops.get(0)).containsExactly(
                "GetObject",             // find, before the lock
                "GetObject",             // find, under the lock (openWrite reuses it)
                "PutObject",             // tail
                "PutObject",             // state, If-Match
                "PutObject");            // expiry, If-Match (reuses the state just written)
        assertThat(ops.get(1)).containsExactly(
                "GetObject", "GetObject",
                "GetObject",             // previous tail
                "PutObject", "PutObject",
                "DeleteObject",          // previous tail
                "PutObject");
    }

    /** What every PATCH cost before the state was reused: two more reads of the state. */
    @Test
    void withoutReuseEveryStepReadsTheStateAgain() {
        List<List<String>> ops = patchTwice(server(storeBuilder().stateReuseWindow(Duration.ZERO)));

        assertThat(ops.get(0)).hasSize(7);
        assertThat(ops.get(1)).hasSize(9);
    }
}
