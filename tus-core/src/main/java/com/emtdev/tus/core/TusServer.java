package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.ChecksumAlgorithm;
import com.emtdev.tus.core.customize.ExceptionMapper;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.customize.SizeLimitPolicy;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.UploadIdGenerator;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.customize.UploadUrlResolver;
import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;
import com.emtdev.tus.core.defaults.RandomUploadIdGenerator;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadLocker;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.upload.UploadInfo;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Framework-agnostic tus 1.0.0 server. Thread-safe; one instance serves all requests.
 * <p>
 * {@link #handle} blocks while it streams the request body into the store. Adapters call it on a
 * virtual thread, never on an event loop.
 *
 * <pre>{@code
 * TusServer server = TusServer.builder(store)
 *         .urlResolver(new PathUploadUrlResolver("/uploads"))
 *         .sizeLimit(SizeLimitPolicy.fixed(10L << 30))
 *         .addInterceptor(myAuth)
 *         .build();
 * }</pre>
 */
public final class TusServer {

    /** Protocol version spoken and advertised. */
    public static final String PROTOCOL_VERSION = "1.0.0";

    private final ServerConfig config;
    private final ProtocolHandler handler;

    private TusServer(ServerConfig config) {
        this.config = config;
        this.handler = new ProtocolHandler(config);
    }

    public static Builder builder(UploadStore store) {
        return new Builder(store);
    }

    /** Handles one request. Never throws: failures become responses. */
    public TusResponse handle(TusRequest request) {
        return handler.handle(request);
    }

    /**
     * For adapters: a response for a request the adapter refuses before the protocol starts
     * (malformed HTTP, shutdown). It gets the protocol headers and passes the response customizers,
     * like every other response.
     */
    public TusResponse errorResponse(TusRequest request, int status, String message) {
        return handler.errorResponse(request, status, message);
    }

    /**
     * Graceful shutdown: new requests get {@code 503 Server is shutting down} (clients retry), and
     * requests writing an upload are asked to stop; they keep what they stored and answer 503 too.
     * Then waits for in-flight requests. Call it before stopping the HTTP server.
     *
     * @return whether every request finished within {@code timeout}
     */
    public boolean shutdown(Duration timeout) throws InterruptedException {
        return handler.shutdown(timeout);
    }

    public boolean isShuttingDown() {
        return handler.isShuttingDown();
    }

    /** Extensions this server offers, in {@code Tus-Extension} order. */
    public Set<TusExtension> extensions() {
        return config.extensions();
    }

    public UploadStore store() {
        return config.store();
    }

    /** How upload URLs are laid out; adapters use it to know which requests are theirs. */
    public UploadUrlResolver urlResolver() {
        return config.urlResolver();
    }

    /**
     * Removes up to {@code limit} expired, incomplete uploads (expiration extension). The core owns
     * no threads: call this periodically (Spring {@code @Scheduled}, a scheduled executor).
     * Uploads currently locked are skipped; their writer is asked to stop and the next run takes them.
     *
     * @return number of uploads removed; 0 if expiration is not offered
     */
    @SuppressWarnings("try")
    public int expireUploads(int limit) throws IOException, InterruptedException {
        if (!config.offers(TusExtension.EXPIRATION)) {
            return 0;
        }
        ExpirationSupport store = (ExpirationSupport) config.store();
        Instant now = config.clock().instant();
        int expired = 0;
        for (UploadInfo candidate : store.findExpired(now, limit)) {
            // never interrupt a running upload: skip it, the next sweep comes back
            Optional<UploadLock> lock = config.locker().acquire(candidate.id(), java.time.Duration.ZERO, false, () -> { });
            if (lock.isEmpty()) {
                continue;
            }
            UploadInfo removed = null;
            try (UploadLock ignored = lock.get()) {
                if (config.store().find(candidate.id()) instanceof UploadLookup.Found found
                        && ProtocolHandler.isExpired(found.upload(), now)) {
                    store.expire(found.upload());
                    removed = found.upload();
                    expired++;
                }
            }
            if (removed != null) { // listeners run outside the lock
                for (var listener : config.listeners()) {
                    try {
                        listener.onExpired(removed);
                    } catch (RuntimeException e) {
                        System.getLogger(TusServer.class.getName())
                                .log(System.Logger.Level.WARNING, "UploadListener " + listener + " failed", e);
                    }
                }
            }
        }
        return expired;
    }

    public static final class Builder {

        private final UploadStore store;
        private UploadUrlResolver urlResolver = new PathUploadUrlResolver("/files");
        private UploadIdGenerator idGenerator = new RandomUploadIdGenerator();
        private UploadLocker locker;
        private SizeLimitPolicy sizeLimit = SizeLimitPolicy.unlimited();
        private final List<TusInterceptor> interceptors = new ArrayList<>();
        private final List<UploadListener> listeners = new ArrayList<>();
        private final List<ResponseCustomizer> responseCustomizers = new ArrayList<>();
        private final List<ExceptionMapper> exceptionMappers = new ArrayList<>();
        private Clock clock = Clock.systemUTC();
        private Duration lockTimeout = Duration.ofSeconds(20);
        private boolean lockOnHead;
        private int maxMetadataLength = 4096;
        private final Map<String, ChecksumAlgorithm> checksumAlgorithms = new LinkedHashMap<>();
        private ExpirationPolicy expirationPolicy;
        private java.util.Set<String> trailerAlgorithms;
        private java.util.concurrent.Executor assemblyExecutor = Runnable::run;
        private com.emtdev.tus.core.customize.MethodOverridePolicy methodOverridePolicy =
                com.emtdev.tus.core.customize.MethodOverridePolicy.postToPatchOrDelete();
        private Duration progressInterval = Duration.ofSeconds(1);
        private String requestIdHeader = "X-Request-ID";
        private final List<com.emtdev.tus.core.customize.TusObserver> observers = new ArrayList<>();
        private com.emtdev.tus.core.customize.DownloadPolicy downloadPolicy;
        private final Set<TusExtension> disabled = EnumSet.noneOf(TusExtension.class);

        private Builder(UploadStore store) {
            this.store = Objects.requireNonNull(store, "store");
            for (ChecksumAlgorithm algorithm : List.of(ChecksumAlgorithm.sha1(), ChecksumAlgorithm.jca("md5", "MD5"),
                    ChecksumAlgorithm.jca("sha256", "SHA-256"), ChecksumAlgorithm.jca("sha512", "SHA-512"),
                    ChecksumAlgorithm.crc32())) {
                checksumAlgorithms.put(algorithm.name(), algorithm);
            }
        }

        /**
         * Adds or replaces a checksum algorithm. Defaults: sha1 (always present, spec 514), md5,
         * sha256, sha512, crc32.
         */
        public Builder checksumAlgorithm(ChecksumAlgorithm algorithm) {
            checksumAlgorithms.put(algorithm.name(), algorithm);
            return this;
        }

        /** Removes a default checksum algorithm; {@code sha1} cannot be removed. */
        public Builder removeChecksumAlgorithm(String name) {
            if (name.equals("sha1")) {
                throw new IllegalArgumentException("sha1 is mandatory (spec: MUST support at least sha1)");
            }
            checksumAlgorithms.remove(name);
            return this;
        }

        /**
         * Algorithms accepted for checksums sent as trailers. All of them are computed over every
         * byte (the algorithm is only known at the end), so fewer means less CPU. Defaults to all.
         */
        public Builder trailerChecksumAlgorithms(String... names) {
            this.trailerAlgorithms = java.util.Set.of(names);
            return this;
        }

        /**
         * How often {@code UploadListener.onTransfer} reports a running write (default 1 s; zero
         * turns it off).
         */
        public Builder progressInterval(Duration progressInterval) {
            if (progressInterval.isNegative()) {
                throw new IllegalArgumentException("progressInterval must not be negative");
            }
            this.progressInterval = progressInterval;
            return this;
        }

        /**
         * Header carrying a correlation id (default {@code X-Request-ID}); a safe value is used, else
         * one is generated. It is available as {@code TusAttributes.REQUEST_ID} and echoed in the
         * response. {@code null}: ids are still generated, but not read or echoed.
         */
        public Builder requestIdHeader(String requestIdHeader) {
            this.requestIdHeader = requestIdHeader;
            return this;
        }

        /** Sees every finished request, e.g. for metrics or access logs. */
        public Builder addObserver(com.emtdev.tus.core.customize.TusObserver observer) {
            observers.add(Objects.requireNonNull(observer, "observer"));
            return this;
        }

        /**
         * Enables downloads of complete uploads with {@code GET} (not part of tus; off by default).
         * Needs a store implementing {@code DownloadSupport}. Start from
         * {@link com.emtdev.tus.core.customize.DownloadPolicy#safeDefaults()}.
         */
        public Builder downloads(com.emtdev.tus.core.customize.DownloadPolicy downloadPolicy) {
            this.downloadPolicy = Objects.requireNonNull(downloadPolicy, "downloadPolicy");
            return this;
        }

        /**
         * Which {@code X-HTTP-Method-Override} headers are honoured. Default: POST may become PATCH or
         * DELETE, for clients that cannot send those methods; anything else is ignored.
         */
        public Builder methodOverride(com.emtdev.tus.core.customize.MethodOverridePolicy policy) {
            this.methodOverridePolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Runs the assembly of unfinished finals once their last partial completes. Default: inline,
         * after the partial's lock is released and before its response. Pass an executor to answer
         * the partial at once and assemble in the background (HEAD on the final retries on failure).
         */
        public Builder assemblyExecutor(java.util.concurrent.Executor assemblyExecutor) {
            this.assemblyExecutor = Objects.requireNonNull(assemblyExecutor, "assemblyExecutor");
            return this;
        }

        /**
         * Enables the expiration extension. Requires a store implementing {@link ExpirationSupport};
         * call {@link TusServer#expireUploads(int)} periodically to remove expired uploads.
         */
        public Builder expirationPolicy(ExpirationPolicy expirationPolicy) {
            this.expirationPolicy = Objects.requireNonNull(expirationPolicy, "expirationPolicy");
            return this;
        }

        public Builder urlResolver(UploadUrlResolver urlResolver) {
            this.urlResolver = Objects.requireNonNull(urlResolver, "urlResolver");
            return this;
        }

        public Builder idGenerator(UploadIdGenerator idGenerator) {
            this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
            return this;
        }

        /** Defaults to {@link InMemoryUploadLocker}, which is correct for a single instance only. */
        public Builder locker(UploadLocker locker) {
            this.locker = Objects.requireNonNull(locker, "locker");
            return this;
        }

        public Builder sizeLimit(SizeLimitPolicy sizeLimit) {
            this.sizeLimit = Objects.requireNonNull(sizeLimit, "sizeLimit");
            return this;
        }

        public Builder addInterceptor(TusInterceptor interceptor) {
            interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder addListener(UploadListener listener) {
            listeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public Builder addResponseCustomizer(ResponseCustomizer customizer) {
            responseCustomizers.add(Objects.requireNonNull(customizer, "customizer"));
            return this;
        }

        public Builder addExceptionMapper(ExceptionMapper mapper) {
            exceptionMappers.add(Objects.requireNonNull(mapper, "mapper"));
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * How long a request waits for an upload's lock, after asking the holder to release (default
         * 20 s, as tusd). On timeout the request is answered {@code 500}, which clients retry.
         */
        public Builder lockTimeout(Duration lockTimeout) {
            if (lockTimeout.isNegative()) {
                throw new IllegalArgumentException("lockTimeout must not be negative");
            }
            this.lockTimeout = lockTimeout;
            return this;
        }

        /**
         * Whether {@code HEAD} takes the upload lock, asking a running {@code PATCH} to commit and
         * stop first (tusd behaviour). Gives an exact offset to a client resuming over a stalled
         * connection, but also aborts healthy uploads whenever something polls {@code HEAD}.
         * Default {@code false}: a resuming client then gets {@code 409} once and converges.
         */
        public Builder lockOnHead(boolean lockOnHead) {
            this.lockOnHead = lockOnHead;
            return this;
        }

        /** Maximum length of the {@code Upload-Metadata} header in characters (CR-10). */
        public Builder maxMetadataLength(int maxMetadataLength) {
            if (maxMetadataLength < 0) {
                throw new IllegalArgumentException("maxMetadataLength must not be negative");
            }
            this.maxMetadataLength = maxMetadataLength;
            return this;
        }

        /** Turns extensions off even if the store supports them. Dependent extensions go too. */
        public Builder disable(TusExtension... extensions) {
            Collections.addAll(disabled, extensions);
            return this;
        }

        public TusServer build() {
            return new TusServer(new ServerConfig(store, urlResolver, idGenerator,
                    locker != null ? locker : new InMemoryUploadLocker(), sizeLimit,
                    List.copyOf(interceptors), List.copyOf(listeners), List.copyOf(responseCustomizers),
                    List.copyOf(exceptionMappers), clock, lockTimeout, lockOnHead, maxMetadataLength,
                    Collections.unmodifiableMap(new LinkedHashMap<>(checksumAlgorithms)),
                    expirationPolicy != null ? expirationPolicy : ExpirationPolicy.never(),
                    Collections.unmodifiableMap(trailerAlgorithmMap()), assemblyExecutor, methodOverridePolicy,
                    progressInterval, requestIdHeader, List.copyOf(observers), downloadPolicy, resolveExtensions()));
        }

        private Map<String, ChecksumAlgorithm> trailerAlgorithmMap() {
            Map<String, ChecksumAlgorithm> map = new LinkedHashMap<>();
            checksumAlgorithms.forEach((name, algorithm) -> {
                if (trailerAlgorithms == null || trailerAlgorithms.contains(name)) {
                    map.put(name, algorithm);
                }
            });
            if (map.isEmpty()) {
                throw new IllegalStateException("trailerChecksumAlgorithms names no registered algorithm");
            }
            return map;
        }

        private Set<TusExtension> resolveExtensions() {
            if (downloadPolicy != null && !(store instanceof com.emtdev.tus.core.spi.DownloadSupport)) {
                throw new IllegalStateException("Downloads need a store implementing DownloadSupport: "
                        + store.getClass().getName());
            }
            Set<TusExtension> offered = EnumSet.noneOf(TusExtension.class);
            boolean creation = !disabled.contains(TusExtension.CREATION);
            if (creation) {
                offered.add(TusExtension.CREATION);
                offerIf(offered, TusExtension.CREATION_WITH_UPLOAD, true);
                offerIf(offered, TusExtension.CREATION_DEFER_LENGTH, store instanceof DeferredLengthSupport);
                offerIf(offered, TusExtension.CONCATENATION, store instanceof ConcatenationSupport);
            }
            if (expirationPolicy != null && !(store instanceof ExpirationSupport)) {
                throw new IllegalStateException("An expiration policy needs a store implementing ExpirationSupport: "
                        + store.getClass().getName());
            }
            offerIf(offered, TusExtension.EXPIRATION, expirationPolicy != null);
            offerIf(offered, TusExtension.CHECKSUM, true);
            // trailers need adapter support (UploadBody.trailers()); both bundled adapters provide it
            offerIf(offered, TusExtension.CHECKSUM_TRAILER, offered.contains(TusExtension.CHECKSUM));
            offerIf(offered, TusExtension.TERMINATION, store instanceof TerminationSupport);
            offerIf(offered, TusExtension.CONCATENATION_UNFINISHED, offered.contains(TusExtension.CONCATENATION)
                    && ((ConcatenationSupport) store).supportsUnfinishedPartials());
            return Collections.unmodifiableSet(offered);
        }

        private void offerIf(Set<TusExtension> offered, TusExtension extension, boolean supported) {
            if (supported && !disabled.contains(extension)) {
                offered.add(extension);
            }
        }
    }
}
