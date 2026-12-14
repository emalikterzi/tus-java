package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusAttributes;
import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.DownloadPolicy;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.customize.UploadTransfer;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Operational features from the tusd comparison: B2 shutdown, B3 transfers, B4 observation, B5 downloads. */
@Timeout(10)
class OperationsTest extends TusServerTestBase {

    CompletableFuture<TusResponse> runAsync(TestRequest request) {
        CompletableFuture<TusResponse> future = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> future.complete(server.handle(request)));
        return future;
    }

    @Nested
    class Shutdown {

        @Test
        void b2_runningWritesKeepWhatTheyStoredAndEveryoneGets503() throws Exception {
            String location = create(10);
            TestBody.Live live = new TestBody.Live(1);
            CompletableFuture<TusResponse> running = runAsync(TestRequest.patch(location, 0, "").body(live));
            live.send("abc");
            assertThat(live.delivered.await(5, TimeUnit.SECONDS)).isTrue();

            boolean drained = server.shutdown(Duration.ofSeconds(5));
            TusResponse later = send(TestRequest.head(location));

            assertThat(drained).isTrue();
            assertThat(server.isShuttingDown()).isTrue();
            TusResponse interrupted = running.get(5, TimeUnit.SECONDS);
            assertThat(interrupted.status()).as("retryable").isEqualTo(503);
            assertThat(later.status()).isEqualTo(503);
            assertThat(header(later, "Retry-After")).isEqualTo("5");
            assertThat(content(location)).isEqualTo("abc");
        }
    }

    @Nested
    class Transfers {

        final List<Long> seen = new CopyOnWriteArrayList<>();

        TusServer withListener(UploadListener listener) {
            return TusServer.builder(store).progressInterval(Duration.ofNanos(1)).addListener(listener).build();
        }

        @Test
        void b3_progressIsReportedWhileWriting() {
            server = withListener(new UploadListener() {
                @Override
                public void onTransfer(TusRequestContext context, UploadTransfer transfer) {
                    seen.add(transfer.offset());
                }
            });
            String location = create(9);

            send(TestRequest.patch(location, 0, "").body(TestBody.of("abc", "def", "ghi")));

            assertThat(seen).containsExactly(3L, 6L, 9L);
        }

        @Test
        void b3_aListenerCanStopAndTerminateAnUpload() {
            server = withListener(new UploadListener() {
                @Override
                public void onTransfer(TusRequestContext context, UploadTransfer transfer) {
                    if (transfer.offset() > 4) {
                        transfer.stop(413, "Quota exceeded", true);
                    }
                }
            });
            String location = create(9);

            TusResponse response = send(TestRequest.patch(location, 0, "").body(TestBody.of("abc", "def", "ghi")));

            assertThat(response.status()).isEqualTo(413);
            assertThat(response.body()).isEqualTo("Quota exceeded");
            assertThat(send(TestRequest.head(location)).status()).as("terminated").isEqualTo(410);
        }

        @Test
        void b3_stoppingWithoutTerminationKeepsWhatArrived() {
            server = withListener(new UploadListener() {
                @Override
                public void onTransfer(TusRequestContext context, UploadTransfer transfer) {
                    if (transfer.offset() >= 6) {
                        transfer.stop(429, "Slow down", false);
                    }
                }
            });
            String location = create(9);

            TusResponse response = send(TestRequest.patch(location, 0, "").body(TestBody.of("abc", "def", "ghi")));

            assertThat(response.status()).isEqualTo(429);
            assertThat(content(location)).isEqualTo("abcdef");
        }

        @Test
        void b3_stopStatusMustBeAnError() {
            server = withListener(new UploadListener() {
                @Override
                public void onTransfer(TusRequestContext context, UploadTransfer transfer) {
                    assertThatThrownBy(() -> transfer.stop(200, "no", false)).isInstanceOf(IllegalArgumentException.class);
                    seen.add(transfer.offset());
                }
            });
            String location = create(3);

            assertThat(send(TestRequest.patch(location, 0, "abc")).status()).isEqualTo(204);
            assertThat(seen).isNotEmpty();
        }
    }

    @Nested
    class Observation {

        final List<String> outcomes = new CopyOnWriteArrayList<>();
        final List<String> requestIds = new CopyOnWriteArrayList<>();

        @Test
        void b4_observersSeeOperationStatusBytesAndRequestId() {
            server = TusServer.builder(store).addObserver((context, outcome) -> {
                outcomes.add(outcome.operation().map(Enum::name).orElse("-") + " " + outcome.status() + " " + outcome.bytesReceived());
                requestIds.add(context.attributes().get(TusAttributes.REQUEST_ID).orElseThrow());
                assertThat(outcome.duration().isNegative()).isFalse();
            }).build();
            String location = create(3);

            TusResponse patch = send(TestRequest.patch(location, 0, "abc").header("X-Request-ID", "req-42"));
            send(TestRequest.head("/elsewhere/x"));

            assertThat(outcomes).containsExactly("CREATE 201 0", "PATCH 204 3", "- 404 0");
            assertThat(requestIds.get(1)).isEqualTo("req-42");
            assertThat(header(patch, "X-Request-ID")).isEqualTo("req-42");
        }

        @Test
        void b4_unsafeOrMissingRequestIdsAreReplaced() {
            TusResponse missing = send(TestRequest.options("/files"));
            TusResponse unsafe = send(TestRequest.options("/files").header("X-Request-ID", "a b\tc<script>"));

            assertThat(header(missing, "X-Request-ID")).matches("[0-9a-f]{16}");
            assertThat(header(unsafe, "X-Request-ID")).matches("[0-9a-f]{16}");
        }
    }

    @Nested
    class Downloads {

        String uploaded(String data, String metadata) {
            TusResponse created = send(TestRequest.post(data.length()).header("Upload-Metadata", metadata));
            String location = header(created, "Location");
            send(TestRequest.patch(location, 0, data));
            return location;
        }

        static String body(TusResponse response) throws Exception {
            try (InputStream in = response.content().open()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        @Test
        void b5_offByDefault() {
            String location = create(1);

            assertThat(send(TestRequest.of("GET", location)).status()).isEqualTo(405);
        }

        @Test
        void b5_completeUploadsAreServedSafely() throws Exception {
            server = TusServer.builder(store).downloads(DownloadPolicy.safeDefaults()).build();
            String html = uploaded("<script>x</script>", "filename cGFnZS5odG1s,filetype dGV4dC9odG1s"); // page.html, text/html
            String png = uploaded("png", "filename YS5wbmc=,filetype aW1hZ2UvcG5n"); // a.png, image/png

            TusResponse page = server.handle(TestRequest.of("GET", html).without("Tus-Resumable"));
            TusResponse image = server.handle(TestRequest.of("GET", png).without("Tus-Resumable"));

            assertThat(page.status()).as("browsers send no Tus-Resumable").isEqualTo(200);
            assertThat(header(page, "Content-Type")).isEqualTo("text/html");
            assertThat(header(page, "Content-Disposition")).startsWith("attachment; filename=\"page.html\"");
            assertThat(header(page, "X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(body(page)).isEqualTo("<script>x</script>");
            assertThat(header(image, "Content-Disposition")).startsWith("inline");
        }

        @Test
        void b5_rangesAreServed() throws Exception {
            server = TusServer.builder(store).downloads(DownloadPolicy.safeDefaults()).build();
            String location = uploaded("0123456789", "filename eA==");

            TusResponse middle = send(TestRequest.of("GET", location).header("Range", "bytes=2-4"));
            TusResponse suffix = send(TestRequest.of("GET", location).header("Range", "bytes=-3"));
            TusResponse open = send(TestRequest.of("GET", location).header("Range", "bytes=8-"));
            TusResponse beyond = send(TestRequest.of("GET", location).header("Range", "bytes=20-30"));
            TusResponse multi = send(TestRequest.of("GET", location).header("Range", "bytes=0-1,4-5"));

            assertThat(middle.status()).isEqualTo(206);
            assertThat(header(middle, "Content-Range")).isEqualTo("bytes 2-4/10");
            assertThat(body(middle)).isEqualTo("234");
            assertThat(body(suffix)).isEqualTo("789");
            assertThat(body(open)).isEqualTo("89");
            assertThat(beyond.status()).isEqualTo(416);
            assertThat(header(beyond, "Content-Range")).isEqualTo("bytes */10");
            assertThat(multi.status()).as("multiple ranges: whole file").isEqualTo(200);
        }

        @Test
        void b5_incompleteAndForbiddenDownloads() {
            server = TusServer.builder(store).downloads(DownloadPolicy.safeDefaults()).addInterceptor(new TusInterceptor() {
                @Override
                public void authorize(TusRequestContext context, TusOperation operation, UploadInfo upload) {
                    if (operation == TusOperation.DOWNLOAD && context.headers().first("X-User").isEmpty()) {
                        throw new TusRejectException(403, "no");
                    }
                }
            }).build();
            String incomplete = create(5);
            String complete = uploaded("abc", "a YQ==");

            assertThat(send(TestRequest.of("GET", incomplete).header("X-User", "u")).status()).isEqualTo(409);
            assertThat(send(TestRequest.of("GET", complete)).status()).isEqualTo(403);
            assertThat(send(TestRequest.of("GET", complete).header("X-User", "u")).status()).isEqualTo(200);
        }

        @Test
        void b5_needsAStoreThatCanServeDownloads() {
            UploadStore withoutDownloads = new UploadStore() {
                @Override
                public UploadInfo create(com.emtdev.tus.core.upload.UploadSpec spec) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public UploadLookup find(String id) {
                    return new UploadLookup.Missing(id);
                }

                @Override
                public com.emtdev.tus.core.spi.WriteSession openWrite(UploadInfo upload) {
                    throw new UnsupportedOperationException();
                }
            };

            assertThatThrownBy(() -> TusServer.builder(withoutDownloads).downloads(DownloadPolicy.safeDefaults()).build())
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        void b5_rangeParsing() {
            assertThat(ProtocolHandler.parseRange("bytes=0-0", 5)).hasValueSatisfying(r -> assertThat(r).containsExactly(0, 0));
            assertThat(ProtocolHandler.parseRange("bytes=3-100", 5)).hasValueSatisfying(r -> assertThat(r).containsExactly(3, 4));
            assertThat(ProtocolHandler.parseRange("bytes=-0", 5)).hasValueSatisfying(r -> assertThat(r).isEmpty());
            assertThat(ProtocolHandler.parseRange("items=0-1", 5)).isEmpty();
            assertThat(ProtocolHandler.parseRange("bytes=a-b", 5)).isEmpty();
            assertThat(ProtocolHandler.parseRange("bytes=0-1", 0)).isEmpty();
        }
    }
}
