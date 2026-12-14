package com.emtdev.tus.tck;

import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * SPI contract of {@link UploadStore} and its capabilities. Extend it in a store's tests.
 * Tests for a capability are skipped when the store does not implement it.
 * <p>
 * Data sizes scale with {@link #boundary()}: choose a size that crosses the store's internal unit
 * (S3: the part size), so buffering, tails and part numbering are exercised.
 */
public abstract class UploadStoreContract {

    protected UploadStore store;

    /** A fresh, empty store; called before every test. */
    protected abstract UploadStore createStore() throws Exception;

    /** Bytes of a complete upload, as an application would read them. */
    protected abstract byte[] readCompleted(UploadStore store, String id) throws Exception;

    /** Size of the store's internal unit; defaults to 4 KiB. */
    protected int boundary() {
        return 4096;
    }

    @BeforeEach
    void createStoreUnderTest() throws Exception {
        store = createStore();
    }

    // ------------------------------------------------------------ helpers

    protected static byte[] data(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    protected static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    protected static UploadSpec spec(String id, OptionalLong length, UploadKind kind) {
        return new UploadSpec(id, length, UploadMetadata.parse("filename dGVzdC5iaW4="), kind,
                Instant.now().truncatedTo(ChronoUnit.MILLIS), Optional.empty());
    }

    protected static UploadSpec spec(String id, long length) {
        return spec(id, OptionalLong.of(length), UploadKind.REGULAR);
    }

    protected UploadInfo found(String id) throws IOException {
        UploadLookup lookup = store.find(id);
        assertThat(lookup).isInstanceOf(UploadLookup.Found.class);
        return ((UploadLookup.Found) lookup).upload();
    }

    /** One session: writes the pieces, commits, checks the reported offset against find(). */
    protected UploadInfo append(UploadInfo upload, byte[]... pieces) throws IOException {
        long written = 0;
        long committed;
        try (WriteSession session = store.openWrite(upload)) {
            for (byte[] piece : pieces) {
                session.write(ByteBuffer.wrap(piece));
                written += piece.length;
            }
            committed = session.commit();
        }
        assertThat(committed).isEqualTo(upload.offset() + written);
        UploadInfo after = found(upload.id());
        assertThat(after.offset()).as("find() agrees with commit()").isEqualTo(committed);
        return after;
    }

    /** Appends {@code data} in commits of {@code commitSize}, each commit in writes of {@code writeSize}. */
    protected UploadInfo appendInCommits(UploadInfo upload, byte[] data, int commitSize, int writeSize) throws IOException {
        UploadInfo current = upload;
        for (int start = 0; start < data.length; start += commitSize) {
            byte[] commit = Arrays.copyOfRange(data, start, Math.min(data.length, start + commitSize));
            current = append(current, split(commit, writeSize));
        }
        return current;
    }

    protected static byte[][] split(byte[] data, int size) {
        int count = Math.max(1, (data.length + size - 1) / size);
        byte[][] pieces = new byte[count][];
        for (int i = 0; i < count; i++) {
            pieces[i] = Arrays.copyOfRange(data, i * size, Math.min(data.length, (i + 1) * size));
        }
        return pieces;
    }

    // ------------------------------------------------------------ core SPI

    @Test
    void createReturnsAnEmptyUploadAndFindSeesIt() throws IOException {
        String id = newId();
        UploadSpec spec = spec(id, 10);

        UploadInfo created = store.create(spec);

        assertThat(created.offset()).isZero();
        assertThat(found(id)).isEqualTo(created);
        assertThat(created.length()).hasValue(10);
        assertThat(created.metadata().string("filename")).contains("test.bin");
        assertThat(created.createdAt()).isEqualTo(spec.createdAt());
    }

    @Test
    void createFailsForAnExistingId() throws IOException {
        String id = newId();
        store.create(spec(id, 10));

        assertThatThrownBy(() -> store.create(spec(id, 10))).isInstanceOf(IOException.class);
    }

    @Test
    void unknownIdIsMissing() throws IOException {
        assertThat(store.find(newId())).isInstanceOf(UploadLookup.Missing.class);
    }

    @Test
    void singleSessionUploadAcrossBoundaries() throws Exception {
        byte[] data = data(2 * boundary() + 123, 1);
        UploadInfo upload = store.create(spec(newId(), data.length));

        UploadInfo done = append(upload, split(data, boundary() / 3 + 1));

        assertThat(done.isComplete()).isTrue();
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    @Test
    void manySmallCommitsAcrossBoundaries() throws Exception {
        byte[] data = data(2 * boundary() + boundary() / 3, 2);
        UploadInfo upload = store.create(spec(newId(), data.length));

        UploadInfo done = appendInCommits(upload, data, boundary() / 5 + 7, 1000);

        assertThat(done.isComplete()).isTrue();
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    @Test
    void abortedSessionLeavesTheOffsetAndLaterWritesStillLineUp() throws Exception {
        byte[] data = data(2 * boundary() + 10, 3);
        UploadInfo upload = store.create(spec(newId(), data.length));
        UploadInfo first = append(upload, Arrays.copyOfRange(data, 0, boundary() / 2));

        try (WriteSession session = store.openWrite(first)) {
            session.write(ByteBuffer.wrap(data(boundary() + 99, 99))); // crosses a boundary, then discarded
            session.abort();
        }
        assertThat(found(upload.id()).offset()).isEqualTo(first.offset());

        UploadInfo done = append(found(upload.id()), Arrays.copyOfRange(data, boundary() / 2, data.length));
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
        assertThat(done.isComplete()).isTrue();
    }

    @Test
    void closingWithoutCommitAborts() throws Exception {
        byte[] data = data(boundary() + 1, 4);
        UploadInfo upload = store.create(spec(newId(), data.length));

        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap(data(boundary(), 5)));
        }

        assertThat(found(upload.id()).offset()).isZero();
        append(found(upload.id()), data);
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    @Test
    void emptyCommitKeepsTheOffset() throws IOException {
        UploadInfo upload = store.create(spec(newId(), 10));
        UploadInfo after = append(upload, data(4, 6));

        assertThat(append(after).offset()).isEqualTo(4);
    }

    @Test
    void storeDoesNotKeepTheCallersBuffer() throws Exception {
        byte[] data = data(boundary() / 2, 7);
        UploadInfo upload = store.create(spec(newId(), data.length));
        byte[] reused = data.clone();

        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap(reused));
            Arrays.fill(reused, (byte) 0); // the network layer reuses the buffer right away
            session.commit();
        }

        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    @Test
    void zeroLengthUploadIsCompleteOnCreation() throws Exception {
        UploadInfo upload = store.create(spec(newId(), 0));

        assertThat(upload.isComplete()).isTrue();
        assertThat(readCompleted(store, upload.id())).isEmpty();
    }

    @Test
    void stateSurvivesAFreshLookup() throws Exception {
        String id = newId();
        UploadSpec spec = new UploadSpec(id, OptionalLong.of(5), UploadMetadata.parse("a YQ==,flag"), UploadKind.PARTIAL,
                Instant.parse("2026-01-01T00:00:00Z"), Optional.of(Instant.parse("2026-01-02T00:00:00Z")));
        store.create(spec);

        UploadInfo info = found(id);

        assertThat(info.metadata().headerValue()).isEqualTo("a YQ==,flag");
        assertThat(info.kind()).isEqualTo(UploadKind.PARTIAL);
        assertThat(info.expiresAt()).isEqualTo(spec.expiresAt());
        assertThat(info.createdAt()).isEqualTo(spec.createdAt());
    }

    // ------------------------------------------------------------ creation-defer-length

    @Test
    void deferredLengthCanBeDeclaredMidway() throws Exception {
        assumeThat(store).isInstanceOf(DeferredLengthSupport.class);
        byte[] data = data(boundary() + boundary() / 2, 8);
        UploadInfo upload = store.create(spec(newId(), OptionalLong.empty(), UploadKind.REGULAR));
        UploadInfo partway = append(upload, Arrays.copyOfRange(data, 0, boundary() + 5));

        UploadInfo declared = ((DeferredLengthSupport) store).declareLength(partway, data.length);
        assertThat(declared.length()).hasValue(data.length);
        assertThat(found(upload.id()).length()).hasValue(data.length);

        append(declared, Arrays.copyOfRange(data, boundary() + 5, data.length));
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    @Test
    void declaringTheLengthAtTheCurrentOffsetCompletesTheUpload() throws Exception {
        assumeThat(store).isInstanceOf(DeferredLengthSupport.class);
        byte[] data = data(boundary() + 17, 9);
        UploadInfo upload = store.create(spec(newId(), OptionalLong.empty(), UploadKind.REGULAR));
        UploadInfo all = append(upload, data);

        UploadInfo declared = ((DeferredLengthSupport) store).declareLength(all, data.length);

        assertThat(declared.isComplete()).isTrue();
        assertThat(readCompleted(store, upload.id())).isEqualTo(data);
    }

    // ------------------------------------------------------------ termination

    @Test
    void terminatedUploadIsGoneOrMissing() throws IOException {
        assumeThat(store).isInstanceOf(TerminationSupport.class);
        UploadInfo upload = append(store.create(spec(newId(), 2L * boundary())), data(boundary() + 3, 10));

        ((TerminationSupport) store).terminate(upload);

        assertThat(store.find(upload.id())).isInstanceOfAny(UploadLookup.Gone.class, UploadLookup.Missing.class);
    }

    @Test
    void completedUploadCanBeTerminated() throws IOException {
        assumeThat(store).isInstanceOf(TerminationSupport.class);
        UploadInfo upload = append(store.create(spec(newId(), 5)), data(5, 11));

        ((TerminationSupport) store).terminate(upload);

        assertThat(store.find(upload.id())).isInstanceOfAny(UploadLookup.Gone.class, UploadLookup.Missing.class);
    }

    // ------------------------------------------------------------ concatenation

    @Test
    void concatenationJoinsPartialsInOrderAndKeepsThem() throws Exception {
        assumeThat(store).isInstanceOf(ConcatenationSupport.class);
        byte[] a = data(boundary() + 1, 12);
        byte[] b = data(17, 13);
        byte[] c = data(boundary(), 14);
        UploadInfo pa = partial(a);
        UploadInfo pb = partial(b);
        UploadInfo pc = partial(c);
        String id = newId();

        UploadInfo fin = ((ConcatenationSupport) store).concatenate(
                spec(id, OptionalLong.of(a.length + b.length + c.length + a.length),
                        new UploadKind.Final(List.of(pa.id(), pb.id(), pc.id(), pa.id()), "final;x")),
                List.of(pa, pb, pc, pa));

        assertThat(fin.isComplete()).isTrue();
        assertThat(found(id).kind()).isInstanceOf(UploadKind.Final.class);
        assertThat(readCompleted(store, id)).isEqualTo(concat(a, b, c, a));
        assertThat(readCompleted(store, pa.id())).as("partials are not consumed").isEqualTo(a);
    }

    @Test
    void concatenationOfLargePartials() throws Exception {
        assumeThat(store).isInstanceOf(ConcatenationSupport.class);
        byte[] a = data(boundary() + 100, 15);
        byte[] b = data(boundary() + 200, 16);
        UploadInfo pa = partial(a);
        UploadInfo pb = partial(b);
        String id = newId();

        ((ConcatenationSupport) store).concatenate(
                spec(id, OptionalLong.of(a.length + b.length), new UploadKind.Final(List.of(pa.id(), pb.id()), "final;x")),
                List.of(pa, pb));

        assertThat(readCompleted(store, id)).isEqualTo(concat(a, b));
    }

    @Test
    void unfinishedFinalIsIndexedAndAssembledLater() throws Exception {
        assumeThat(store instanceof ConcatenationSupport c && c.supportsUnfinishedPartials())
                .as("concatenation-unfinished").isTrue();
        ConcatenationSupport concatenation = (ConcatenationSupport) store;
        byte[] a = data(boundary() + 3, 18);
        byte[] b = data(boundary() / 2, 19);
        UploadInfo pa = partial(a);
        UploadInfo pb = store.create(spec(newId(), OptionalLong.of(b.length), UploadKind.PARTIAL));
        String id = newId();

        UploadInfo unfinished = concatenation.createUnfinishedFinal(spec(id, OptionalLong.of(a.length + b.length),
                new UploadKind.Final(List.of(pa.id(), pb.id(), pa.id()), "final;x")));

        assertThat(unfinished.isComplete()).isFalse();
        assertThat(unfinished.offset()).isZero();
        assertThat(found(id).kind()).isInstanceOf(UploadKind.Final.class);
        assertThat(concatenation.unfinishedFinalsOf(pb.id())).extracting(UploadInfo::id).containsExactly(id);
        assertThat(concatenation.unfinishedFinalsOf(pa.id())).extracting(UploadInfo::id).containsExactly(id);

        UploadInfo completeB = append(pb, b);
        UploadInfo assembled = concatenation.assembleFinal(found(id), List.of(pa, completeB, pa));

        assertThat(assembled.isComplete()).isTrue();
        assertThat(assembled.length()).hasValue(2L * a.length + b.length);
        assertThat(readCompleted(store, id)).isEqualTo(concat(a, b, a));
        assertThat(concatenation.unfinishedFinalsOf(pb.id())).isEmpty();
    }

    protected UploadInfo partial(byte[] data) throws IOException {
        UploadInfo upload = store.create(spec(newId(), OptionalLong.of(data.length), UploadKind.PARTIAL));
        return data.length == 0 ? upload : append(upload, data);
    }

    protected static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------ expiration

    @Test
    void expirationIsPersistedAndOnlyIncompleteExpiredUploadsAreFound() throws IOException {
        assumeThat(store).isInstanceOf(ExpirationSupport.class);
        ExpirationSupport expiring = (ExpirationSupport) store;
        Instant now = Instant.parse("2026-06-01T12:00:00Z");
        UploadInfo expired = expiring.updateExpiration(store.create(spec(newId(), 10)), Optional.of(now.minusSeconds(1)));
        UploadInfo future = expiring.updateExpiration(store.create(spec(newId(), 10)), Optional.of(now.plusSeconds(60)));
        UploadInfo complete = append(store.create(spec(newId(), 3)), data(3, 17));
        expiring.updateExpiration(complete, Optional.of(now.minusSeconds(1)));
        store.create(spec(newId(), 10)); // no expiry

        assertThat(found(expired.id()).expiresAt()).hasValue(now.minusSeconds(1));
        List<String> ids = expiring.findExpired(now, 100).stream().map(UploadInfo::id).toList();
        assertThat(ids).contains(expired.id()).doesNotContain(future.id(), complete.id());

        expiring.expire(found(expired.id()));
        assertThat(store.find(expired.id())).isInstanceOfAny(UploadLookup.Gone.class, UploadLookup.Missing.class);
    }

    @Test
    void findExpiredRespectsTheLimit() throws IOException {
        assumeThat(store).isInstanceOf(ExpirationSupport.class);
        ExpirationSupport expiring = (ExpirationSupport) store;
        Instant now = Instant.parse("2026-06-01T12:00:00Z");
        for (int i = 0; i < 3; i++) {
            expiring.updateExpiration(store.create(spec(newId(), 10)), Optional.of(now.minusSeconds(10)));
        }

        assertThat(expiring.findExpired(now, 2)).hasSize(2);
    }
}
