package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S3-store specifics beyond the TCK: layout, multipart decisions, part sizing, cleanup, customizer. */
class S3UploadStoreTest {

    static final int MIB = 1024 * 1024;

    static UploadSpec spec(String id, OptionalLong length) {
        return new UploadSpec(id, length, UploadMetadata.parse("filetype dGV4dC9wbGFpbg=="), UploadKind.REGULAR,
                Instant.EPOCH, Optional.empty());
    }

    static byte[] data(int size) {
        byte[] bytes = new byte[size];
        new Random(42).nextBytes(bytes);
        return bytes;
    }

    static UploadInfo append(S3UploadStore store, String id, byte[] data, int from, int to) throws Exception {
        UploadInfo upload = ((UploadLookup.Found) store.find(id)).upload();
        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap(data, from, to - from));
            session.commit();
        }
        return ((UploadLookup.Found) store.find(id)).upload();
    }

    static List<String> keys(S3UploadStore store) {
        String prefix = store.objectKey("");
        return S3TestEnvironment.client().listObjectsV2Paginator(b -> b.bucket(S3TestEnvironment.bucket()).prefix(prefix))
                .contents().stream().map(S3Object::key).map(k -> k.substring(prefix.length())).sorted().toList();
    }

    static int openMultipartUploads(S3UploadStore store) {
        return S3TestEnvironment.client().listMultipartUploads(b -> b.bucket(S3TestEnvironment.bucket())
                .prefix(store.objectKey(""))).uploads().size();
    }

    @Test
    void uploadSmallerThanAPartUsesASinglePutAndNoMultipart() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(3 * MIB);
        store.create(spec("small", OptionalLong.of(data.length)));

        append(store, "small", data, 0, MIB);
        assertThat(openMultipartUploads(store)).as("the first MiB only became a tail object").isZero();
        assertThat(keys(store)).hasSize(2).first().isEqualTo(".tus/small.info");
        assertThat(keys(store).get(1)).matches("\\.tus/small\\.part\\.\\d+");

        append(store, "small", data, MIB, data.length);

        assertThat(openMultipartUploads(store)).isZero();
        assertThat(keys(store)).containsExactly(".tus/small.info", "small");
        assertThat(S3TestEnvironment.read(store, "small")).isEqualTo(data);
    }

    @Test
    void largeUploadUsesMultipartAndCleansUp() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(5 * MIB + 10);
        store.create(spec("large", OptionalLong.of(data.length)));

        append(store, "large", data, 0, 5 * MIB + 3);
        assertThat(openMultipartUploads(store)).as("one full part uploaded").isEqualTo(1);

        append(store, "large", data, 5 * MIB + 3, data.length);

        assertThat(openMultipartUploads(store)).isZero();
        assertThat(keys(store)).containsExactly(".tus/large.info", "large");
        assertThat(S3TestEnvironment.read(store, "large")).isEqualTo(data);
    }

    @Test
    void partSizeGrowsSoKnownLengthsFitInTenThousandParts() {
        S3UploadStore store = S3UploadStore.builder(dummyClient(), "b").partSize(S3UploadStore.MIN_PART_SIZE).build();
        long oneTib = 1L << 40;

        int small = store.partSize(info(OptionalLong.of(100L * MIB)));
        int huge = store.partSize(info(OptionalLong.of(oneTib)));

        assertThat(small).isEqualTo(S3UploadStore.MIN_PART_SIZE);
        assertThat((long) huge * (S3UploadStore.MAX_PARTS - 1)).isGreaterThanOrEqualTo(oneTib);
    }

    @Test
    void deferredUploadsAreSizedFromMaxUploadSize() {
        long max = S3UploadStore.MAX_OBJECT_SIZE;
        S3UploadStore unbounded = S3UploadStore.builder(dummyClient(), "b").build();
        S3UploadStore bounded = S3UploadStore.builder(dummyClient(), "b").maxUploadSize(max).build();

        assertThat(unbounded.partSize(info(OptionalLong.empty()))).isEqualTo(8 * MIB);
        assertThat((long) bounded.partSize(info(OptionalLong.empty())) * (S3UploadStore.MAX_PARTS - 1))
                .isGreaterThanOrEqualTo(max);
        assertThatThrownBy(() -> S3UploadStore.builder(dummyClient(), "b").maxUploadSize(max + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deferredLengthDeclaredAfterTheDataAssemblesTheTail() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(6 * MIB);
        store.create(spec("deferred", OptionalLong.empty()));
        UploadInfo all = append(store, "deferred", data, 0, data.length);

        store.declareLength(all, data.length);

        assertThat(keys(store)).containsExactly(".tus/deferred.info", "deferred");
        assertThat(S3TestEnvironment.read(store, "deferred")).isEqualTo(data);
    }

    @Test
    void objectCustomizerSetsTheContentTypeOnBothPaths() throws Exception {
        S3ObjectCustomizer contentType = new S3ObjectCustomizer() {
            @Override
            public void createMultipartUpload(UploadInfo upload, CreateMultipartUploadRequest.Builder request) {
                upload.metadata().string("filetype").ifPresent(request::contentType);
            }

            @Override
            public void putObject(UploadInfo upload, PutObjectRequest.Builder request) {
                upload.metadata().string("filetype").ifPresent(request::contentType);
            }
        };
        S3UploadStore store = S3TestEnvironment.newStoreBuilder().objectCustomizer(contentType).build();
        byte[] large = data(5 * MIB + 1);
        store.create(spec("small", OptionalLong.of(3)));
        store.create(spec("large", OptionalLong.of(large.length)));

        append(store, "small", new byte[]{1, 2, 3}, 0, 3);
        append(store, "large", large, 0, large.length);

        assertThat(contentType(store, "small")).isEqualTo("text/plain");
        assertThat(contentType(store, "large")).isEqualTo("text/plain");
    }

    @Test
    void terminationRemovesEverythingButTheTombstone() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(5 * MIB + 10);
        store.create(spec("abc", OptionalLong.of(2L * data.length)));
        UploadInfo partway = append(store, "abc", data, 0, data.length); // a part plus a tail

        store.terminate(partway);

        assertThat(keys(store)).containsExactly(".tus/abc.gone");
        assertThat(openMultipartUploads(store)).isZero();
        assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
    }

    /** A3: the process died after CompleteMultipartUpload, before the state said so. */
    @Test
    void crashAfterCompletingTheMultipartUploadIsRepaired() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(5 * MIB + 10);
        store.create(spec("done", OptionalLong.of(data.length)));
        UploadInfo partway = append(store, "done", data, 0, 5 * MIB + 3); // one part uploaded, multipart open
        S3State before = state(store, "done");
        append(store, "done", data, 5 * MIB + 3, data.length);          // completes for real
        // put the state back to "completing", as a crash right after the completion leaves it
        writeState(store, partway.withOffset(data.length), new S3State(before.multipartId(),
                List.of(before.parts().get(0), new S3State.Part(2, 7, "\"unknown\"")), before.tailSeq(), before.tailSize(), false, true));

        UploadInfo found = ((UploadLookup.Found) store.find("done")).upload();

        assertThat(found.isComplete()).isTrue();
        assertThat(state(store, "done").assembled()).isTrue();
        assertThat(S3TestEnvironment.read(store, "done")).isEqualTo(data);
    }

    /** A3: the process died after recording "completing", before CompleteMultipartUpload ran. */
    @Test
    void crashBeforeCompletingTheMultipartUploadIsFinishedOnTheNextLookup() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(5 * MIB + 10);
        store.create(spec("pending", OptionalLong.empty())); // deferred: nothing completes on its own
        UploadInfo written = append(store, "pending", data, 0, data.length); // part 1 + 10 byte tail
        S3State state = state(store, "pending");
        String etag = S3TestEnvironment.client().uploadPart(b -> b.bucket(S3TestEnvironment.bucket())
                        .key(store.objectKey("pending")).uploadId(state.multipartId()).partNumber(2),
                software.amazon.awssdk.core.sync.RequestBody.fromBytes(java.util.Arrays.copyOfRange(data, 5 * MIB, data.length))).eTag();
        writeState(store, written.withLength(data.length), new S3State(state.multipartId(),
                List.of(state.parts().get(0), new S3State.Part(2, 10, etag)), state.tailSeq(), state.tailSize(), false, true));

        UploadInfo found = ((UploadLookup.Found) store.find("pending")).upload();

        assertThat(found.isComplete()).isTrue();
        assertThat(openMultipartUploads(store)).isZero();
        assertThat(S3TestEnvironment.read(store, "pending")).isEqualTo(data);
    }

    /** A4: S3 cannot store more than 5 TiB; such uploads are refused at creation. */
    @Test
    void uploadsLargerThanS3CanStoreAreRefused() {
        S3UploadStore store = S3TestEnvironment.newStore();

        assertThatThrownBy(() -> store.create(spec("huge", OptionalLong.of(S3UploadStore.MAX_OBJECT_SIZE + 1))))
                .isInstanceOf(java.io.IOException.class).hasMessageContaining("maximum object size");
    }

    /** A4: parts never grow past maxPartSize; the upload fails instead of allocating them. */
    @Test
    void partsLargerThanMaxPartSizeAreRefused() {
        S3UploadStore store = S3UploadStore.builder(dummyClient(), "b").maxPartSize(64 * MIB).build();

        assertThatThrownBy(() -> store.partSize(info(OptionalLong.of(1L << 40))))
                .isInstanceOf(S3UploadStore.UncheckedPartSizeException.class);
    }

    /** A8: after a late length declaration, the rest of the upload must fit in the parts left. */
    @Test
    void lateLengthDeclarationFitsInTheRemainingParts() {
        S3UploadStore store = S3UploadStore.builder(dummyClient(), "b").build();
        int used = 5_000;
        long inParts = used * 8L * MIB;
        long length = 1L << 40;

        int size = store.partSize(info(OptionalLong.of(length)), used, inParts);
        long partsNeeded = (length - inParts + size - 1) / size;

        assertThat(used + partsNeeded).isLessThanOrEqualTo(S3UploadStore.MAX_PARTS);
    }

    static S3State state(S3UploadStore store, String id) throws Exception {
        byte[] bytes = S3TestEnvironment.client().getObjectAsBytes(b -> b.bucket(S3TestEnvironment.bucket())
                .key(store.objectKey(".tus/" + id + ".info"))).asByteArray();
        return S3State.fromExtra(com.emtdev.tus.core.spi.UploadInfoCodec.decode(bytes).extra());
    }

    static void writeState(S3UploadStore store, UploadInfo info, S3State state) {
        S3TestEnvironment.client().putObject(b -> b.bucket(S3TestEnvironment.bucket()).key(store.objectKey(".tus/" + info.id() + ".info")),
                software.amazon.awssdk.core.sync.RequestBody.fromBytes(com.emtdev.tus.core.spi.UploadInfoCodec.encode(info, state.toExtra())));
    }

    @Test
    void partSizeBelowTheS3MinimumIsRejected() {
        assertThatThrownBy(() -> S3UploadStore.builder(dummyClient(), "b").partSize(MIB))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String contentType(S3UploadStore store, String id) {
        return S3TestEnvironment.client().headObject(b -> b.bucket(S3TestEnvironment.bucket())
                .key(store.objectKey(id))).contentType();
    }

    private static UploadInfo info(OptionalLong length) {
        return new UploadInfo("x", 0, length, UploadMetadata.empty(), UploadKind.REGULAR, Instant.EPOCH, Optional.empty());
    }

    private static S3Client dummyClient() {
        return S3Client.builder().region(Region.US_EAST_1).build();
    }
}
