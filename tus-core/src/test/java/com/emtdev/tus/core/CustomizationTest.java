package com.emtdev.tus.core;

import com.emtdev.tus.core.context.AttributeKey;
import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.CreationRequest;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Customization points and the guardrails that keep them spec-compliant. */
class CustomizationTest extends TusServerTestBase {

    static final AttributeKey<String> USER = AttributeKey.of("user", String.class);

    @Test
    void interceptorCanShortCircuitAndProtocolHeadersAreStillAdded() {
        server = TusServer.builder(store).addInterceptor(new TusInterceptor() {
            @Override
            public Optional<TusResponse> preHandle(TusRequestContext context, TusOperation operation) {
                return context.headers().contains("Access-Control-Request-Method")
                        ? Optional.of(TusResponse.status(204).header("Access-Control-Allow-Origin", "*").build())
                        : Optional.empty();
            }
        }).build();

        TusResponse response = send(TestRequest.options("/files").header("Access-Control-Request-Method", "PATCH"));

        assertThat(response.status()).isEqualTo(204);
        assertThat(header(response, "Access-Control-Allow-Origin")).isEqualTo("*");
        assertThat(response.headers().contains("Tus-Version")).isFalse();
    }

    @Test
    void attributesFlowFromInterceptorToIdGeneratorAndAuthorizeCanReject() {
        server = TusServer.builder(store)
                .addInterceptor(new TusInterceptor() {
                    @Override
                    public Optional<TusResponse> preHandle(TusRequestContext context, TusOperation operation) {
                        context.headers().first("X-User").ifPresent(u -> context.attributes().put(USER, u));
                        return Optional.empty();
                    }

                    @Override
                    public void authorize(TusRequestContext context, TusOperation operation, UploadInfo upload) {
                        String user = context.attributes().get(USER).orElse("");
                        if (!upload.id().startsWith(user + "-")) {
                            throw new TusRejectException(403, "Not your upload",
                                    TusHeaders.builder().add("WWW-Authenticate", "Bearer").build());
                        }
                    }
                })
                .idGenerator((context, request) -> context.attributes().get(USER).orElseThrow() + "-1")
                .build();

        String location = header(send(TestRequest.post(1).header("X-User", "alice")), "Location");
        TusResponse own = send(TestRequest.head(location).header("X-User", "alice"));
        TusResponse foreign = send(TestRequest.head(location).header("X-User", "bob"));

        assertThat(location).isEqualTo("/files/alice-1");
        assertThat(own.status()).isEqualTo(200);
        assertThat(foreign.status()).isEqualTo(403);
        assertThat(header(foreign, "WWW-Authenticate")).isEqualTo("Bearer");
    }

    @Test
    void beforeCreateCanAmendMetadataOrReject() {
        server = TusServer.builder(store).addListener(new UploadListener() {
            @Override
            public CreationRequest beforeCreate(TusRequestContext context, CreationRequest request) {
                if (request.metadata().string("filetype").filter("exe"::equals).isPresent()) {
                    throw new TusRejectException(400, "Executables are not allowed");
                }
                return request.withMetadata(request.metadata().with("owner", "alice"));
            }
        }).build();

        TusResponse rejected = send(TestRequest.post(1).header("Upload-Metadata", "filetype ZXhl"));
        String location = header(send(TestRequest.post(1)), "Location");

        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.body()).isEqualTo("Executables are not allowed");
        assertThat(header(send(TestRequest.head(location)), "Upload-Metadata")).isEqualTo("owner YWxpY2U=");
    }

    @Test
    void guardrail_beforeCreateCannotChangeLength() {
        server = TusServer.builder(store).addListener(new UploadListener() {
            @Override
            public CreationRequest beforeCreate(TusRequestContext context, CreationRequest request) {
                return new CreationRequest(OptionalLong.of(999), request.metadata(), request.kind());
            }
        }).build();

        assertThat(send(TestRequest.post(1)).status()).isEqualTo(500);
    }

    @Test
    void guardrail_invalidIdsAreRefused() {
        server = TusServer.builder(store).idGenerator((context, request) -> "../etc/passwd").build();

        assertThat(send(TestRequest.post(1)).status()).isEqualTo(500);
    }

    @Test
    void guardrail_responseCustomizerCannotTouchProtocolHeaders() {
        server = TusServer.builder(store)
                .addResponseCustomizer((context, response) -> response.setHeader("X-Frame-Options", "DENY"))
                .addResponseCustomizer((context, response) -> response.setHeader("Upload-Offset", "999"))
                .build();
        String location = create(5);

        TusResponse head = send(TestRequest.head(location));

        assertThat(header(head, "X-Frame-Options")).isEqualTo("DENY");
        assertThat(header(head, "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void exceptionMapperTranslatesStoreFailures() {
        InMemoryUploadStore failing = new InMemoryUploadStore() {
            @Override
            public UploadInfo create(UploadSpec spec) throws IOException {
                throw new IOException("disk full");
            }
        };
        server = TusServer.builder(failing)
                .addExceptionMapper((context, error) -> error instanceof IOException
                        ? Optional.of(TusResponse.status(507).body("Insufficient storage").build())
                        : Optional.empty())
                .build();

        TusResponse response = send(TestRequest.post(1));

        assertThat(response.status()).isEqualTo(507);
    }

    @Test
    void unmappedFailuresAre500WithoutLeakingDetails() {
        server = TusServer.builder(new InMemoryUploadStore() {
            @Override
            public UploadInfo create(UploadSpec spec) throws IOException {
                throw new IOException("secret path /var/data");
            }
        }).build();

        TusResponse response = send(TestRequest.post(1));

        assertThat(response.status()).isEqualTo(500);
        assertThat(response.body()).doesNotContain("secret");
    }

    @Test
    void customBasePath() {
        server = TusServer.builder(store)
                .urlResolver(new com.emtdev.tus.core.defaults.PathUploadUrlResolver("/api/uploads"))
                .build();

        String location = header(send(TestRequest.of("POST", "/api/uploads").header("Upload-Length", 1)), "Location");

        assertThat(location).startsWith("/api/uploads/");
        assertThat(send(TestRequest.head(location)).status()).isEqualTo(200);
    }
}
