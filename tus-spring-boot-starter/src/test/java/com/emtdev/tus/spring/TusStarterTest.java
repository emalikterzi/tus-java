package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.store.file.FileUploadStore;
import com.emtdev.tus.tck.RawHttpConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TusStarterTest {

    @TempDir
    Path directory;

    ConfigurableApplicationContext context;

    @AfterEach
    void close() {
        if (context != null) {
            context.close();
        }
    }

    /** The minimal setup: a configurer that only says where uploads go. */
    static class FileConfigurer extends TusServerConfigurer {
        private final Path directory;

        FileConfigurer(Path directory) {
            this.directory = directory;
        }

        @Override
        public UploadStore uploadStore() throws java.io.IOException {
            return new FileUploadStore(directory);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class Defaults {
        @Bean
        TusServerConfigurer uploads(@Value("${test.uploads}") Path directory) {
            return new FileConfigurer(directory);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class Customized {

        /** Picked up as a bean: no configurer needed. */
        @Bean
        ResponseCustomizer poweredBy() {
            return (ctx, response) -> response.setHeader("X-Powered-By", "tus-spring");
        }

        /** Picked up as a bean: refuses uploads without a user. */
        @Bean
        TusInterceptor requireUser() {
            return new TusInterceptor() {
                @Override
                public Optional<TusResponse> preHandle(TusRequestContext ctx, TusOperation operation) {
                    if (operation == TusOperation.CREATE && ctx.headers().first("X-User").isEmpty()) {
                        throw new TusRejectException(401, "X-User required");
                    }
                    return Optional.empty();
                }
            };
        }

        /** The configurer supplies the store and has the last word. */
        @Bean
        TusServerConfigurer prefixedIds(@Value("${test.uploads}") Path directory) {
            return new FileConfigurer(directory) {
                @Override
                public void configure(TusServer.Builder builder) {
                    builder.idGenerator((ctx, request) -> ctx.headers().first("X-User").orElseThrow() + "-upload");
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class OwnServer {

        @Bean
        UploadStore store() {
            return new InMemoryUploadStore();
        }

        /** The developer's own server: the default one and tus.* server properties back off. */
        @Bean
        TusServer tusServer(UploadStore store) {
            return TusServer.builder(store).build();
        }
    }

    int start(Class<?> application, String... properties) {
        context = new SpringApplicationBuilder(application)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=0", "spring.main.banner-mode=off", "test.uploads=" + directory)
                .properties(properties)
                .run();
        return context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    RawHttpConnection.Response send(int port, String method, String uri, Map<String, ?> headers, byte[] body) throws Exception {
        try (RawHttpConnection connection = new RawHttpConnection("127.0.0.1", port)) {
            connection.send(method, uri, headers, body);
            return connection.read(method.equals("HEAD"));
        }
    }

    @Test
    void theConfigurersStoreReceivesTheUploads() throws Exception {
        int port = start(Defaults.class);

        RawHttpConnection.Response created = send(port, "POST", "/files", Map.of("Tus-Resumable", "1.0.0",
                "Upload-Length", 5, "Content-Type", "application/offset+octet-stream"), "hello".getBytes());
        String id = created.header("Location").substring("/files/".length());

        assertThat(created.status()).isEqualTo(201);
        assertThat(context.getBean(TusServer.class).store()).isInstanceOf(FileUploadStore.class);
        assertThat(Files.readString(directory.resolve(id + ".bin"))).isEqualTo("hello");
    }

    @Test
    void propertiesConfigureTheDefaultServer() throws Exception {
        int port = start(Defaults.class, "tus.path=/api/uploads", "tus.max-size=1KB",
                "tus.expiration.after=1h", "tus.disabled-extensions=termination,checksum-trailer");

        RawHttpConnection.Response options = send(port, "OPTIONS", "/api/uploads", Map.of(), new byte[0]);
        RawHttpConnection.Response tooLarge = send(port, "POST", "/api/uploads",
                Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 2048), new byte[0]);
        RawHttpConnection.Response created = send(port, "POST", "/api/uploads",
                Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 10), new byte[0]);

        assertThat(options.header("Tus-Max-Size")).isEqualTo("1024");
        assertThat(options.header("Tus-Extension")).contains("expiration").doesNotContain("termination", "checksum-trailer");
        assertThat(tooLarge.status()).isEqualTo(413);
        assertThat(created.header("Location")).startsWith("/api/uploads/");
        assertThat(created.header("Upload-Expires")).isNotNull();
        assertThat(context.getBean(TusExpirationSweeper.class).isRunning()).isTrue();
    }

    @Test
    void contextPathIsPartOfTheLocation() throws Exception {
        int port = start(Defaults.class, "server.servlet.context-path=/app");

        RawHttpConnection.Response created = send(port, "POST", "/app/files",
                Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 1), new byte[0]);
        RawHttpConnection.Response head = send(port, "HEAD", created.header("Location"), Map.of("Tus-Resumable", "1.0.0"), new byte[0]);

        assertThat(created.header("Location")).startsWith("/app/files/");
        assertThat(head.status()).isEqualTo(200);
    }

    @Test
    void customizationBeansAndConfigurersAreApplied() throws Exception {
        int port = start(Customized.class);

        RawHttpConnection.Response anonymous = send(port, "POST", "/files",
                Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 1), new byte[0]);
        RawHttpConnection.Response alice = send(port, "POST", "/files",
                Map.of("Tus-Resumable", "1.0.0", "Upload-Length", 1, "X-User", "alice"), new byte[0]);

        assertThat(anonymous.status()).isEqualTo(401);
        assertThat(anonymous.header("X-Powered-By")).isEqualTo("tus-spring");
        assertThat(alice.header("Location")).isEqualTo("/files/alice-upload");
    }

    @Test
    void ownTusServerReplacesTheDefault() throws Exception {
        int port = start(OwnServer.class, "tus.max-size=1KB");

        RawHttpConnection.Response options = send(port, "OPTIONS", "/files", Map.of(), new byte[0]);

        assertThat(context.getBeansOfType(TusServer.class)).hasSize(1);
        assertThat(options.header("Tus-Max-Size")).as("the developer's server has no limit").isNull();
        assertThat(context.getBean(UploadStore.class)).isInstanceOf(InMemoryUploadStore.class);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class WithoutAnnotation {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class SchemeEcho {
        @Bean
        TusServerConfigurer uploads(@Value("${test.uploads}") Path directory) {
            return new FileConfigurer(directory);
        }

        @Bean
        ResponseCustomizer echoScheme() {
            return (ctx, response) -> response.setHeader("X-Seen-Scheme", ctx.scheme());
        }
    }

    /** A10: the adapter passes the scheme on; behind a proxy, Spring's forward-headers handling feeds it. */
    @Test
    void schemeReachesTheCore() throws Exception {
        int port = start(SchemeEcho.class, "server.forward-headers-strategy=native");

        RawHttpConnection.Response direct = send(port, "OPTIONS", "/files", Map.of(), new byte[0]);
        RawHttpConnection.Response proxied = send(port, "OPTIONS", "/files", Map.of("X-Forwarded-Proto", "https"), new byte[0]);

        assertThat(direct.header("X-Seen-Scheme")).isEqualTo("http");
        assertThat(proxied.header("X-Seen-Scheme")).isEqualTo("https");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class WithoutConfigurer {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class TwoConfigurers {
        @Bean
        TusServerConfigurer first(@Value("${test.uploads}") Path directory) {
            return new FileConfigurer(directory);
        }

        @Bean
        TusServerConfigurer second(@Value("${test.uploads}") Path directory) {
            return new FileConfigurer(directory);
        }
    }

    @Test
    void storageIsMandatory() {
        assertThatThrownBy(() -> start(WithoutConfigurer.class))
                .rootCause().isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TusServerConfigurer").hasMessageContaining("uploadStore()");
    }

    @Test
    void onlyOneConfigurerDecidesTheStorage() {
        assertThatThrownBy(() -> start(TwoConfigurers.class))
                .rootCause().isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Exactly one TusServerConfigurer");
    }

    @Test
    void theStarterOnTheClasspathAloneDoesNothing() throws Exception {
        int port = start(WithoutAnnotation.class);

        assertThat(context.getBeanNamesForType(TusServer.class)).isEmpty();
        assertThat(context.getBeanNamesForType(TusController.class)).isEmpty();
        assertThat(send(port, "OPTIONS", "/files", Map.of(), new byte[0]).header("Tus-Version")).isNull();
    }

    @Test
    void excludedLikeAnyAutoConfiguration() {
        start(Defaults.class, "spring.autoconfigure.exclude=com.emtdev.tus.spring.TusAutoConfiguration");

        assertThat(context.getBeanNamesForType(TusServer.class)).isEmpty();
    }

    @Test
    void otherControllersKeepWorking() throws Exception {
        int port = start(Defaults.class);

        RawHttpConnection.Response unknown = send(port, "GET", "/elsewhere", Map.of(), new byte[0]);

        assertThat(unknown.status()).isEqualTo(404); // Spring's own 404, not tus
        assertThat(unknown.header("Tus-Resumable")).isNull();
    }

    // ------------------------------------------------------------ operations (B2, B4, B5)

    static final java.util.List<String> OBSERVED = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class InMemoryWithObserver {
        @Bean
        TusServerConfigurer inMemory() {
            return new TusServerConfigurer() {
                @Override
                public UploadStore uploadStore() {
                    return new InMemoryUploadStore();
                }
            };
        }

        @Bean
        com.emtdev.tus.core.customize.TusObserver recorder() {
            return (ctx, outcome) -> OBSERVED.add(outcome.operation().map(Enum::name).orElse("-") + " " + outcome.status());
        }
    }

    @Test
    void downloadsObserversAndRequestIdsAreWired() throws Exception {
        OBSERVED.clear();
        int port = start(InMemoryWithObserver.class, "tus.downloads=true");
        RawHttpConnection.Response created = send(port, "POST", "/files", Map.of("Tus-Resumable", "1.0.0",
                "Upload-Length", 5, "Content-Type", "application/offset+octet-stream", "X-Request-ID", "r-1"),
                "hello".getBytes());

        RawHttpConnection.Response download = send(port, "GET", created.header("Location"), Map.of(), new byte[0]);

        assertThat(created.header("X-Request-ID")).isEqualTo("r-1");
        assertThat(download.status()).isEqualTo(200);
        assertThat(download.body()).isEqualTo("hello");
        assertThat(download.header("Content-Disposition")).isEqualTo("attachment");
        assertThat(OBSERVED).containsExactly("CREATE 201", "DOWNLOAD 200");
    }

    @Test
    void stoppingTheApplicationShutsTheTusServerDown() {
        start(Defaults.class);
        TusServer server = context.getBean(TusServer.class);

        context.close();

        assertThat(server.isShuttingDown()).isTrue();
    }
}
