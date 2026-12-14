package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.s3.S3UploadStoreTest.MIB;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.append;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.data;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.keys;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.spec;
import static org.assertj.core.api.Assertions.assertThat;

/** B11: objects left behind by crashes and finals, and what the expiration sweep reads. */
class S3CleanupTest {

    /** A crash between writing the state and deleting the previous tail leaves that tail behind. */
    static void orphanTail(S3UploadStore store, String id, long sequence) {
        S3TestEnvironment.client().putObject(b -> b.bucket(S3TestEnvironment.bucket()).key(store.objectKey(".tus/" + id + ".part." + sequence)),
                RequestBody.fromBytes(new byte[]{9}));
    }

    @Test
    void completingAnUploadDeletesOrphanedTailsButNotAnotherUploadsKeys() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(3 * MIB);
        store.create(spec("a", OptionalLong.of(data.length)));
        store.create(spec("a.part.7", OptionalLong.of(10))); // an id that shares the tail prefix of "a"
        append(store, "a.part.7", new byte[10], 0, 4);
        append(store, "a", data, 0, MIB);
        orphanTail(store, "a", 12345);

        append(store, "a", data, MIB, data.length);

        assertThat(keys(store)).filteredOn(k -> !k.startsWith(".tus/a.part.7")).containsExactly(".tus/a.info", "a");
        assertThat(keys(store)).filteredOn(k -> k.startsWith(".tus/a.part.7")).hasSize(2); // its .info and tail
    }

    @Test
    void terminationDeletesOrphanedTails() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        store.create(spec("t", OptionalLong.of(100)));
        UploadInfo partway = append(store, "t", new byte[100], 0, 10);
        orphanTail(store, "t", 1);
        orphanTail(store, "t", 2);

        store.terminate(partway);

        assertThat(keys(store)).containsExactly(".tus/t.gone");
    }

    @Test
    void terminatingAnUnfinishedFinalRemovesItsMarkers() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        store.create(partial("p1", 5));
        store.create(partial("p2", 5));
        UploadInfo fin = store.createUnfinishedFinal(finalSpec("f", "p1", "p2"));
        assertThat(keys(store)).contains(".tus/p1.awaiting/f", ".tus/p2.awaiting/f");

        store.terminate(fin);

        assertThat(keys(store)).noneMatch(k -> k.contains(".awaiting/"));
        assertThat(keys(store)).containsExactlyInAnyOrder(".tus/p1.info", ".tus/p2.info", ".tus/f.gone");
    }

    @Test
    void assemblingAFinalRemovesItsMarkers() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        store.create(partial("p1", 3));
        store.create(partial("p2", 3));
        UploadInfo fin = store.createUnfinishedFinal(finalSpec("f", "p1", "p2", "p1"));
        UploadInfo p1 = append(store, "p1", new byte[]{1, 2, 3}, 0, 3);
        UploadInfo p2 = append(store, "p2", new byte[]{4, 5, 6}, 0, 3);

        store.assembleFinal(fin, List.of(p1, p2, p1));

        assertThat(keys(store)).noneMatch(k -> k.contains(".awaiting/"));
        assertThat(S3TestEnvironment.read(store, "f")).containsExactly(1, 2, 3, 4, 5, 6, 1, 2, 3);
    }

    @Test
    void expirationSweepReadsOnlyStateThatChangedOrExpired() throws Exception {
        S3TestEnvironment.RequestRecorder recorder = new S3TestEnvironment.RequestRecorder();
        String prefix = S3TestEnvironment.newStore().objectKey(""); // a fresh prefix
        S3UploadStore.Builder builder = S3UploadStore.builder(S3TestEnvironment.clientWith(recorder), S3TestEnvironment.bucket())
                .prefix(prefix).partSize(S3UploadStore.MIN_PART_SIZE);
        S3UploadStore store = builder.build();
        Instant now = Instant.parse("2026-06-01T00:00:00Z");
        store.create(expiring("old", now.minusSeconds(1)));
        store.create(expiring("later", now.plusSeconds(3600)));
        store.create(spec("done", OptionalLong.of(3)));
        append(store, "done", new byte[3], 0, 3);
        store.create(partial("x.info", 3));                 // its markers end in ".info" too
        store.createUnfinishedFinal(finalSpec("y.info", "x.info"));

        // another instance (fresh cache) reads every state object once
        S3UploadStore other = builder.build();
        recorder.reset();
        assertThat(other.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.count("GetObject")).isEqualTo(5); // old, later, done, x.info, y.info; no marker

        recorder.reset();
        assertThat(other.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.operations()).containsExactly("ListObjectsV2", "GetObject"); // only the expired one

        // the instance that wrote them knows them already
        recorder.reset();
        assertThat(store.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.operations()).containsExactly("ListObjectsV2", "GetObject");
    }

    static UploadSpec expiring(String id, Instant expiresAt) {
        return new UploadSpec(id, OptionalLong.of(10), UploadMetadata.empty(), UploadKind.REGULAR, Instant.EPOCH,
                Optional.of(expiresAt));
    }

    static UploadSpec partial(String id, long length) {
        return new UploadSpec(id, OptionalLong.of(length), UploadMetadata.empty(), UploadKind.PARTIAL, Instant.EPOCH,
                Optional.empty());
    }

    static UploadSpec finalSpec(String id, String... partials) {
        StringBuilder header = new StringBuilder("final;");
        for (String partial : partials) {
            header.append(" /files/").append(partial);
        }
        return new UploadSpec(id, OptionalLong.empty(), UploadMetadata.empty(),
                new UploadKind.Final(List.of(partials), header.toString()), Instant.EPOCH, Optional.empty());
    }
}
