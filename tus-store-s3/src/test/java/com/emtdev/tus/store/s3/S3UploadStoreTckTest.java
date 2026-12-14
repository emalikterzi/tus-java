package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.tck.TusServerContract;
import com.emtdev.tus.tck.UploadStoreContract;
import org.junit.jupiter.api.Nested;

/** The full TCK against S3. Boundary = the 5 MiB minimum part size, so parts, tails and copies are exercised. */
class S3UploadStoreTckTest {

    @Nested
    class Spi extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return S3TestEnvironment.newStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return S3TestEnvironment.read((S3UploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return S3UploadStore.MIN_PART_SIZE;
        }
    }

    @Nested
    class Protocol extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return S3TestEnvironment.newStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return S3TestEnvironment.read((S3UploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return S3UploadStore.MIN_PART_SIZE;
        }
    }
}
