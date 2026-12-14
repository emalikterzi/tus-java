package com.emtdev.tus.store.file;

import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.tck.TusServerContract;
import com.emtdev.tus.tck.UploadStoreContract;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class FileUploadStoreTckTest {

    @TempDir
    Path directory;

    static byte[] read(UploadStore store, String id) throws IOException {
        return Files.readAllBytes(((FileUploadStore) store).dataPath(id));
    }

    @Nested
    class Spi extends UploadStoreContract {
        @Override
        protected UploadStore createStore() throws IOException {
            return new FileUploadStore(directory);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) throws IOException {
            return read(store, id);
        }
    }

    @Nested
    class Protocol extends TusServerContract {
        @Override
        protected UploadStore createStore() throws IOException {
            return new FileUploadStore(directory);
        }

        @Override
        protected byte[] readCompleted(UploadStore store, String id) throws IOException {
            return read(store, id);
        }
    }
}
