package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.TusExtension;
import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ChecksumAlgorithm;
import com.emtdev.tus.core.customize.MethodOverridePolicy;
import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Every customization of the advanced examples, created once. The Netty example passes all of them
 * to the builder ({@link #applyAll}); the Spring example declares the pluggable ones as beans and
 * applies only the builder settings ({@link #applySettings}) in its configurer.
 */
public final class AdvancedSetup {

    /** Demo API keys. */
    public static final Map<String, User> USERS = Map.of(
            "alice-key", new User("alice", 64L << 20, 256L << 20),
            "bob-key", new User("bob", 1L << 20, 1536));

    public final Metrics metrics = new Metrics();
    public final OwnershipListener ownership = new OwnershipListener(Set.of("application/x-msdownload"));
    public final QuotaListener quota = new QuotaListener();
    public final DiskSpaceGuard diskSpace;
    public final ApiKeyInterceptor authentication = new ApiKeyInterceptor(USERS);
    public final SignedUrlResolver urls;
    public final UserScopedIdGenerator ids = new UserScopedIdGenerator();
    public final TimedUploadLocker locker = new TimedUploadLocker(new InMemoryUploadLocker(), metrics);
    public final SecurityHeaders securityHeaders = new SecurityHeaders();
    public final StorageFullMapper storageFull = new StorageFullMapper();
    public final ExecutorService assembly = Executors.newVirtualThreadPerTaskExecutor();
    private final Duration progressInterval;

    /**
     * @param basePath         tus base path, e.g. {@code /files}
     * @param uploadDirectory  watched by {@link DiskSpaceGuard}
     * @param urlSecret        signs upload URLs; keep it stable across restarts and instances
     * @param progressInterval how often {@link QuotaListener} checks running uploads
     */
    public AdvancedSetup(String basePath, Path uploadDirectory, String urlSecret, Duration progressInterval) {
        this.urls = new SignedUrlResolver(new PathUploadUrlResolver(basePath), urlSecret.getBytes(StandardCharsets.UTF_8));
        this.diskSpace = new DiskSpaceGuard(uploadDirectory, 64L << 20);
        this.progressInterval = progressInterval;
    }

    /** Netty, or any code building the server itself: everything. */
    public TusServer.Builder applyAll(TusServer.Builder builder) {
        return applySettings(builder
                .urlResolver(urls)
                .idGenerator(ids)
                .locker(locker)
                .addInterceptor(authentication)
                .addListener(diskSpace)
                .addListener(ownership)
                .addListener(quota)
                .addResponseCustomizer(securityHeaders)
                .addExceptionMapper(storageFull)
                .addObserver(metrics));
    }

    /** Settings that exist only on the builder (Spring: from the configurer). */
    public TusServer.Builder applySettings(TusServer.Builder builder) {
        return builder
                .sizeLimit(new PerUserSizeLimit(USERS.values().stream().mapToLong(User::maxUpload).max().orElseThrow()))
                .expirationPolicy(new KindBasedExpiration(Duration.ofHours(1), Duration.ofHours(24)))
                .checksumAlgorithm(ChecksumAlgorithm.jca("sha384", "SHA-384"))
                .removeChecksumAlgorithm("md5")
                .trailerChecksumAlgorithms("sha256", "crc32")
                .methodOverride(onlyPostToPatch())
                .downloads(new AttachmentOnlyDownloads())
                .clock(Clock.systemUTC())
                .assemblyExecutor(assembly)
                .progressInterval(progressInterval)
                .requestIdHeader("X-Correlation-ID")
                .lockTimeout(Duration.ofSeconds(10))
                .lockOnHead(false)
                .maxMetadataLength(2048)
                .disable(TusExtension.CREATION_DEFER_LENGTH);
    }

    /** {@code MethodOverridePolicy}: a POST may become PATCH, never DELETE. */
    public static MethodOverridePolicy onlyPostToPatch() {
        return (method, requested) -> method.equals("POST") && requested.equalsIgnoreCase("PATCH")
                ? Optional.of("PATCH") : Optional.empty();
    }
}
