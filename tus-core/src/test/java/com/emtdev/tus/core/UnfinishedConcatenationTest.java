package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** concatenation-unfinished: C-10, C-12, C-14. */
class UnfinishedConcatenationTest extends TusServerTestBase {

    final List<String> completed = new ArrayList<>();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.addListener(new UploadListener() {
            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) {
                completed.add(upload.kind().getClass().getSimpleName() + ":" + upload.id());
            }
        });
    }

    String partial(long length) {
        return header(send(TestRequest.post(length).header("Upload-Concat", "partial")), "Location");
    }

    String finalOf(String... partials) {
        TusResponse response = send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + String.join(" ", partials)));
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        return header(response, "Location");
    }

    @Test
    void c10_finalCanBeCreatedBeforeItsPartialsFinish() {
        String a = partial(5);
        String b = partial(6);
        send(TestRequest.patch(a, 0, "hello"));

        String fin = finalOf(a, b);
        TusResponse head = send(TestRequest.head(fin));

        assertThat(head.headers().contains("Upload-Offset")).as("C-12: no offset before concatenation").isFalse();
        assertThat(header(head, "Upload-Length")).as("C-14: computable").isEqualTo("11");
        assertThat(header(head, "Upload-Concat")).isEqualTo("final;" + a + " " + b);
        assertThat(completed).isEmpty();
    }

    @Test
    void finishingTheLastPartialAssemblesTheFinal() {
        String a = partial(5);
        String b = partial(6);
        String fin = finalOf(a, b);

        send(TestRequest.patch(b, 0, " world"));
        assertThat(completed).isEmpty();
        send(TestRequest.patch(a, 0, "hello"));

        TusResponse head = send(TestRequest.head(fin));
        assertThat(header(head, "Upload-Offset")).isEqualTo("11");
        assertThat(header(head, "Upload-Length")).isEqualTo("11");
        assertThat(content(fin)).isEqualTo("hello world");
        assertThat(completed).containsExactly("Final:" + idOf(fin));
    }

    @Test
    void deferredPartialLeavesTheFinalLengthUnknownUntilDeclared() {
        String a = partial(2);
        String b = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "partial")
                .header("Upload-Defer-Length", "1")), "Location");
        send(TestRequest.patch(a, 0, "ab"));
        String fin = finalOf(a, b);

        TusResponse before = send(TestRequest.head(fin));
        send(TestRequest.patch(b, 0, "cd").header("Upload-Length", 2));

        assertThat(before.headers().contains("Upload-Length")).isFalse();
        assertThat(before.headers().contains("Upload-Defer-Length")).as("a final's length is not deferred").isFalse();
        assertThat(header(send(TestRequest.head(fin)), "Upload-Length")).isEqualTo("4");
        assertThat(content(fin)).isEqualTo("abcd");
    }

    @Test
    void c11_patchOnAnUnfinishedFinalIs403() {
        String fin = finalOf(partial(3));

        assertThat(send(TestRequest.patch(fin, 0, "abc")).status()).isEqualTo(403);
    }

    @Test
    void headAssemblesWhenTheEagerTriggerWasMissed() {
        InMemoryUploadStore forgetful = new InMemoryUploadStore() {
            @Override
            public List<UploadInfo> unfinishedFinalsOf(String partialId) {
                return List.of(); // e.g. an index lost in a crash
            }
        };
        store = forgetful;
        server = configure(TusServer.builder(forgetful)).build();
        String a = partial(3);
        String fin = finalOf(a);
        send(TestRequest.patch(a, 0, "abc"));

        TusResponse head = send(TestRequest.head(fin));

        assertThat(header(head, "Upload-Offset")).isEqualTo("3");
        assertThat(content(fin)).isEqualTo("abc");
    }
}
