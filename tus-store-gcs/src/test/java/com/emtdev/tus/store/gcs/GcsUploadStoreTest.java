package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.gcs.GcsTestSupport.KIB;
import static com.emtdev.tus.store.gcs.GcsTestSupport.append;
import static com.emtdev.tus.store.gcs.GcsTestSupport.chunkNames;
import static com.emtdev.tus.store.gcs.GcsTestSupport.data;
import static com.emtdev.tus.store.gcs.GcsTestSupport.find;
import static com.emtdev.tus.store.gcs.GcsTestSupport.spec;
import static com.emtdev.tus.store.gcs.GcsTestSupport.state;
import static com.emtdev.tus.store.gcs.GcsTestSupport.stateObject;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** GCS-store specifics beyond the TCK: layout, chunking, compose tree, compaction, state placement, limits. */
class GcsUploadStoreTest {

    @Test
    void uploadCompletedInItsFirstCommitIsASingleObjectWithoutChunks() throws Exception {
        GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder(recording.storage).chunkSize(64 * KIB).build();
        byte[] data = data(10 * KIB);
        store.create(spec("one", data.length));
        recording.reset();

        append(store, "one", data, 0, data.length);

        assertThat(recording.count("compose")).isZero();
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/one.info", "one");
        assertThat(GcsTestEnvironment.read(store, "one")).isEqualTo(data);
    }

    @Test
    void commitsBecomeChunkObjectsThatAreComposedAndDeletedOnCompletion() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(4 * KIB).build();
        byte[] data = data(10 * KIB);
        store.create(spec("c", data.length));

        append(store, "c", data, 0, 9 * KIB); // two full chunks + 1 KiB at commit
        assertThat(chunkNames(store, "c")).hasSize(3);
        assertThat(state(store, "c").segments()).extracting(GcsState.Segment::size).containsExactly(4096L, 4096L, 1024L);
        assertThat(state(store, "c").bytes()).isEqualTo(find(store, "c").offset());

        append(store, "c", data, 9 * KIB, data.length);

        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/c.info", "c");
        assertThat(state(store, "c").assembled()).isTrue();
        assertThat(GcsTestEnvironment.read(store, "c")).isEqualTo(data);
    }

    /** 1,100 chunk objects in one commit: a three-level compose tree (1100 -> 35 -> 2 -> 1). */
    @Test
    void composeTreeBeyondThirtyTwoSources() throws Exception {
        GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder(recording.storage).chunkSize(KIB).build();
        byte[] data = data(1100 * KIB);
        store.create(spec("tree", data.length + 1L));
        append(store, "tree", data, 0, data.length);
        assertThat(state(store, "tree").segments()).as("compacted into one chunk").hasSize(1);
        assertThat(chunkNames(store, "tree")).as("intermediates and composed chunks are gone").hasSize(1);
        recording.reset();

        append(store, "tree", new byte[]{7}, 0, 1);

        byte[] expected = Arrays.copyOf(data, data.length + 1);
        expected[data.length] = 7;
        assertThat(GcsTestEnvironment.read(store, "tree")).isEqualTo(expected);
        assertThat(recording.count("compose")).as("two segments: one compose").isEqualTo(1);
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/tree.info", "tree");
    }

    @Test
    void manySmallCommitsAreCompactedSoTheStateStaysSmall() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(KIB).maxSegments(8).build();
        byte[] data = data(70 * 100);
        store.create(spec("many", data.length));

        for (int i = 0; i < 69; i++) {
            append(store, "many", data, i * 100, (i + 1) * 100);
            assertThat(state(store, "many").segments().size()).isLessThanOrEqualTo(8);
            assertThat(chunkNames(store, "many")).hasSameSizeAs(state(store, "many").segments());
        }
        append(store, "many", data, 6900, data.length);

        assertThat(GcsTestEnvironment.read(store, "many")).isEqualTo(data);
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/many.info", "many");
    }

    @Test
    void deferredLengthDeclaredAfterTheDataComposesTheChunks() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(4 * KIB).build();
        byte[] data = data(9 * KIB);
        store.create(spec("deferred", OptionalLong.empty()));
        UploadInfo all = append(store, "deferred", data, 0, data.length);
        assertThat(all.isComplete()).isFalse();

        UploadInfo declared = store.declareLength(all, data.length);

        assertThat(declared.isComplete()).isTrue();
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/deferred.info", "deferred");
        assertThat(GcsTestEnvironment.read(store, "deferred")).isEqualTo(data);
    }

    @Test
    void deferredLengthDeclaredZeroWithoutDataCreatesAnEmptyObject() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        UploadInfo created = store.create(spec("empty", OptionalLong.empty()));

        assertThat(store.declareLength(created, 0).isComplete()).isTrue();
        assertThat(GcsTestEnvironment.read(store, "empty")).isEmpty();
    }

    @Test
    void deferredLengthDeclaredMidwayKeepsTheChunks() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(4 * KIB).build();
        byte[] data = data(9 * KIB);
        store.create(spec("mid", OptionalLong.empty()));
        UploadInfo partway = append(store, "mid", data, 0, 5 * KIB);

        UploadInfo declared = store.declareLength(partway, data.length);
        assertThat(state(store, "mid").segments()).hasSize(2);
        append(store, "mid", data, 5 * KIB, data.length);

        assertThat(declared.length()).hasValue(data.length);
        assertThat(GcsTestEnvironment.read(store, "mid")).isEqualTo(data);
    }

    @Test
    void terminationRemovesEverythingButTheTombstone() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(4 * KIB).build();
        byte[] data = data(9 * KIB);
        store.create(spec("abc", 2L * data.length));
        UploadInfo partway = append(store, "abc", data, 0, data.length);

        store.terminate(partway);

        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/abc.gone");
        assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
        assertThatThrownBy(() -> store.create(spec("abc", 10))).isInstanceOf(IOException.class);
    }

    @Test
    void smallStateLivesInMetadataLargeStateInContent() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        String longValue = java.util.Base64.getEncoder().encodeToString(new byte[6000]);
        store.create(spec("small", 10));
        store.create(new UploadSpec("large", OptionalLong.of(10), UploadMetadata.parse("big " + longValue),
                UploadKind.REGULAR, Instant.EPOCH, Optional.of(Instant.parse("2026-01-01T00:00:00Z"))));

        assertThat(stateObject(store, "small").getSize()).isZero();
        assertThat(stateObject(store, "small").getMetadata()).containsEntry("tus.id", "small");
        assertThat(stateObject(store, "large").getSize()).isPositive();
        assertThat(stateObject(store, "large").getMetadata())
                .containsEntry(GcsUploadStore.STATE_IN_CONTENT, "true")
                .containsEntry("tus.expiresAt", "2026-01-01T00:00:00Z")
                .doesNotContainKey("tus.metadata");

        UploadInfo large = find(store, "large");
        assertThat(large.metadata().string("big")).isPresent();
        append(store, "large", new byte[10], 0, 10);
        assertThat(find(store, "large").isComplete()).isTrue();
        assertThat(store.findExpired(Instant.parse("2027-01-01T00:00:00Z"), 10)).isEmpty(); // complete now
    }

    @Test
    void expirationSweepDecodesInlineStatesFromTheListingAlone() throws Exception {
        GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder(recording.storage).build();
        Instant now = Instant.parse("2026-06-01T00:00:00Z");
        store.updateExpiration(store.create(spec("old", 10)), Optional.of(now.minusSeconds(1)));
        store.updateExpiration(store.create(spec("later", 10)), Optional.of(now.plusSeconds(60)));
        store.create(GcsTestSupport.partial("x.info", 3));            // its markers end in ".info" too
        store.createUnfinishedFinal(GcsTestSupport.finalSpec("y.info", "x.info"));
        append(store, "x.info", new byte[3], 0, 3);                  // chunks folded away by the delimiter
        recording.reset();

        assertThat(store.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recording.calls()).containsExactly("list");
    }

    @Test
    void uploadsLargerThanGcsCanStoreAreRefused() {
        GcsUploadStore store = GcsTestEnvironment.newStore();

        assertThatThrownBy(() -> store.create(spec("huge", GcsUploadStore.MAX_OBJECT_SIZE + 1)))
                .isInstanceOf(IOException.class).hasMessageContaining("maximum object size");
    }

    @Test
    void writesBeyondTheGcsMaximumAreRefused() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        UploadInfo created = store.create(spec("deferred", OptionalLong.empty()));
        GcsTestSupport.writeState(store, created.withOffset(GcsUploadStore.MAX_OBJECT_SIZE - 1), GcsState.EMPTY);
        UploadInfo nearlyFull = find(store, "deferred");

        assertThatThrownBy(() -> store.declareLength(nearlyFull, GcsUploadStore.MAX_OBJECT_SIZE + 1))
                .isInstanceOf(IOException.class).hasMessageContaining("maximum object size");
        try (WriteSession session = store.openWrite(nearlyFull)) {
            assertThatThrownBy(() -> session.write(ByteBuffer.allocate(2)))
                    .isInstanceOf(IOException.class).hasMessageContaining("maximum object size");
        }
        assertThat(find(store, "deferred").offset()).isEqualTo(GcsUploadStore.MAX_OBJECT_SIZE - 1);
    }

    @Test
    void builderValidation() {
        GcsUploadStore.Builder builder = GcsUploadStore.builder(GcsTestEnvironment.storage(), "b");

        assertThatThrownBy(() -> builder.chunkSize(GcsUploadStore.MIN_CHUNK_SIZE - 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.maxSegments(1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.maxSegments(33)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.inlineStateLimit(8193)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.stateReuseWindow(java.time.Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concatenationOfMoreThanThirtyTwoPartialsComposesInATree() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        List<UploadInfo> partials = new java.util.ArrayList<>();
        java.io.ByteArrayOutputStream expected = new java.io.ByteArrayOutputStream();
        String[] ids = new String[40];
        for (int i = 0; i < 40; i++) {
            ids[i] = "p" + i;
            byte[] bytes = i % 7 == 3 ? new byte[0] : new byte[]{(byte) i, (byte) (i + 1)};
            store.create(GcsTestSupport.partial(ids[i], bytes.length));
            partials.add(bytes.length == 0 ? find(store, ids[i]) : append(store, ids[i], bytes, 0, bytes.length));
            expected.writeBytes(bytes);
        }
        UploadSpec fin = GcsTestSupport.finalSpec("f", ids);

        UploadInfo done = store.concatenate(new UploadSpec(fin.id(), OptionalLong.of(expected.size()), fin.metadata(),
                fin.kind(), fin.createdAt(), fin.expiresAt()), partials);

        assertThat(done.isComplete()).isTrue();
        assertThat(GcsTestEnvironment.read(store, "f")).isEqualTo(expected.toByteArray());
        assertThat(chunkNames(store, "f")).as("intermediates deleted").isEmpty();
    }
}
