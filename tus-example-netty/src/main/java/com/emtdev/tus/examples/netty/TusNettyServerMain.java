package com.emtdev.tus.examples.netty;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.customize.SizeLimitPolicy;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.store.file.FileUploadStore;
import com.emtdev.tus.store.s3.S3UploadStore;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Runs a tus server on disk or on S3.
 *
 * <pre>
 * java ... TusNettyServerMain --port=1080 --dir=uploads --base-path=/files --max-size=10737418240 --expire-after=PT24H
 * java ... TusNettyServerMain --store=s3 --s3-bucket=uploads [--s3-endpoint=http://localhost:9090 --s3-region=us-east-1
 *          --s3-prefix=tus/ --s3-access-key=... --s3-secret-key=... --s3-max-upload-size=...]
 * </pre>
 *
 * Every option can also come from the environment as {@code TUS_<NAME>}, e.g. {@code TUS_S3_BUCKET}.
 * Without explicit keys the S3 client uses the default AWS credential chain.
 */
public final class TusNettyServerMain {

    private TusNettyServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Running running = start(args, System.getenv());
        Runtime.getRuntime().addShutdownHook(new Thread(running::close, "tus-shutdown"));
        System.out.println("tus server on port " + running.server().port());
        running.server().awaitClose();
    }

    /** A started server and its expiration sweep. */
    public record Running(TusNettyServer server, ScheduledExecutorService sweeper) implements AutoCloseable {
        @Override
        public void close() {
            if (sweeper != null) {
                sweeper.shutdownNow();
            }
            server.close();
        }
    }

    public static Running start(String[] args, Map<String, String> environment) throws IOException, InterruptedException {
        Map<String, String> options = options(args, environment);
        int port = Integer.parseInt(options.getOrDefault("port", "1080"));
        String basePath = options.getOrDefault("base-path", "/files");

        TusServer.Builder tus = TusServer.builder(store(options))
                .urlResolver(new PathUploadUrlResolver(basePath));
        if (options.containsKey("max-size")) {
            tus.sizeLimit(SizeLimitPolicy.fixed(Long.parseLong(options.get("max-size"))));
        }
        Duration expireAfter = options.containsKey("expire-after") ? Duration.parse(options.get("expire-after")) : null;
        if (expireAfter != null) {
            tus.expirationPolicy(ExpirationPolicy.afterLastActivity(expireAfter));
        }
        TusServer server = tus.build();

        ScheduledExecutorService sweeper = null;
        if (expireAfter != null) {
            sweeper = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("tus-expiration").factory());
            sweeper.scheduleWithFixedDelay(() -> {
                try {
                    server.expireUploads(1000);
                } catch (IOException e) {
                    System.getLogger(TusNettyServerMain.class.getName())
                            .log(System.Logger.Level.WARNING, "Expiration sweep failed", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 1, 1, TimeUnit.MINUTES);
        }
        return new Running(TusNettyServer.builder(server).port(port).start(), sweeper);
    }

    static UploadStore store(Map<String, String> options) throws IOException {
        String store = options.getOrDefault("store", "file");
        return switch (store) {
            case "file" -> new FileUploadStore(Path.of(options.getOrDefault("dir", "uploads")));
            case "s3" -> {
                String bucket = options.get("s3-bucket");
                if (bucket == null) {
                    throw new IllegalArgumentException("--store=s3 needs --s3-bucket");
                }
                S3UploadStore.Builder s3 = S3UploadStore.builder(s3Client(options), bucket)
                        .prefix(options.getOrDefault("s3-prefix", ""));
                if (options.containsKey("s3-max-upload-size")) {
                    s3.maxUploadSize(Long.parseLong(options.get("s3-max-upload-size")));
                } else if (options.containsKey("max-size")) {
                    s3.maxUploadSize(Long.parseLong(options.get("max-size")));
                }
                yield s3.build();
            }
            default -> throw new IllegalArgumentException("--store must be file or s3, got " + store);
        };
    }

    private static S3Client s3Client(Map<String, String> options) {
        S3ClientBuilder client = S3Client.builder()
                .region(Region.of(options.getOrDefault("s3-region", "us-east-1")));
        if (options.containsKey("s3-endpoint")) { // S3-compatible service: path-style, checksums only when required
            client.endpointOverride(URI.create(options.get("s3-endpoint")))
                    .forcePathStyle(true)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        }
        if (options.containsKey("s3-access-key")) {
            client.credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(options.get("s3-access-key"), options.get("s3-secret-key"))));
        }
        return client.build();
    }

    /** {@code --name=value} arguments win over {@code TUS_NAME} environment variables. */
    static Map<String, String> options(String[] args, Map<String, String> environment) {
        Map<String, String> options = new HashMap<>();
        environment.forEach((key, value) -> {
            if (key.startsWith("TUS_")) {
                options.put(key.substring(4).toLowerCase().replace('_', '-'), value);
            }
        });
        for (String arg : args) {
            if (!arg.startsWith("--") || !arg.contains("=")) {
                throw new IllegalArgumentException("Expected --name=value, got " + arg);
            }
            options.put(arg.substring(2, arg.indexOf('=')), arg.substring(arg.indexOf('=') + 1));
        }
        return options;
    }
}
