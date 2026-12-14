package com.emtdev.tus.store.azure;

import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.tck.TusServerContract;
import com.emtdev.tus.tck.UploadStoreContract;
import org.junit.jupiter.api.Nested;

/**
 * The full TCK against Azure, in both commit modes. Boundary = the block size (64 KiB in tests), so
 * multi-block writes, small last blocks, tail merging and copies are exercised.
 */
class AzureUploadStoreTckTest {

    static AzureUploadStore store(AzureUploadStore.CommitMode mode) {
        return AzureTestEnvironment.newStoreBuilder().commitMode(mode).build();
    }

    @Nested
    class Spi extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return store(AzureUploadStore.CommitMode.EVERY_WRITE);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return AzureTestEnvironment.read((AzureUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return AzureTestEnvironment.TCK_BLOCK_SIZE;
        }
    }

    @Nested
    class Protocol extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return store(AzureUploadStore.CommitMode.EVERY_WRITE);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return AzureTestEnvironment.read((AzureUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return AzureTestEnvironment.TCK_BLOCK_SIZE;
        }
    }

    @Nested
    class SpiCommitOnCompletion extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return store(AzureUploadStore.CommitMode.ON_COMPLETION);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return AzureTestEnvironment.read((AzureUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return AzureTestEnvironment.TCK_BLOCK_SIZE;
        }
    }

    @Nested
    class ProtocolCommitOnCompletion extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return store(AzureUploadStore.CommitMode.ON_COMPLETION);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return AzureTestEnvironment.read((AzureUploadStore) store, id);
        }

        @Override
        protected int boundary() {
            return AzureTestEnvironment.TCK_BLOCK_SIZE;
        }
    }
}
