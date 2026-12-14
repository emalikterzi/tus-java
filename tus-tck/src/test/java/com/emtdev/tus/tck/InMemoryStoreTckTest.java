package com.emtdev.tus.tck;

import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.spi.UploadStore;
import org.junit.jupiter.api.Nested;

/** Validates the TCK itself against the reference in-memory store. */
class InMemoryStoreTckTest {

    static byte[] read(UploadStore store, String id) {
        return ((InMemoryUploadStore) store).content(id).orElseThrow();
    }

    @Nested
    class Spi extends UploadStoreContract {
        @Override
        protected UploadStore createStore() {
            return new InMemoryUploadStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return read(store, id);
        }
    }

    @Nested
    class Protocol extends TusServerContract {
        @Override
        protected UploadStore createStore() {
            return new InMemoryUploadStore();
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) {
            return read(store, id);
        }
    }
}
