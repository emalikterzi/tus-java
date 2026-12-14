package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Concatenation: section C. */
class ConcatenationTest extends TusServerTestBase {

    final List<String> completed = new ArrayList<>();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.addListener(new UploadListener() {
            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) {
                completed.add(upload.kind().getClass().getSimpleName());
            }
        });
    }

    String partial(String data) {
        TusResponse created = send(TestRequest.post(data.length()).header("Upload-Concat", "partial")
                .header("Upload-Metadata", "part YQ=="));
        String location = header(created, "Location");
        send(TestRequest.patch(location, 0, data));
        return location;
    }

    TestRequest finalOf(String... locations) {
        return TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + String.join(" ", locations));
    }

    @Test
    void c04_c07_concatenatesInOrder() {
        String a = partial("hello");
        String b = partial(" world");

        TusResponse response = send(finalOf(a, b));

        assertThat(response.status()).isEqualTo(201);
        String location = header(response, "Location");
        assertThat(content(location)).isEqualTo("hello world");
        TusResponse head = send(TestRequest.head(location));
        assertThat(header(head, "Upload-Length")).isEqualTo("11");
        assertThat(header(head, "Upload-Offset")).as("C-12: equal after concatenation").isEqualTo("11");
        assertThat(header(head, "Upload-Concat")).as("C-14: as received").isEqualTo("final;" + a + " " + b);
    }

    @Test
    void c03_onlyTheFinalUploadFiresCompleted() {
        send(finalOf(partial("ab"), partial("cd")));

        assertThat(completed).containsExactly("Final");
    }

    @Test
    void c09_samePartialMayRepeatAndBeReused() {
        String a = partial("ab");

        String first = header(send(finalOf(a, a)), "Location");
        String second = header(send(finalOf(a)), "Location");

        assertThat(content(first)).isEqualTo("abab");
        assertThat(content(second)).isEqualTo("ab");
    }

    @Test
    void c08_partialMetadataIsNotCarriedOver() {
        String location = header(send(finalOf(partial("ab"))), "Location");

        assertThat(send(TestRequest.head(location)).headers().contains("Upload-Metadata")).isFalse();
    }

    @Test
    void c13_c14_partialHeadHasOffsetAndConcatHeader() {
        String a = partial("ab");

        TusResponse head = send(TestRequest.head(a));

        assertThat(header(head, "Upload-Offset")).isEqualTo("2");
        assertThat(header(head, "Upload-Concat")).isEqualTo("partial");
    }

    @Test
    void c11_patchOnFinalIs403() {
        String location = header(send(finalOf(partial("ab"))), "Location");

        assertThat(send(TestRequest.patch(location, 2, "x")).status()).isEqualTo(403);
    }

    @Test
    void c05_finalWithUploadLengthIs400() {
        assertThat(send(finalOf(partial("ab")).header("Upload-Length", 2)).status()).isEqualTo(400);
    }

    @Test
    void c06_regularUploadCannotBeConcatenated() {
        String regular = create(2);
        send(TestRequest.patch(regular, 0, "ab"));

        assertThat(send(finalOf(regular)).status()).isEqualTo(400);
    }

    @Test
    void c10_unfinishedPartialIs400WithoutConcatenationUnfinished() {
        server = TusServer.builder(store).disable(TusExtension.CONCATENATION_UNFINISHED).build();
        String location = header(send(TestRequest.post(5).header("Upload-Concat", "partial")), "Location");

        assertThat(send(finalOf(location)).status()).isEqualTo(400);
    }

    @Test
    void c06_foreignOrUnknownUrlsAre400() {
        assertThat(send(finalOf("https://other.example.org/elsewhere/a")).status()).isEqualTo(400);
        assertThat(send(finalOf("/files/doesnotexist")).status()).isEqualTo(400);
        assertThat(send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;")).status()).isEqualTo(400);
    }

    @Test
    void invalidConcatValueIs400() {
        assertThat(send(TestRequest.post(1).header("Upload-Concat", "something")).status()).isEqualTo(400);
    }
}
