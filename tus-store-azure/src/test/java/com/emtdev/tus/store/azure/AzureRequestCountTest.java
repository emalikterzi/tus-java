package com.emtdev.tus.store.azure;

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
 * Azure requests per PATCH, measured through the real core with a sliding expiration (the worst
 * case: the expiry is rewritten after every PATCH).
 */
class AzureRequestCountTest {

    static final int KIB = 1024;

    private final AzureTestEnvironment.RequestRecorder recorder = new AzureTestEnvironment.RequestRecorder();
    private final TusServerContract.SettableClock clock = new TusServerContract.SettableClock();

    private TusServer server(AzureUploadStore.Builder store) {
        return TusServer.builder(store.build()).clock(clock)
                .expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(1))).build();
    }

    private AzureUploadStore.Builder storeBuilder() {
        return AzureUploadStore.builder(AzureTestEnvironment.containerWith(recorder))
                .prefix(AzureTestEnvironment.newPrefix()).blockSize(64 * KIB);
    }

    /** Operations of three PATCHes of {@code size} bytes each. */
    private List<List<String>> patchThrice(TusServer server, int size) {
        TusResponse created = server.handle(TckRequest.of("POST", "/files").header("Upload-Length", 10 * size));
        assertThat(created.status()).isEqualTo(201);
        String location = created.headers().first("Location").orElseThrow();
        List<List<String>> result = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            clock.now = clock.now.plusSeconds(60); // the sliding expiry moves on every PATCH
            recorder.reset();
            assertThat(server.handle(TckRequest.of("PATCH", location).header("Upload-Offset", (long) i * size)
                    .body(new byte[size])).status()).isEqualTo(204);
            result.add(recorder.operations());
        }
        return result;
    }

    @Test
    void everyWriteCommitsTheBlockListAndMergesSmallTails() {
        List<List<String>> ops = patchThrice(server(storeBuilder()), 10 * KIB);

        assertThat(ops.get(0)).containsExactly(
                "GET",              // find, before the lock
                "GET",              // find, under the lock (openWrite reuses it)
                "PUT block",        // the 10 KiB
                "PUT",              // state, If-Match
                "PUT blocklist",    // the bytes become part of the blob
                "PUT");             // expiry, If-Match (reuses the state just written)
        assertThat(ops.get(1)).containsExactly(
                "GET", "GET",
                "GET range",        // the previous 10 KiB block, merged into this one
                "PUT block", "PUT", "PUT blocklist", "PUT");
    }

    @Test
    void largePatchesNeedNoTailRead() {
        List<List<String>> ops = patchThrice(server(storeBuilder()), 2 * 1024 * KIB);

        assertThat(ops.get(1)).containsExactly("GET", "GET",
                "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block",
                "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block",
                "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block",
                "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block", "PUT block",
                "PUT", "PUT blocklist", "PUT");
    }

    @Test
    void onCompletionSkipsTheBlockListUntilTheEnd() {
        List<List<String>> ops = patchThrice(server(storeBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION)), 10 * KIB);

        assertThat(ops.get(0)).containsExactly("GET", "GET", "PUT block", "PUT", "PUT");
        assertThat(ops.get(1)).containsExactly("GET", "GET", "PUT block", "PUT", "PUT");
    }

    @Test
    void withoutReuseEveryStepReadsTheStateAgain() {
        List<List<String>> ops = patchThrice(server(storeBuilder().stateReuseWindow(Duration.ZERO)), 10 * KIB);

        assertThat(ops.get(0)).hasSize(8);
    }
}
