package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.tck.TusServerContract;
import com.emtdev.tus.tck.UploadStoreContract;
import org.junit.jupiter.api.Nested;

/**
 * The full TCK against GCS. Boundary = the chunk size (16 KiB here), so buffered chunks, several
 * chunk objects per commit and composes are exercised; a second pair runs with the state forced
 * into the object content and frequent compaction.
 */
class GcsUploadStoreTckTest {

    static final int CHUNK = 16 * 1024;

    static GcsUploadStore store() {
        return GcsTestEnvironment.newStoreBuilder().chunkSize(CHUNK).build();
    }

    static GcsUploadStore contentStateStore() {
        return GcsTestEnvironment.newStoreBuilder().chunkSize(CHUNK).maxSegments(2).inlineStateLimit(0).build();
    }

    @Nested
    class Spi extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return store();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return GcsTestEnvironment.read((GcsUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return CHUNK;
        }
    }

    @Nested
    class Protocol extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return store();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return GcsTestEnvironment.read((GcsUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return CHUNK;
        }
    }

    @Nested
    class SpiWithStateInContentAndCompaction extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return contentStateStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return GcsTestEnvironment.read((GcsUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return CHUNK;
        }
    }

    @Nested
    class ProtocolWithStateInContentAndCompaction extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return contentStateStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return GcsTestEnvironment.read((GcsUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return CHUNK;
        }
    }
}
