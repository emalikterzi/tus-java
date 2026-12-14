package com.emtdev.tus.store.azure;

import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpPipelineCallContext;
import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.http.policy.HttpPipelineSyncPolicy;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobContainerClientBuilder;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.ListBlobsOptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Azure Blob Storage for tests. With {@code TUS_AZURE_CONNECTION_STRING} (and optionally
 * {@code TUS_AZURE_CONTAINER}, default {@code tus-test}) the tests run against that account, e.g.
 * real Azure. Otherwise an Azurite container is started and stopped when the JVM exits; without
 * Docker the tests are skipped, not failed.
 */
final class AzureTestEnvironment {

    static final String IMAGE = "mcr.microsoft.com/azure-storage/azurite:3.38.0";
    /** Azurite's well-known development account. */
    private static final String AZURITE_KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

    private static String connectionString;
    private static String containerName;
    private static BlobContainerClient container;
    private static boolean azurite;

    private AzureTestEnvironment() {
    }

    static synchronized BlobContainerClient container() {
        if (container != null) {
            return container;
        }
        String configured = System.getenv("TUS_AZURE_CONNECTION_STRING");
        if (configured != null && !configured.isBlank()) {
            connectionString = configured;
            containerName = System.getenv().getOrDefault("TUS_AZURE_CONTAINER", "tus-test");
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                    "Azure tests need Docker (Azurite) or TUS_AZURE_CONNECTION_STRING");
            GenericContainer<?> server = new GenericContainer<>(IMAGE)
                    .withCommand("azurite-blob", "--blobHost", "0.0.0.0", "--blobPort", "10000",
                            "--inMemoryPersistence", "--skipApiVersionCheck", "--disableTelemetry", "--silent")
                    .withExposedPorts(10000)
                    .waitingFor(Wait.forListeningPort());
            server.start();
            // Ryuk may be disabled (TESTCONTAINERS_RYUK_DISABLED): never leave the container behind
            Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "azurite-stop"));
            connectionString = "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=" + AZURITE_KEY
                    + ";BlobEndpoint=http://" + server.getHost() + ":" + server.getMappedPort(10000) + "/devstoreaccount1;";
            containerName = "tus-test";
            azurite = true;
        }
        container = newBuilder().buildClient();
        container.createIfNotExists();
        return container;
    }

    /** Whether the tests run against Azurite rather than real Azure. */
    static boolean azurite() {
        container();
        return azurite;
    }

    private static BlobContainerClientBuilder newBuilder() {
        return new BlobContainerClientBuilder().connectionString(connectionString).containerName(containerName);
    }

    /** Another client for the same container, with policies, e.g. to count requests. */
    static synchronized BlobContainerClient containerWith(HttpPipelinePolicy... policies) {
        container();
        BlobContainerClientBuilder builder = newBuilder();
        for (HttpPipelinePolicy policy : policies) {
            builder.addPolicy(policy);
        }
        return builder.buildClient();
    }

    /**
     * Records every request as {@code METHOD [comp] [fromurl] [range]}, e.g. {@code "PUT block"},
     * {@code "PUT blocklist"}, {@code "PUT block fromurl"}, {@code "GET range"}, {@code "PUT"} (whole blob).
     */
    static final class RequestRecorder extends HttpPipelineSyncPolicy {
        private final List<String> operations = Collections.synchronizedList(new ArrayList<>());

        @Override
        protected void beforeSendingRequest(HttpPipelineCallContext context) {
            String query = context.getHttpRequest().getUrl().getQuery();
            String comp = "";
            if (query != null) {
                for (String parameter : query.split("&")) {
                    if (parameter.startsWith("comp=")) {
                        comp = " " + parameter.substring(5);
                    }
                }
            }
            String method = context.getHttpRequest().getHttpMethod().toString().toUpperCase(Locale.ROOT);
            HttpHeaders headers = context.getHttpRequest().getHeaders();
            if (headers.getValue(HttpHeaderName.fromString("x-ms-copy-source")) != null) {
                comp += " fromurl";
            }
            if (headers.getValue(HttpHeaderName.fromString("x-ms-range")) != null || headers.getValue(HttpHeaderName.RANGE) != null) {
                comp += " range";
            }
            operations.add(method + comp);
        }

        List<String> operations() {
            synchronized (operations) {
                return List.copyOf(operations);
            }
        }

        long count(String operation) {
            return operations().stream().filter(operation::equals).count();
        }

        void reset() {
            operations.clear();
        }
    }

    /** A store builder under a fresh prefix, so tests never see each other's blobs. */
    static AzureUploadStore.Builder newStoreBuilder() {
        return AzureUploadStore.builder(container()).prefix(newPrefix()).blockSize(TCK_BLOCK_SIZE);
    }

    static String newPrefix() {
        return "test-" + UUID.randomUUID() + "/";
    }

    /** Block size in tests: small, so uploads span many blocks quickly. */
    static final int TCK_BLOCK_SIZE = 64 * 1024;

    static AzureUploadStore newStore() {
        return newStoreBuilder().build();
    }

    static byte[] read(AzureUploadStore store, String id) {
        return container().getBlobClient(store.dataBlobName(id)).downloadContent().toBytes();
    }

    /** Names under the store's prefix, without it, sorted. */
    static List<String> names(AzureUploadStore store) {
        String prefix = store.dataBlobName("");
        List<String> names = new ArrayList<>();
        for (BlobItem item : container().listBlobs(new ListBlobsOptions().setPrefix(prefix), null)) {
            names.add(item.getName().substring(prefix.length()));
        }
        Collections.sort(names);
        return names;
    }
}
