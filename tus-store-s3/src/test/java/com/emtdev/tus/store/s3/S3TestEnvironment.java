package com.emtdev.tus.store.s3;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * S3 for tests. With {@code TUS_S3_ENDPOINT} (and optionally {@code TUS_S3_BUCKET},
 * {@code TUS_S3_REGION}; credentials from the default AWS chain) the tests run against that
 * service, e.g. real S3 or MinIO. Otherwise an S3Mock container is started; without Docker the
 * tests are skipped, not failed.
 */
final class S3TestEnvironment {

    private static final String IMAGE = "adobe/s3mock:5.2.3";

    private static S3Client client;
    private static String bucket;
    private static URI endpoint;
    private static Region region;
    private static AwsCredentialsProvider credentials;

    private S3TestEnvironment() {
    }

    static synchronized S3Client client() {
        if (client != null) {
            return client;
        }
        String configured = System.getenv("TUS_S3_ENDPOINT");
        if (configured != null) {
            bucket = System.getenv().getOrDefault("TUS_S3_BUCKET", "tus-test");
            endpoint = URI.create(configured);
            region = Region.of(System.getenv().getOrDefault("TUS_S3_REGION", "us-east-1"));
            credentials = DefaultCredentialsProvider.builder().build();
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                    "S3 tests need Docker (S3Mock) or TUS_S3_ENDPOINT");
            GenericContainer<?> s3mock = new GenericContainer<>(IMAGE)
                    .withExposedPorts(9090)
                    .waitingFor(Wait.forHttp("/").forPort(9090).forStatusCodeMatching(code -> code < 500));
            s3mock.start(); // stopped by Testcontainers' reaper when the JVM exits
            bucket = "tus-test";
            endpoint = URI.create("http://" + s3mock.getHost() + ":" + s3mock.getMappedPort(9090));
            region = Region.US_EAST_1;
            credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
        }
        client = newClientBuilder().build();
        if (client.listBuckets().buckets().stream().noneMatch(b -> b.name().equals(bucket))) {
            client.createBucket(b -> b.bucket(bucket));
        }
        return client;
    }

    private static S3ClientBuilder newClientBuilder() {
        return S3Client.builder()
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .endpointOverride(endpoint)
                .region(region)
                .credentialsProvider(credentials);
    }

    /** Another client for the same service, with interceptors, e.g. to count requests. */
    static synchronized S3Client clientWith(ExecutionInterceptor... interceptors) {
        client();
        ClientOverrideConfiguration.Builder override = ClientOverrideConfiguration.builder();
        for (ExecutionInterceptor interceptor : interceptors) {
            override.addExecutionInterceptor(interceptor);
        }
        return newClientBuilder().overrideConfiguration(override.build()).build();
    }

    /** Records the operation of every S3 call, e.g. {@code "GetObject"}. */
    static final class RequestRecorder implements ExecutionInterceptor {
        private final List<String> operations = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void beforeExecution(Context.BeforeExecution context, ExecutionAttributes executionAttributes) {
            operations.add(context.request().getClass().getSimpleName().replaceFirst("Request$", ""));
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

    static String bucket() {
        client();
        return bucket;
    }

    /** A store builder under a fresh prefix, so tests never see each other's objects. */
    static S3UploadStore.Builder newStoreBuilder() {
        return S3UploadStore.builder(client(), bucket())
                .prefix("test-" + UUID.randomUUID() + "/")
                .partSize(S3UploadStore.MIN_PART_SIZE);
    }

    static S3UploadStore newStore() {
        return newStoreBuilder().build();
    }

    static byte[] read(S3UploadStore store, String id) {
        return client().getObjectAsBytes(b -> b.bucket(bucket()).key(store.objectKey(id))).asByteArray();
    }
}
