package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.tck.TckRequest;
import com.emtdev.tus.tck.TusServerContract;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GCS requests per PATCH, measured through the real core with a sliding expiration (the worst case:
 * the expiry is rewritten after every PATCH). Names are {@code Storage} methods.
 */
class GcsRequestCountTest {

    static final int KIB = 1024;

    private final GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
    private final TusServerContract.SettableClock clock = new TusServerContract.SettableClock();

    private TusServer server(GcsUploadStore.Builder store) {
        return TusServer.builder(store.build()).clock(clock)
                .expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(1))).build();
    }

    private GcsUploadStore.Builder storeBuilder() {
        return GcsTestEnvironment.newStoreBuilder(recording.storage).chunkSize(64 * KIB);
    }

    private String create(TusServer server, long length) {
        TusResponse created = server.handle(TckRequest.of("POST", "/files").header("Upload-Length", length));
        assertThat(created.status()).isEqualTo(201);
        return created.headers().first("Location").orElseThrow();
    }

    private List<String> patch(TusServer server, String location, long offset, int size) {
        clock.now = clock.now.plusSeconds(60); // the sliding expiry moves on every PATCH
        recording.reset();
        TusResponse response = server.handle(TckRequest.of("PATCH", location).header("Upload-Offset", offset)
                .body(new byte[size]));
        assertThat(response.status()).as(response.body()).isEqualTo(204);
        return recording.calls();
    }

    @Test
    void patchCostsFourRequestsPlusOneForTheSlidingExpiry() {
        TusServer server = server(storeBuilder());
        String location = create(server, 3L * 64 * KIB);

        assertThat(patch(server, location, 0, 10 * KIB)).containsExactly(
                "get",       // find, before the lock (state in metadata: one request)
                "get",       // find, under the lock (openWrite reuses it)
                "create",    // chunk object
                "create",    // state, ifGenerationMatch
                "create");   // expiry, ifGenerationMatch (reuses the state just written)
        assertThat(patch(server, location, 10 * KIB, 10 * KIB)).hasSize(5); // no tail to read back, unlike S3
    }

    @Test
    void largePatchUploadsOneChunkPerChunkSize() {
        TusServer server = server(storeBuilder());
        String location = create(server, 10L * 64 * KIB);

        List<String> calls = patch(server, location, 0, 3 * 64 * KIB + 1);

        assertThat(calls.stream().filter("create"::equals).count()).isEqualTo(4 + 2); // 4 chunks, state, expiry
        assertThat(calls).doesNotContain("compose");
    }

    @Test
    void completingPatchComposesOnceAndCleansUp() {
        TusServer server = server(storeBuilder());
        String location = create(server, 20L * KIB);
        patch(server, location, 0, 10 * KIB);

        assertThat(patch(server, location, 10 * KIB, 10 * KIB)).containsExactly(
                "get", "get",
                "create",    // last chunk
                "compose",   // final object from both chunks
                "create",    // state: assembled
                "list",      // chunk objects, orphans included
                "delete",    // batch delete of the chunks
                "create");   // expiry
    }

    @Test
    void withoutReuseEveryStepReadsTheStateAgain() {
        TusServer server = server(storeBuilder().stateReuseWindow(Duration.ZERO));
        String location = create(server, 3L * 64 * KIB);

        assertThat(patch(server, location, 0, 10 * KIB)).hasSize(7);
    }
}
