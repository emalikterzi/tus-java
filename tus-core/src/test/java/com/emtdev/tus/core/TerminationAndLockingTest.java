package com.emtdev.tus.core;

import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.http.TusResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Termination (section T) and the stale-lock scenario X-01. */
@Timeout(10)
class TerminationAndLockingTest extends TusServerTestBase {

    final InMemoryUploadLocker locker = new InMemoryUploadLocker();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.locker(locker).lockTimeout(Duration.ofSeconds(2));
    }

    @Test
    void t02_t03_deleteThenGone() {
        String location = create(5);

        assertThat(send(TestRequest.of("DELETE", location)).status()).isEqualTo(204);
        assertThat(send(TestRequest.head(location)).status()).isEqualTo(410);
        assertThat(send(TestRequest.patch(location, 0, "x")).status()).isEqualTo(410);
    }

    @Test
    void t03_deleteUnknownIs404() {
        assertThat(send(TestRequest.of("DELETE", "/files/nope")).status()).isEqualTo(404);
    }

    @Test
    void t05_deleteWithoutTerminationIs405() {
        server = TusServer.builder(store).disable(TusExtension.TERMINATION).build();
        String location = create(5);

        assertThat(send(TestRequest.of("DELETE", location)).status()).isEqualTo(405);
    }

    /**
     * A client resumes while the server still reads its previous, stalled PATCH. By default HEAD
     * does not disturb the writer: the client sees the committed offset, its PATCH stops the stale
     * writer and gets 409, and the retried HEAD shows what the stale writer stored.
     */
    @Test
    void x01_resumeOverAStalledPatchConvergesThrough409() throws Exception {
        String location = create(10);
        TestBody.Live stalled = new TestBody.Live(1);
        CompletableFuture<TusResponse> first = runAsync(TestRequest.patch(location, 0, "").body(stalled));
        stalled.send("abc");
        assertThat(stalled.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        TusResponse staleHead = send(TestRequest.head(location));
        TusResponse conflict = send(TestRequest.patch(location, 0, "abcdefg"));
        TusResponse head = send(TestRequest.head(location));
        TusResponse resumed = send(TestRequest.patch(location, 3, "defg"));

        assertThat(header(staleHead, "Upload-Offset")).isEqualTo("0");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(header(head, "Upload-Offset")).isEqualTo("3");
        assertThat(resumed.status()).isEqualTo(204);
        assertThat(content(location)).isEqualTo("abcdefg");
        assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(400);
        assertThat(stalled.allReleased()).isTrue();
        assertThat(locker.activeLocks()).isZero();
    }

    @Test
    void x01_healthyPatchIsNotDisturbedByHeadPolling() throws Exception {
        String location = create(6);
        TestBody.Live live = new TestBody.Live(1);
        CompletableFuture<TusResponse> patch = runAsync(TestRequest.patch(location, 0, "").body(live));
        live.send("abc");
        assertThat(live.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(send(TestRequest.head(location)).status()).isEqualTo(200);
        live.send("def");
        live.end();

        TusResponse response = patch.get(5, TimeUnit.SECONDS);
        assertThat(response.status()).isEqualTo(204);
        assertThat(header(response, "Upload-Offset")).isEqualTo("6");
    }

    /** Opt-in tusd behaviour: HEAD asks the writer to commit, so the offset is exact at once. */
    @Test
    void x01_lockOnHeadReportsWhatAStalledPatchStored() throws Exception {
        server = TusServer.builder(store).locker(locker).lockOnHead(true).build();
        String location = create(10);
        TestBody.Live stalled = new TestBody.Live(1);
        CompletableFuture<TusResponse> first = runAsync(TestRequest.patch(location, 0, "").body(stalled));
        stalled.send("abc");
        assertThat(stalled.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        TusResponse head = send(TestRequest.head(location));
        TusResponse resumed = send(TestRequest.patch(location, 3, "defg"));

        assertThat(header(head, "Upload-Offset")).isEqualTo("3");
        assertThat(resumed.status()).isEqualTo(204);
        assertThat(content(location)).isEqualTo("abcdefg");
        assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(400);
        assertThat(stalled.allReleased()).isTrue();
        assertThat(locker.activeLocks()).isZero();
    }

    @Test
    void t04_deleteStopsARunningPatch() throws Exception {
        String location = create(10);
        TestBody.Live stalled = new TestBody.Live(1);
        CompletableFuture<TusResponse> patch = runAsync(TestRequest.patch(location, 0, "").body(stalled));
        stalled.send("ab");
        assertThat(stalled.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(send(TestRequest.of("DELETE", location)).status()).isEqualTo(204);
        assertThat(patch.get(5, TimeUnit.SECONDS).status()).isIn(400, 410);
        assertThat(send(TestRequest.head(location)).status()).isEqualTo(410);
    }

    @Test
    @SuppressWarnings("try")
    void lockTimeoutIs500WhenTheHolderDoesNotRelease() throws Exception {
        server = TusServer.builder(store).locker(locker).lockTimeout(Duration.ofMillis(100)).build();
        String location = create(10);
        try (var ignored = locker.acquire(idOf(location), Duration.ZERO, true, () -> { }).orElseThrow()) {
            assertThat(send(TestRequest.patch(location, 0, "a")).status()).isEqualTo(500);
        }
    }

    private CompletableFuture<TusResponse> runAsync(TestRequest request) {
        CompletableFuture<TusResponse> future = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> future.complete(server.handle(request)));
        return future;
    }
}
