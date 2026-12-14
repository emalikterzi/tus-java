package com.emtdev.tus.examples.spring;

import com.emtdev.tus.tck.RawHttpConnection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "uploads.directory=target/test-uploads")
class TusExampleApplicationTest {

    @Value("${local.server.port}")
    int port;

    @Autowired
    UploadsConfigurer uploads;

    @Test
    void uploadInTwoRequestsAndGetNotified() throws Exception {
        String filename = Base64.getEncoder().encodeToString("notes.txt".getBytes(StandardCharsets.UTF_8));
        try (RawHttpConnection connection = new RawHttpConnection("127.0.0.1", port)) {
            connection.send("POST", "/files", Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 11,
                    "Upload-Metadata", "filename " + filename), new byte[0]);
            RawHttpConnection.Response created = connection.read();
            String location = created.header("Location");

            connection.send("PATCH", location, Map.of("Tus-Resumable", "1.0.0", "Upload-Offset", 0,
                    "Content-Type", "application/offset+octet-stream"), "hello ".getBytes(StandardCharsets.UTF_8));
            connection.read();
            connection.send("PATCH", location, Map.of("Tus-Resumable", "1.0.0", "Upload-Offset", 6,
                    "Content-Type", "application/offset+octet-stream"), "world".getBytes(StandardCharsets.UTF_8));
            RawHttpConnection.Response done = connection.read();

            assertThat(created.status()).isEqualTo(201);
            assertThat(created.header("Upload-Expires")).as("tus.expiration.after from application.yml").isNotNull();
            assertThat(done.header("Upload-Offset")).isEqualTo("11");
            assertThat(uploads.completed()).contains("notes.txt");
        }
    }

    @Test
    void demoPageIsServed() throws Exception {
        try (RawHttpConnection connection = new RawHttpConnection("127.0.0.1", port)) {
            connection.send("GET", "/", Map.of(), new byte[0]);
            RawHttpConnection.Response page = connection.read();
            connection.send("GET", "/demo.js", Map.of(), new byte[0]);
            RawHttpConnection.Response script = connection.read();

            assertThat(page.status()).isEqualTo(200);
            assertThat(page.body()).contains("tus-js-client@4.3.1", "integrity=");
            assertThat(script.body()).contains("new tus.Upload");
        }
    }

    @Test
    void corsPreflightIsAnsweredWithTheTusHeaders() throws Exception {
        try (RawHttpConnection connection = new RawHttpConnection("127.0.0.1", port)) {
            connection.send("OPTIONS", "/files", Map.of("Origin", "http://localhost:3000",
                    "Access-Control-Request-Method", "POST",
                    "Access-Control-Request-Headers", "tus-resumable,upload-length"), new byte[0]);
            RawHttpConnection.Response preflight = connection.read();

            assertThat(preflight.status()).isEqualTo(200);
            assertThat(preflight.header("Access-Control-Allow-Origin")).isEqualTo("http://localhost:3000");
        }
    }
}
