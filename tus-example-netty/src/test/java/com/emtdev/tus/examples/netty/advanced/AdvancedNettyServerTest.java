package com.emtdev.tus.examples.netty.advanced;

import com.emtdev.tus.examples.customizations.AdvancedExampleContract;
import com.emtdev.tus.examples.customizations.AdvancedSetup;
import com.emtdev.tus.tck.RawHttpConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AdvancedNettyServerTest extends AdvancedExampleContract {

    @TempDir
    Path directory;

    AdvancedNettyServer server;

    @BeforeEach
    void start() throws Exception {
        server = new AdvancedNettyServer(new InetSocketAddress("127.0.0.1", 0), directory, "https://app.example.com",
                Duration.ofNanos(1));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Override
    protected int port() {
        return server.port();
    }

    @Override
    protected AdvancedSetup setup() {
        return server.setup();
    }

    @Test
    void corsPreflightsAreAnsweredByNettysCorsHandler() throws Exception {
        RawHttpConnection.Response preflight = send("OPTIONS", "/files", Map.of("Origin", "https://app.example.com",
                "Access-Control-Request-Method", "PATCH", "Access-Control-Request-Headers", "upload-offset"), new byte[0]);
        RawHttpConnection.Response created = create("alice-key", 3, metadata("filename", "a.txt"));

        assertThat(preflight.header("Access-Control-Allow-Origin")).isEqualTo("https://app.example.com");
        assertThat(preflight.header("Access-Control-Allow-Methods")).contains("PATCH");
        assertThat(created.status()).isEqualTo(201);
    }

    @Test
    void theApplicationsOtherRoutesStillWork() throws Exception {
        create("alice-key", 3, metadata("filename", "a.txt"));

        RawHttpConnection.Response metrics = send("GET", "/admin/metrics", Map.of(), new byte[0]);
        RawHttpConnection.Response unknown = send("GET", "/elsewhere", Map.of(), new byte[0]);

        assertThat(metrics.status()).isEqualTo(200);
        assertThat(metrics.body()).contains("requests.CREATE.201 1");
        assertThat(unknown.status()).isEqualTo(404);
    }
}
