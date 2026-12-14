package com.emtdev.tus.core;

import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusResponse;
import org.junit.jupiter.api.BeforeEach;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

abstract class TusServerTestBase {

    InMemoryUploadStore store;
    TusServer server;

    @BeforeEach
    void setUpServer() {
        store = new InMemoryUploadStore();
        server = configure(TusServer.builder(store)).build();
    }

    /** Override to customize the server under test. */
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder;
    }

    TusResponse send(TestRequest request) {
        TusResponse response = server.handle(request);
        assertThat(response.headers().first("Tus-Resumable"))
                .as("G-03: every response carries Tus-Resumable")
                .contains("1.0.0");
        return response;
    }

    /** Creates an upload and returns its Location. */
    String create(long length) {
        TusResponse response = send(TestRequest.post(length));
        assertThat(response.status()).isEqualTo(201);
        return response.headers().first("Location").orElseThrow();
    }

    String idOf(String location) {
        return location.substring(location.lastIndexOf('/') + 1);
    }

    String content(String location) {
        return new String(store.content(idOf(location)).orElseThrow(), StandardCharsets.UTF_8);
    }

    static String header(TusResponse response, String name) {
        return response.headers().first(name).orElse(null);
    }
}
