package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Regressions for the review against tusd (A1, A2, A6, A7). */
@Timeout(10)
class TusdReviewRegressionTest extends TusServerTestBase {

    final InMemoryUploadLocker locker = new InMemoryUploadLocker();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.locker(locker);
    }

    private CompletableFuture<TusResponse> runAsync(TestRequest request) {
        CompletableFuture<TusResponse> future = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> future.complete(server.handle(request)));
        return future;
    }

    private String partial(long length) {
        return header(send(TestRequest.post(length).header("Upload-Concat", "partial")), "Location");
    }

    /** A1: HEAD on an unfinished final and another partial completing must not stop a running partial upload. */
    @Test
    void a1_assemblingFinalsNeverInterruptsAPartialBeingUploaded() throws Exception {
        String a = partial(3);
        String b = partial(6);
        String fin = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a + " " + b)), "Location");
        TestBody.Live live = new TestBody.Live(1);
        CompletableFuture<TusResponse> runningB = runAsync(TestRequest.patch(b, 0, "").body(live));
        live.send("def");
        assertThat(live.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        TusResponse headOnFinal = send(TestRequest.head(fin));           // would assemble: B incomplete
        TusResponse finishA = send(TestRequest.patch(a, 0, "abc"));      // triggers assembly attempts
        live.send("ghi");
        live.end();

        assertThat(headOnFinal.status()).isEqualTo(200);
        assertThat(finishA.status()).isEqualTo(204);
        assertThat(runningB.get(5, TimeUnit.SECONDS).status()).as("B was not interrupted").isEqualTo(204);
        assertThat(content(fin)).isEqualTo("abcdefghi");
    }

    /** A1: creating an unfinished final while a partial is being uploaded neither waits for nor stops it. */
    @Test
    void a1_creatingAFinalDoesNotInterruptRunningPartials() throws Exception {
        String a = partial(3);
        TestBody.Live live = new TestBody.Live(1);
        CompletableFuture<TusResponse> runningA = runAsync(TestRequest.patch(a, 0, "").body(live));
        live.send("ab");
        assertThat(live.delivered.await(5, TimeUnit.SECONDS)).isTrue();

        TusResponse created = send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a));
        live.send("c");
        live.end();

        assertThat(created.status()).isEqualTo(201);
        assertThat(runningA.get(5, TimeUnit.SECONDS).status()).isEqualTo(204);
        assertThat(content(header(created, "Location"))).isEqualTo("abc");
    }

    /** A1: the expiration sweep skips an upload that is being written instead of stopping it. */
    @Test
    void a1_expirationSweepNeverInterruptsAnUpload() throws Exception {
        ExpirationTest.MutableClock clock = new ExpirationTest.MutableClock();
        server = TusServer.builder(store).locker(locker).clock(clock)
                .expirationPolicy(ExpirationPolicy.afterCreation(Duration.ofMinutes(1))).build();
        String location = create(4);
        TestBody.Live live = new TestBody.Live(1);
        CompletableFuture<TusResponse> running = runAsync(TestRequest.patch(location, 0, "").body(live));
        live.send("ab");
        assertThat(live.delivered.await(5, TimeUnit.SECONDS)).isTrue();
        clock.now = clock.now.plus(Duration.ofMinutes(2)); // expired while being written

        int removed = server.expireUploads(10);
        live.send("cd");
        live.end();

        assertThat(removed).isZero();
        assertThat(running.get(5, TimeUnit.SECONDS).status()).isEqualTo(204);
        assertThat(content(location)).isEqualTo("abcd");
    }

    /** A6: when the store fails mid-request, what it already holds is kept and the answer is retryable. */
    @Test
    void a6_storeFailureKeepsWhatWasStored() {
        InMemoryUploadStore failing = new InMemoryUploadStore() {
            @Override
            public WriteSession openWrite(UploadInfo upload) throws IOException {
                WriteSession inner = super.openWrite(upload);
                return new WriteSession() {
                    int writes;

                    @Override
                    public void write(ByteBuffer data) throws IOException {
                        if (++writes == 3) {
                            throw new IOException("disk full");
                        }
                        inner.write(data);
                    }

                    @Override
                    public long commit() throws IOException {
                        return inner.commit();
                    }

                    @Override
                    public void abort() throws IOException {
                        inner.abort();
                    }

                    @Override
                    public void close() throws IOException {
                        inner.close();
                    }
                };
            }
        };
        store = failing;
        server = TusServer.builder(failing).build();
        String location = create(9);

        TusResponse response = send(TestRequest.patch(location, 0, "").body(TestBody.of("abc", "def", "ghi")));

        assertThat(response.status()).as("retryable").isEqualTo(500);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("6");
        assertThat(content(location)).isEqualTo("abcdef");
    }

    /** A9: only POST may be overridden, to PATCH or DELETE; a HEAD carrying DELETE stays a HEAD. */
    @Test
    void a9_headCarryingDeleteDoesNotTerminate() {
        String location = create(3);

        TusResponse head = send(TestRequest.head(location).header("X-HTTP-Method-Override", "DELETE"));
        TusResponse get = send(TestRequest.of("GET", location).header("X-HTTP-Method-Override", "DELETE"));

        assertThat(head.status()).isEqualTo(200);
        assertThat(get.status()).isEqualTo(405);
        assertThat(send(TestRequest.head(location)).status()).as("still there").isEqualTo(200);
    }

    @Test
    void a9_postBecomesPatchForClientsWithoutPatch() {
        String location = create(3);

        TusResponse response = send(TestRequest.patch(location, 0, "abc").header("X-HTTP-Method-Override", "PATCH")
                .withMethod("POST"));

        assertThat(response.status()).isEqualTo(204);
        assertThat(content(location)).isEqualTo("abc");
    }

    @Test
    void a9_policyCanBeDisabledOrTakenLiterally() {
        server = TusServer.builder(store).methodOverride(com.emtdev.tus.core.customize.MethodOverridePolicy.disabled()).build();
        String location = create(3);
        assertThat(send(TestRequest.of("POST", location).header("X-HTTP-Method-Override", "DELETE")).status())
                .as("POST on an upload URL").isEqualTo(405);

        server = TusServer.builder(store).methodOverride(com.emtdev.tus.core.customize.MethodOverridePolicy.any()).build();
        assertThat(send(TestRequest.head(location).header("X-HTTP-Method-Override", "DELETE")).status()).isEqualTo(204);
    }

    /** A7: listeners run after the upload's lock is released, so they cannot hold up other requests. */
    @Test
    void a7_listenersRunOutsideTheUploadLock() {
        List<Boolean> lockFreeDuringListener = new ArrayList<>();
        server = TusServer.builder(store).locker(locker).addListener(new UploadListener() {
            @Override
            public void onProgress(TusRequestContext context, UploadInfo upload) {
                lockFreeDuringListener.add(lockIsFree(upload.id()));
            }

            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) {
                lockFreeDuringListener.add(lockIsFree(upload.id()));
            }
        }).build();
        String location = create(3);

        send(TestRequest.patch(location, 0, "abc"));

        assertThat(lockFreeDuringListener).containsExactly(true, true);
    }

    private boolean lockIsFree(String id) {
        try {
            Optional<UploadLock> lock = locker.acquire(id, Duration.ZERO, false, () -> { });
            lock.ifPresent(UploadLock::close);
            return lock.isPresent();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
