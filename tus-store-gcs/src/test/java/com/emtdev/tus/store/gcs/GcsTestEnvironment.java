package com.emtdev.tus.store.gcs;

import com.google.cloud.NoCredentials;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GCS for tests.
 * <ul>
 *   <li>{@code TUS_GCS_BUCKET}: real GCS with application default credentials (optionally
 *       {@code TUS_GCS_PROJECT}). The bucket must exist; tests write under a fresh prefix each.</li>
 *   <li>{@code TUS_GCS_ENDPOINT}: an emulator already running at that URL (bucket from
 *       {@code TUS_GCS_BUCKET} or {@code tus-test}, created if missing).</li>
 *   <li>otherwise a fake-gcs-server container is started and stopped when the JVM exits; without
 *       Docker the tests are skipped, not failed.</li>
 * </ul>
 */
final class GcsTestEnvironment {

    private static final String IMAGE = "fsouza/fake-gcs-server:1.53.1";

    private static Storage storage;
    private static String bucket;
    private static boolean emulator;

    private GcsTestEnvironment() {
    }

    static synchronized Storage storage() {
        if (storage != null) {
            return storage;
        }
        String endpoint = System.getenv("TUS_GCS_ENDPOINT");
        String configuredBucket = System.getenv("TUS_GCS_BUCKET");
        if (endpoint == null && configuredBucket != null) {
            StorageOptions.Builder options = StorageOptions.newBuilder();
            String project = System.getenv("TUS_GCS_PROJECT");
            if (project != null) {
                options.setProjectId(project);
            }
            storage = options.build().getService();
            bucket = configuredBucket;
            emulator = false;
            return storage;
        }
        if (endpoint == null) {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                    "GCS tests need Docker (fake-gcs-server), TUS_GCS_ENDPOINT or TUS_GCS_BUCKET");
            GenericContainer<?> server = new GenericContainer<>(IMAGE)
                    .withCommand("-scheme", "http", "-port", "4443")
                    .withExposedPorts(4443)
                    .waitingFor(Wait.forHttp("/storage/v1/b").forPort(4443).forStatusCode(200));
            server.start();
            // Ryuk may be disabled (TESTCONTAINERS_RYUK_DISABLED): never leave the container running
            Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "stop-fake-gcs-server"));
            endpoint = "http://" + server.getHost() + ":" + server.getMappedPort(4443);
        }
        storage = StorageOptions.newBuilder()
                .setHost(endpoint)
                .setProjectId("test")
                .setCredentials(NoCredentials.getInstance())
                .build().getService();
        bucket = configuredBucket != null ? configuredBucket : "tus-test";
        emulator = true;
        if (storage.get(bucket) == null) {
            storage.create(BucketInfo.of(bucket));
        }
        return storage;
    }

    static synchronized String bucket() {
        storage();
        return bucket;
    }

    /** Whether the tests run against an emulator (which ignores some compose preconditions). */
    static synchronized boolean emulator() {
        storage();
        return emulator;
    }

    /** A store builder under a fresh prefix, so tests never see each other's objects. */
    static GcsUploadStore.Builder newStoreBuilder() {
        return newStoreBuilder(storage());
    }

    static GcsUploadStore.Builder newStoreBuilder(Storage client) {
        return GcsUploadStore.builder(client, bucket()).prefix("test-" + UUID.randomUUID() + "/");
    }

    static GcsUploadStore newStore() {
        return newStoreBuilder().build();
    }

    static byte[] read(GcsUploadStore store, String id) {
        return storage().readAllBytes(BlobId.of(bucket(), store.objectName(id)));
    }

    static Blob blob(GcsUploadStore store, String name) {
        return storage().get(BlobId.of(bucket(), store.objectName(name)));
    }

    /** Names below the store's prefix, without it, sorted. */
    static List<String> names(GcsUploadStore store) {
        String prefix = store.objectName("");
        List<String> names = new ArrayList<>();
        for (Blob blob : storage().list(bucket(), Storage.BlobListOption.prefix(prefix)).iterateAll()) {
            names.add(blob.getName().substring(prefix.length()));
        }
        Collections.sort(names);
        return names;
    }

    /**
     * A {@link Storage} that records every call ({@code "get"}, {@code "create"}, {@code "compose"},
     * ...) and lets a test fail chosen calls: the interceptor sees the method and arguments and
     * returns an exception to throw, or {@code null} to go ahead. It may also run the call itself on
     * {@link #real} first, to simulate a request that succeeded but whose response was lost.
     */
    static final class Recording {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        volatile BiFunction<Method, Object[], RuntimeException> interceptor = (method, args) -> null;
        final Storage real = GcsTestEnvironment.storage();
        final Storage storage;

        Recording() {
            storage = (Storage) Proxy.newProxyInstance(Storage.class.getClassLoader(), new Class<?>[]{Storage.class},
                    (proxy, method, args) -> {
                        RuntimeException failure = interceptor.apply(method, args == null ? new Object[0] : args);
                        if (failure != null) {
                            throw failure;
                        }
                        calls.add(method.getName());
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        List<String> calls() {
            synchronized (calls) {
                return List.copyOf(calls);
            }
        }

        long count(String method) {
            return calls().stream().filter(method::equals).count();
        }

        void reset() {
            calls.clear();
        }
    }
}
