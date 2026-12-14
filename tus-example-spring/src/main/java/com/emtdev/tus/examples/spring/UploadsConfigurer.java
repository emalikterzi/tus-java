package com.emtdev.tus.examples.spring;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.spring.TusServerConfigurer;
import com.emtdev.tus.store.file.FileUploadStore;
import com.emtdev.tus.store.s3.S3UploadStore;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The application's tus setup. Where uploads go is this application's own decision, read from its
 * own {@code uploads.*} properties: a directory ({@code uploads.store=file}, the default) or an S3
 * bucket ({@code uploads.store=s3}). Finished uploads are reported.
 */
@Component
@org.springframework.context.annotation.Profile("!advanced") // the advanced profile brings its own configurer
public class UploadsConfigurer extends TusServerConfigurer {

    private final Environment environment;
    private final List<String> completed = new CopyOnWriteArrayList<>();

    public UploadsConfigurer(Environment environment) {
        this.environment = environment;
    }

    @Override
    public UploadStore uploadStore() throws IOException {
        String store = environment.getProperty("uploads.store", "file");
        return switch (store) {
            case "file" -> new FileUploadStore(Path.of(environment.getProperty("uploads.directory", "./uploads")));
            case "s3" -> S3UploadStore.builder(s3Client(), environment.getRequiredProperty("uploads.s3.bucket"))
                    .prefix(environment.getProperty("uploads.s3.prefix", ""))
                    .maxUploadSize(environment.getProperty("uploads.s3.max-upload-size", Long.class, 0L))
                    .build();
            default -> throw new IllegalArgumentException("uploads.store must be file or s3, got " + store);
        };
    }

    private S3Client s3Client() {
        S3ClientBuilder client = S3Client.builder()
                .region(Region.of(environment.getProperty("uploads.s3.region", "us-east-1")));
        String endpoint = environment.getProperty("uploads.s3.endpoint");
        if (endpoint != null) { // S3-compatible service: path-style, checksums only when required
            client.endpointOverride(URI.create(endpoint))
                    .forcePathStyle(true)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        }
        String accessKey = environment.getProperty("uploads.s3.access-key");
        if (accessKey != null) {
            client.credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(accessKey, environment.getRequiredProperty("uploads.s3.secret-key"))));
        }
        return client.build();
    }

    @Override
    public void configure(TusServer.Builder builder) {
        builder.addListener(new UploadListener() {
            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) {
                String name = upload.metadata().string("filename").orElse(upload.id());
                completed.add(name);
                System.out.println("Upload finished: " + name + " (" + upload.offset() + " bytes)");
            }
        });
    }

    /** Names of the uploads finished so far. */
    public List<String> completed() {
        return List.copyOf(completed);
    }
}
