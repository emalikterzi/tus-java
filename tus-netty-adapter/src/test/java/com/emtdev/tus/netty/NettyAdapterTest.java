package com.emtdev.tus.netty;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.store.file.FileUploadStore;
import com.emtdev.tus.tck.HttpAdapterContract;
import com.emtdev.tus.tck.RawHttpConnection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.ResourceLeakDetectorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The adapter as intended: {@link TusNettyHandler} inside somebody's existing Netty pipeline
 * ({@link ExistingApplication}), next to the application's own handler.
 */
class NettyAdapterTest {

    /** Every ByteBuf leak Netty detects in this JVM; checked after all tests. */
    static final List<String> LEAKS = new CopyOnWriteArrayList<>();

    static {
        // installed before any buffer class initializes, so every buffer is tracked
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        ResourceLeakDetectorFactory.setResourceLeakDetectorFactory(new ResourceLeakDetectorFactory() {
            @Override
            @SuppressWarnings("deprecation")
            public <T> ResourceLeakDetector<T> newResourceLeakDetector(Class<T> resource, int samplingInterval, long maxActive) {
                return new ResourceLeakDetector<>(resource, samplingInterval) {
                    @Override
                    protected boolean needReport() {
                        return true;
                    }

                    @Override
                    protected void reportTracedLeak(String resourceType, String records) {
                        LEAKS.add(resourceType + records);
                    }

                    @Override
                    protected void reportUntracedLeak(String resourceType) {
                        LEAKS.add(resourceType);
                    }
                };
            }
        });
    }

    @AfterAll
    static void noByteBufLeaked() throws InterruptedException {
        for (int round = 0; round < 5; round++) {
            System.gc();
            Thread.sleep(100);
            for (int i = 0; i < 100; i++) { // tracking new buffers reports collected leaks
                ByteBuf probe = ByteBufAllocator.DEFAULT.buffer(64);
                probe.release();
            }
        }
        assertThat(LEAKS).isEmpty();
    }

    static ExistingApplication start(TusServer server, Duration idleTimeout) throws InterruptedException {
        return new ExistingApplication(TusNettyHandler.settings(server).bodyIdleTimeout(idleTimeout).build());
    }

    static TusServer inMemory() {
        return TusServer.builder(new InMemoryUploadStore()).build();
    }

    @Nested
    class InMemoryStore extends HttpAdapterContract {
        ExistingApplication app;

        @Override
        protected int startServer(TusServer server) throws Exception {
            app = start(server, Duration.ofSeconds(10));
            return app.port();
        }

        @Override
        protected void stopServer() {
            app.close();
        }
    }

    @Nested
    class FileStore extends HttpAdapterContract {
        @TempDir
        Path directory;
        ExistingApplication app;

        @Override
        protected UploadStore createStore() throws Exception {
            return new FileUploadStore(directory, false);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) throws Exception {
            return Files.readAllBytes(((FileUploadStore) store).dataPath(id));
        }

        @Override
        protected int startServer(TusServer server) throws Exception {
            app = start(server, Duration.ofSeconds(10));
            return app.port();
        }

        @Override
        protected void stopServer() {
            app.close();
        }
    }

    @Nested
    class InsideAnExistingPipeline {

        ExistingApplication app;

        @AfterEach
        void stop() {
            if (app != null) {
                app.close();
            }
        }

        RawHttpConnection connect() throws Exception {
            return new RawHttpConnection("127.0.0.1", app.port());
        }

        @Test
        void requestsOutsideTheTusPathReachTheApplication() throws Exception {
            app = start(inMemory(), Duration.ofSeconds(5));

            try (RawHttpConnection connection = connect()) {
                connection.send("POST", "/health", Map.of(), "ping-body".getBytes());
                RawHttpConnection.Response own = connection.read();
                connection.send("OPTIONS", "/files", Map.of(), new byte[0]);
                RawHttpConnection.Response tus = connection.read();
                connection.send("GET", "/filesystem", Map.of(), new byte[0]); // shares only a prefix with /files
                RawHttpConnection.Response lookalike = connection.read();

                assertThat(own.body()).isEqualTo("app:POST /health:ping-body");
                assertThat(tus.status()).isEqualTo(204);
                assertThat(tus.header("Tus-Version")).isEqualTo("1.0.0");
                assertThat(lookalike.body()).isEqualTo("app:GET /filesystem:");
            }
        }

        @Test
        void theTusBasePathDecidesWhichRequestsAreTus() throws Exception {
            app = start(TusServer.builder(new InMemoryUploadStore())
                    .urlResolver(new PathUploadUrlResolver("/api/uploads")).build(), Duration.ofSeconds(5));

            try (RawHttpConnection connection = connect()) {
                connection.send("OPTIONS", "/api/uploads", Map.of(), new byte[0]);
                RawHttpConnection.Response tus = connection.read();
                connection.send("OPTIONS", "/files", Map.of(), new byte[0]);
                RawHttpConnection.Response own = connection.read();

                assertThat(tus.status()).isEqualTo(204);
                assertThat(own.body()).isEqualTo("app:OPTIONS /files:");
            }
        }

        @Test
        void malformedRequestIsHandedOnExactlyOnce() throws Exception {
            app = start(inMemory(), Duration.ofSeconds(5));

            try (RawHttpConnection connection = connect()) {
                // the codec turns a broken request line into a FullHttpRequest for /bad-request
                connection.sendBytes("THIS IS NOT HTTP\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));

                assertThat(connection.read().body()).startsWith("app:");
                assertThat(connection.responseWaiting(300)).as("exactly one response").isFalse();
            }
        }

        @Test
        void customizationsSeeTheNettyChannel() throws Exception {
            TusServer server = TusServer.builder(new InMemoryUploadStore())
                    .addResponseCustomizer((context, response) -> response.setHeader("X-Seen-Scheme", context.scheme()))
                    .addResponseCustomizer((context, response) -> response.setHeader("X-Local-Port",
                            context.attributes().get(TusNettyHandler.CHANNEL)
                                    .map(c -> Integer.toString(((InetSocketAddress) c.localAddress()).getPort()))
                                    .orElse("none")))
                    .build();
            app = start(server, Duration.ofSeconds(5));

            try (RawHttpConnection connection = connect()) {
                connection.send("OPTIONS", "/files", Map.of(), new byte[0]);

                RawHttpConnection.Response response = connection.read();
                assertThat(response.header("X-Local-Port")).isEqualTo(Integer.toString(app.port()));
                assertThat(response.header("X-Seen-Scheme")).as("no SslHandler in this pipeline").isEqualTo("http");
            }
        }

        @Test
        void idleBodyTimesOutKeepsWhatArrivedAndClosesTheConnection() throws Exception {
            app = start(inMemory(), Duration.ofMillis(300));
            try (RawHttpConnection connection = connect()) {
                connection.send("POST", "/files", Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 100), new byte[0]);
                String location = connection.read().header("Location");
                connection.sendHeaders("PATCH", location, Map.of("Tus-Resumable", "1.0.0", "Upload-Offset", 0,
                        "Content-Type", "application/offset+octet-stream", "Content-Length", 100));
                connection.sendBytes(new byte[40]); // then the client stalls

                RawHttpConnection.Response response = connection.read();

                assertThat(response.status()).as("retryable").isEqualTo(500);
                assertThat(connection.closedByServer(3000)).isTrue();
                try (RawHttpConnection check = connect()) {
                    check.send("HEAD", location, Map.of("Tus-Resumable", "1.0.0"), new byte[0]);
                    assertThat(check.read(true).header("Upload-Offset")).isEqualTo("40");
                }
            }
        }

        @Test
        void backpressureWithTinyWatermarks() throws Exception {
            assertExactUpload(1024, 4096);
        }

        @Test
        void zeroLowWatermarkStillResumesReading() throws Exception {
            assertExactUpload(0, 8192);
        }

        private void assertExactUpload(int low, int high) throws Exception {
            InMemoryUploadStore store = new InMemoryUploadStore();
            app = new ExistingApplication(TusNettyHandler.settings(TusServer.builder(store).build())
                    .watermarks(low, high).bodyIdleTimeout(Duration.ofSeconds(5)).build());
            byte[] data = new byte[2 * 1024 * 1024];
            new Random(7).nextBytes(data);

            try (RawHttpConnection connection = connect()) {
                connection.send("POST", "/files", Map.of("Tus-Resumable", "1.0.0", "Upload-Length", data.length), new byte[0]);
                String location = connection.read().header("Location");
                connection.send("PATCH", location, Map.of("Tus-Resumable", "1.0.0", "Upload-Offset", 0,
                        "Content-Type", "application/offset+octet-stream"), data);

                assertThat(connection.read().status()).isEqualTo(204);
                String id = location.substring(location.lastIndexOf('/') + 1);
                assertThat(Arrays.equals(store.content(id).orElseThrow(), data)).isTrue();
            }
        }

        @Test
        void http10KeepAliveIsConfirmed() throws Exception {
            app = start(inMemory(), Duration.ofSeconds(5));
            try (RawHttpConnection connection = connect()) {
                byte[] request = "OPTIONS /files HTTP/1.0\r\nConnection: keep-alive\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
                connection.sendBytes(request);
                RawHttpConnection.Response first = connection.read();
                connection.sendBytes(request);

                assertThat(first.header("Connection")).isEqualToIgnoringCase("keep-alive");
                assertThat(connection.read().status()).isEqualTo(204);
            }
        }
    }
}
