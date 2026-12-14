package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.spi.UploadInfoCodec;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;

/** Helpers shared by the focused GCS tests. */
final class GcsTestSupport {

    static final int KIB = 1024;

    private GcsTestSupport() {
    }

    static UploadSpec spec(String id, OptionalLong length) {
        return new UploadSpec(id, length, UploadMetadata.parse("filetype dGV4dC9wbGFpbg=="), UploadKind.REGULAR,
                Instant.EPOCH, Optional.empty());
    }

    static UploadSpec spec(String id, long length) {
        return spec(id, OptionalLong.of(length));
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

    static byte[] data(int size) {
        byte[] bytes = new byte[size];
        new Random(42).nextBytes(bytes);
        return bytes;
    }

    static UploadInfo find(GcsUploadStore store, String id) throws Exception {
        return ((UploadLookup.Found) store.find(id)).upload();
    }

    /** One session writing {@code data[from, to)}, committed; returns the fresh state. */
    static UploadInfo append(GcsUploadStore store, String id, byte[] data, int from, int to) throws Exception {
        try (WriteSession session = store.openWrite(find(store, id))) {
            session.write(ByteBuffer.wrap(data, from, to - from));
            session.commit();
        }
        return find(store, id);
    }

    static Blob stateObject(GcsUploadStore store, String id) {
        return GcsTestEnvironment.blob(store, ".tus/" + id + ".info");
    }

    static GcsState state(GcsUploadStore store, String id) throws Exception {
        return GcsState.fromExtra(decodedState(store, id).extra());
    }

    static UploadInfoCodec.Decoded decodedState(GcsUploadStore store, String id) throws Exception {
        Blob blob = stateObject(store, id);
        if (blob.getMetadata() != null && blob.getMetadata().containsKey(GcsUploadStore.STATE_IN_CONTENT)) {
            return UploadInfoCodec.decode(GcsTestEnvironment.storage().readAllBytes(blob.getBlobId()));
        }
        java.util.Properties properties = new java.util.Properties();
        properties.putAll(blob.getMetadata());
        java.io.StringWriter writer = new java.io.StringWriter();
        properties.store(writer, null);
        return UploadInfoCodec.decode(writer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Puts an object below the store's prefix behind the store's back. */
    static Blob putRaw(GcsUploadStore store, String name, byte[] bytes) {
        return GcsTestEnvironment.storage().create(
                BlobInfo.newBuilder(BlobId.of(GcsTestEnvironment.bucket(), store.objectName(name))).build(), bytes);
    }

    /** Writes a state object behind the store's back (inline form), e.g. as another instance would. */
    static Blob writeState(GcsUploadStore store, UploadInfo info, GcsState state) throws Exception {
        byte[] bytes = UploadInfoCodec.encode(info, state.toExtra());
        java.util.Properties properties = new java.util.Properties();
        properties.load(new java.io.StringReader(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
        java.util.Map<String, String> metadata = new java.util.TreeMap<>();
        for (String key : properties.stringPropertyNames()) {
            metadata.put(key, properties.getProperty(key));
        }
        return GcsTestEnvironment.storage().create(BlobInfo.newBuilder(BlobId.of(GcsTestEnvironment.bucket(),
                store.objectName(".tus/" + info.id() + ".info"))).setMetadata(metadata).build(), new byte[0]);
    }

    /** Names of chunk objects of an upload. */
    static List<String> chunkNames(GcsUploadStore store, String id) {
        return GcsTestEnvironment.names(store).stream().filter(n -> n.startsWith(".tus/chunks/" + id + "/")).toList();
    }
}
