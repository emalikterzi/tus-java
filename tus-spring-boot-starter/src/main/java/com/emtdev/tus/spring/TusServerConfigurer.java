package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.spi.UploadStore;

/**
 * The application's tus setup: where uploads are stored, and anything else about the server.
 * Exactly one configurer bean is required, unless you declare a {@code TusServer} bean yourself.
 *
 * <pre>{@code
 * @Component
 * class UploadsConfigurer extends TusServerConfigurer {
 *
 *     @Value("${uploads.directory}")
 *     Path directory;
 *
 *     @Override
 *     public UploadStore uploadStore() throws IOException {
 *         return new FileUploadStore(directory);   // or S3UploadStore.builder(s3, bucket)...build()
 *     }
 *
 *     @Override
 *     public void configure(TusServer.Builder builder) {
 *         builder.addListener(new UploadListener() {
 *             public void onCompleted(TusRequestContext context, UploadInfo upload) { ... }
 *         });
 *     }
 * }
 * }</pre>
 *
 * Interceptors, listeners, response customizers, exception mappers, id generators, lockers and URL
 * resolvers can also simply be declared as beans; they are picked up before {@link #configure} runs.
 */
public abstract class TusServerConfigurer {

    /**
     * Where uploads are stored, with the store's own settings: e.g. a {@code FileUploadStore} for a
     * directory or an {@code S3UploadStore} for a bucket. Called once, when the server is built.
     */
    public abstract UploadStore uploadStore() throws Exception;

    /**
     * Adjusts the server after {@code tus.*} properties and customization beans were applied, so it
     * has the last word. Does nothing by default.
     */
    public void configure(TusServer.Builder builder) {
    }
}
