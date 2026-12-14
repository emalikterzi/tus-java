package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.ExceptionMapper;
import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.http.Chunk;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.http.UploadBody;
import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.CreationRequest;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.StringJoiner;
import java.util.function.Consumer;

import static com.emtdev.tus.core.HeaderParsing.badRequest;
import static com.emtdev.tus.core.http.TusHeaderNames.ALLOW;
import static com.emtdev.tus.core.http.TusHeaderNames.CACHE_CONTROL;
import static com.emtdev.tus.core.http.TusHeaderNames.LOCATION;
import static com.emtdev.tus.core.http.TusHeaderNames.TUS_CHECKSUM_ALGORITHM;
import static com.emtdev.tus.core.http.TusHeaderNames.TUS_EXTENSION;
import static com.emtdev.tus.core.http.TusHeaderNames.TUS_MAX_SIZE;
import static com.emtdev.tus.core.http.TusHeaderNames.TUS_RESUMABLE;
import static com.emtdev.tus.core.http.TusHeaderNames.TUS_VERSION;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_CHECKSUM;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_CONCAT;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_DEFER_LENGTH;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_EXPIRES;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_LENGTH;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_METADATA;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_OFFSET;

/**
 * The protocol engine. Short tags in comments (e.g. {@code P-02}: offset mismatch is 409) name the
 * rule of the tus 1.0.0 specification a line implements; the tests use the same tags.
 */
@SuppressWarnings("try") // upload locks are try-with-resources held for their scope, never referenced
final class ProtocolHandler {

    private static final System.Logger LOG = System.getLogger(TusServer.class.getName());

    /** RFC 9110 IMF-fixdate (E-03); {@code RFC_1123_DATE_TIME} does not zero-pad the day. */
    private static final DateTimeFormatter IMF_FIXDATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    private final ServerConfig config;
    private final String extensionHeader;

    // B2: shutdown bookkeeping
    private final java.util.Set<ReleaseSignal> activeWriters = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicInteger activeRequests = new java.util.concurrent.atomic.AtomicInteger();
    private final Object idle = new Object();
    private volatile boolean shuttingDown;

    /** Bytes a request handed to the store, for observers (B4). */
    private static final com.emtdev.tus.core.context.AttributeKey<java.util.concurrent.atomic.AtomicLong> BYTES_RECEIVED =
            com.emtdev.tus.core.context.AttributeKey.of("tus.internal.bytesReceived", java.util.concurrent.atomic.AtomicLong.class);
    private static final java.util.regex.Pattern SAFE_REQUEST_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    ProtocolHandler(ServerConfig config) {
        this.config = config;
        StringJoiner joiner = new StringJoiner(",");
        config.extensions().forEach(e -> joiner.add(e.headerValue()));
        this.extensionHeader = joiner.toString();
    }

    TusResponse handle(TusRequest request) {
        long started = System.nanoTime();
        RequestContextImpl ctx = RequestContextImpl.from(request, config.methodOverridePolicy());
        ctx.attributes().put(com.emtdev.tus.core.context.TusAttributes.REQUEST_ID, requestId(ctx));
        ctx.attributes().put(BYTES_RECEIVED, new java.util.concurrent.atomic.AtomicLong());
        activeRequests.incrementAndGet();
        try {
            TusResponse response = shuttingDown
                    ? TusResponse.status(503).header("Retry-After", "5").body("Server is shutting down").build()
                    : process(ctx, request);
            TusResponse finished = finish(ctx, response);
            observe(ctx, finished, started);
            return finished;
        } finally {
            if (activeRequests.decrementAndGet() == 0) {
                synchronized (idle) {
                    idle.notifyAll();
                }
            }
        }
    }

    private TusResponse process(RequestContextImpl ctx, TusRequest request) {
        TusResponse response;
        List<Runnable> events = startDeferringEvents();
        try {
            response = route(ctx, request.body());
        } catch (TusRejectException e) {
            response = fromRejection(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            response = TusResponse.status(503).body("Request interrupted").build();
        } catch (Exception | LinkageError e) {
            response = mapException(ctx, e);
        } finally {
            runDeferredEvents(events); // every lock is released by now; the response is not sent yet
        }
        return response;
    }

    // ---------------------------------------------------------------- B2 shutdown, B4 observation

    /**
     * New requests get 503; writers are asked to let go (they keep what they stored and answer 503,
     * which clients retry); then waits for in-flight requests.
     *
     * @return whether every request finished within {@code timeout}
     */
    boolean shutdown(java.time.Duration timeout) throws InterruptedException {
        shuttingDown = true;
        activeWriters.forEach(ReleaseSignal::run);
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (idle) {
            while (activeRequests.get() > 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(idle, left);
            }
        }
        return true;
    }

    boolean isShuttingDown() {
        return shuttingDown;
    }

    private void startWriting(ReleaseSignal signal) {
        activeWriters.add(signal);
        if (shuttingDown) {
            signal.run(); // shutdown began between the gate and here
        }
    }

    private String requestId(TusRequestContext ctx) {
        if (config.requestIdHeader() != null) {
            Optional<String> given = ctx.headers().first(config.requestIdHeader()).map(String::strip)
                    .filter(id -> SAFE_REQUEST_ID.matcher(id).matches());
            if (given.isPresent()) {
                return given.get();
            }
        }
        return java.util.HexFormat.of().formatHex(java.nio.ByteBuffer.allocate(8)
                .putLong(java.util.concurrent.ThreadLocalRandom.current().nextLong()).array());
    }

    private void observe(TusRequestContext ctx, TusResponse response, long startedNanos) {
        if (config.observers().isEmpty()) {
            return;
        }
        com.emtdev.tus.core.customize.TusObserver.RequestOutcome outcome = new com.emtdev.tus.core.customize.TusObserver.RequestOutcome(
                ctx.attributes().get(com.emtdev.tus.core.context.TusAttributes.OPERATION), response.status(),
                ctx.attributes().get(BYTES_RECEIVED).map(java.util.concurrent.atomic.AtomicLong::get).orElse(0L),
                java.time.Duration.ofNanos(System.nanoTime() - startedNanos));
        for (com.emtdev.tus.core.customize.TusObserver observer : config.observers()) {
            try {
                observer.requestCompleted(ctx, outcome);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "TusObserver " + observer + " failed", e);
            }
        }
    }

    /**
     * Listener events raised while a request holds upload locks are queued per thread and run once
     * the request has released them, so slow listeners never hold up other requests on the upload.
     */
    private static final ThreadLocal<List<Runnable>> DEFERRED_EVENTS = new ThreadLocal<>();

    /** @return the queue, or {@code null} when an outer scope already defers on this thread */
    private static List<Runnable> startDeferringEvents() {
        if (DEFERRED_EVENTS.get() != null) {
            return null;
        }
        List<Runnable> events = new ArrayList<>();
        DEFERRED_EVENTS.set(events);
        return events;
    }

    private static void runDeferredEvents(List<Runnable> events) {
        if (events == null) {
            return;
        }
        DEFERRED_EVENTS.remove();
        events.forEach(Runnable::run);
    }

    TusResponse errorResponse(TusRequest request, int status, String message) {
        return finish(RequestContextImpl.from(request, config.methodOverridePolicy()),
                TusResponse.status(status).body(message).build());
    }

    // ---------------------------------------------------------------- routing

    private TusResponse route(RequestContextImpl ctx, UploadBody body) throws IOException, InterruptedException {
        // (operation recorded in the attributes once routing resolved it)
        String method = ctx.method();
        TusOperation operation;
        String uploadId = null;
        if (method.equals("OPTIONS")) {
            operation = TusOperation.OPTIONS;
        } else if (config.urlResolver().isCreationUrl(ctx)) {
            if (!method.equals("POST") || !config.offers(TusExtension.CREATION)) {
                return methodNotAllowed(config.offers(TusExtension.CREATION) ? "POST, OPTIONS" : "OPTIONS");
            }
            operation = TusOperation.CREATE;
        } else {
            Optional<String> id = config.urlResolver().resolveUploadId(ctx, ctx.path());
            if (id.isEmpty()) {
                return TusResponse.status(404).body("Not found").build();
            }
            uploadId = id.get();
            operation = switch (method) {
                case "HEAD" -> TusOperation.HEAD;
                case "PATCH" -> TusOperation.PATCH;
                case "DELETE" -> config.offers(TusExtension.TERMINATION) ? TusOperation.DELETE : null;
                case "GET" -> config.downloadPolicy() != null ? TusOperation.DOWNLOAD : null;
                default -> null;
            };
            if (operation == null) {
                return methodNotAllowed((config.downloadPolicy() != null ? "GET, " : "") + "HEAD, PATCH, "
                        + (config.offers(TusExtension.TERMINATION) ? "DELETE, " : "") + "OPTIONS");
            }
        }
        ctx.attributes().put(com.emtdev.tus.core.context.TusAttributes.OPERATION, operation);

        for (TusInterceptor interceptor : config.interceptors()) {
            Optional<TusResponse> shortCircuit = interceptor.preHandle(ctx, operation);
            if (shortCircuit.isPresent()) {
                return withoutProtocolHeaders(shortCircuit.get(), "TusInterceptor.preHandle " + interceptor);
            }
        }

        if (operation != TusOperation.OPTIONS && operation != TusOperation.DOWNLOAD) {
            checkVersion(ctx); // G-01, G-02; O-02: never for OPTIONS; downloads are plain HTTP (browsers)
        }

        return switch (operation) {
            case OPTIONS -> options();
            case HEAD -> head(ctx, uploadId);
            case CREATE -> create(ctx, body);
            case PATCH -> patch(ctx, uploadId, body);
            case DELETE -> delete(ctx, uploadId);
            case DOWNLOAD -> download(ctx, uploadId);
        };
    }

    // ---------------------------------------------------------------- GET (B5, not part of tus)

    private TusResponse download(TusRequestContext ctx, String uploadId) throws IOException {
        UploadInfo upload = lookup(uploadId);
        authorize(ctx, TusOperation.DOWNLOAD, upload);
        if (!upload.isComplete()) {
            throw new TusRejectException(409, "Upload is not complete");
        }
        long length = upload.length().getAsLong();
        long from = 0;
        long count = length;
        TusResponse.Builder response = TusResponse.status(200);
        Optional<long[]> range = ctx.headers().first("Range").flatMap(value -> parseRange(value, length));
        if (range.isPresent()) {
            long[] r = range.get();
            if (r.length == 0) {
                return TusResponse.status(416).header("Content-Range", "bytes */" + length)
                        .body("Range not satisfiable").build();
            }
            from = r[0];
            count = r[1] - r[0] + 1;
            response = TusResponse.status(206).header("Content-Range", "bytes " + r[0] + "-" + r[1] + "/" + length);
        }
        com.emtdev.tus.core.customize.DownloadPolicy.DownloadHeaders headers = config.downloadPolicy().headers(ctx, upload);
        com.emtdev.tus.core.spi.DownloadSupport store = (com.emtdev.tus.core.spi.DownloadSupport) config.store();
        long start = from;
        long bytes = count;
        return response.header("Content-Type", headers.contentType())
                .header("Content-Disposition", headers.contentDisposition())
                .header("X-Content-Type-Options", "nosniff")
                .header("Accept-Ranges", "bytes")
                .content(new com.emtdev.tus.core.http.ResponseContent() {
                    @Override
                    public long length() {
                        return bytes;
                    }

                    @Override
                    public java.io.InputStream open() throws IOException {
                        return store.openContent(upload, start, bytes);
                    }
                })
                .build();
    }

    /**
     * A single {@code bytes=} range: {@code [first, last]}, an empty array if unsatisfiable, or empty
     * (serve everything) for anything else, including multiple ranges.
     */
    static Optional<long[]> parseRange(String header, long length) {
        String value = header.strip();
        if (!value.startsWith("bytes=") || value.indexOf(',') >= 0 || length == 0) {
            return Optional.empty();
        }
        String spec = value.substring("bytes=".length()).strip();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return Optional.empty();
        }
        String first = spec.substring(0, dash).strip();
        String last = spec.substring(dash + 1).strip();
        try {
            if (first.isEmpty()) { // suffix: the last N bytes
                long suffix = Long.parseLong(last);
                if (suffix <= 0) {
                    return Optional.of(new long[0]);
                }
                return Optional.of(new long[]{Math.max(0, length - suffix), length - 1});
            }
            long start = Long.parseLong(first);
            long end = last.isEmpty() ? length - 1 : Math.min(Long.parseLong(last), length - 1);
            if (start < 0 || start >= length || end < start) {
                return Optional.of(new long[0]);
            }
            return Optional.of(new long[]{start, end});
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static void checkVersion(TusRequestContext ctx) {
        boolean supported = HeaderParsing.single(ctx.headers(), TUS_RESUMABLE)
                .filter(TusServer.PROTOCOL_VERSION::equals)
                .isPresent();
        if (!supported) {
            throw new TusRejectException(412, "Unsupported or missing Tus-Resumable; supported: " + TusServer.PROTOCOL_VERSION);
        }
    }

    // ---------------------------------------------------------------- OPTIONS

    private TusResponse options() {
        TusResponse.Builder response = TusResponse.status(204).header(TUS_VERSION, TusServer.PROTOCOL_VERSION);
        if (!extensionHeader.isEmpty()) {
            response.header(TUS_EXTENSION, extensionHeader); // G-07: omitted when empty
        }
        config.sizeLimit().advertisedMaxSize().ifPresent(max -> response.header(TUS_MAX_SIZE, max)); // G-08
        if (config.offers(TusExtension.CHECKSUM)) {
            response.header(TUS_CHECKSUM_ALGORITHM, String.join(",", config.checksumAlgorithms().keySet())); // K-04
        }
        return response.build();
    }

    // ---------------------------------------------------------------- HEAD

    private TusResponse head(TusRequestContext ctx, String uploadId) throws IOException, InterruptedException {
        UploadInfo upload = lookup(uploadId);
        authorize(ctx, TusOperation.HEAD, upload);
        if (config.lockOnHead()) {
            // tusd behaviour: ask a writer to commit first so the offset is exact. This also stops
            // a healthy PATCH whenever someone polls HEAD, so it is opt-in. Without it, a client
            // resuming over a stalled PATCH gets 409 once, retries HEAD and converges (X-01).
            try (UploadLock ignored = acquire(uploadId, () -> { })) {
                upload = lookup(uploadId);
            }
        }
        if (upload.kind() instanceof UploadKind.Final && !upload.isComplete()) {
            // safety net for concatenation-unfinished: assemble now if every partial is done
            upload = tryAssembleFinal(ctx, upload.id()).orElse(upload);
        }
        OptionalLong length = upload.length();
        if (length.isEmpty() && upload.kind() instanceof UploadKind.Final fin) {
            length = sumOfPartialLengths(fin.partialIds(), Map.of()); // C-14: as soon as it can be calculated
        }
        TusResponse.Builder response = TusResponse.status(200).header(CACHE_CONTROL, "no-store"); // H-04, H-05
        boolean unfinishedFinal = upload.kind() instanceof UploadKind.Final && !upload.isComplete();
        if (!unfinishedFinal) {
            response.header(UPLOAD_OFFSET, upload.offset()); // H-01, C-12, C-13
        }
        if (length.isPresent()) {
            response.header(UPLOAD_LENGTH, length.getAsLong()); // H-02, C-14
        } else if (!(upload.kind() instanceof UploadKind.Final)) {
            response.header(UPLOAD_DEFER_LENGTH, "1"); // H-06; a final's length is not deferred by the client
        }
        if (!upload.metadata().isEmpty()) {
            response.header(UPLOAD_METADATA, upload.metadata().headerValue()); // H-07
        }
        upload.kind().concatHeader().ifPresent(v -> response.header(UPLOAD_CONCAT, v)); // C-14
        if (!upload.isComplete()) {
            upload.expiresAt().ifPresent(e -> response.header(UPLOAD_EXPIRES, IMF_FIXDATE.format(e)));
        }
        return response.build();
    }

    // ---------------------------------------------------------------- POST

    private TusResponse create(TusRequestContext ctx, UploadBody body) throws IOException, InterruptedException {
        TusHeaders headers = ctx.headers();
        OptionalLong length = HeaderParsing.nonNegativeLong(headers, UPLOAD_LENGTH);
        Optional<String> defer = HeaderParsing.single(headers, UPLOAD_DEFER_LENGTH);
        Optional<String> concat = HeaderParsing.single(headers, UPLOAD_CONCAT);
        UploadMetadata metadata = parseMetadata(headers);
        boolean hasBody = hasBody(headers, body);
        OptionalLong maxSize = config.sizeLimit().maxSize(ctx);

        UploadKind kind = UploadKind.REGULAR;
        if (concat.isPresent()) {
            if (!config.offers(TusExtension.CONCATENATION)) {
                throw badRequest("Concatenation is not supported");
            }
            String value = concat.get();
            if (value.equals("partial")) {
                kind = UploadKind.PARTIAL; // C-02
            } else if (value.startsWith("final;")) {
                return createFinal(ctx, value, length, defer, metadata, hasBody, maxSize);
            } else {
                throw badRequest("Upload-Concat must be 'partial' or 'final;<urls>'");
            }
        }

        if (defer.isPresent()) {
            if (!defer.get().equals("1")) {
                throw badRequest("Upload-Defer-Length must be 1"); // CR-03
            }
            if (!config.offers(TusExtension.CREATION_DEFER_LENGTH)) {
                throw badRequest("Deferred upload length is not supported"); // CR-04
            }
            if (length.isPresent()) {
                throw badRequest("Upload-Length and Upload-Defer-Length are mutually exclusive"); // CR-02
            }
        } else if (length.isEmpty()) {
            throw badRequest("Upload-Length or Upload-Defer-Length: 1 is required"); // CR-02
        }
        if (length.isPresent()) {
            checkSize(length.getAsLong(), maxSize); // CR-07
        }

        long writeLimit = 0;
        if (hasBody) {
            if (!config.offers(TusExtension.CREATION_WITH_UPLOAD)) {
                throw badRequest("Creation with upload is not supported");
            }
            if (!HeaderParsing.isOffsetOctetStream(headers)) {
                throw unsupportedMediaType(); // CU-02
            }
            writeLimit = writeLimit(length, 0, maxSize);
            rejectIfBodyTooLarge(body, writeLimit); // P-08, before anything is created
        }

        Optional<ChecksumVerifier> checksum = hasBody ? checksumFor(headers, body) : Optional.empty();
        CreationRequest request = beforeCreate(ctx, new CreationRequest(length, metadata, kind));
        UploadInfo upload = createUpload(ctx, request);
        String location = config.urlResolver().location(ctx, upload.id());

        if (hasBody) {
            WriteResult written = writeCreationBody(ctx, upload, body, writeLimit, checksum);
            upload = written.upload();
            if (written.status() == WriteStatus.STOPPED) {
                return stoppedResponse(written, location);
            }
            partialProgressed(ctx, upload);
        }
        TusResponse.Builder response = TusResponse.status(201) // CR-08
                .header(LOCATION, location)
                .header(UPLOAD_OFFSET, upload.offset()); // CU-03
        addExpires(response, upload);
        return response.build();
    }

    /**
     * CU-04: the upload exists now, so the client must learn its Location whatever happens to the
     * body. Store errors and lock timeouts are logged and answered with the offset actually stored.
     * A chunked body longer than Upload-Length is cut at the length (CU-06).
     */
    private WriteResult writeCreationBody(TusRequestContext ctx, UploadInfo upload, UploadBody body, long writeLimit,
                                          Optional<ChecksumVerifier> checksum) throws InterruptedException {
        ReleaseSignal signal = new ReleaseSignal(body);
        startWriting(signal);
        try (UploadLock ignored = acquire(upload.id(), signal)) {
            WriteResult result = writeBody(ctx, upload, body, writeLimit, signal, checksum);
            if (result.status() == WriteStatus.STOPPED) {
                return result;
            }
            if (result.status() != WriteStatus.COMPLETE) {
                // CU-04: still 201 with the Location; the offset tells the client what to resend
                LOG.log(System.Logger.Level.DEBUG, "Body of new upload {0} not fully stored: {1}",
                        upload.id(), result.status());
            }
            return result;
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Body of new upload " + upload.id() + " could not be stored", e);
            try {
                UploadInfo current = config.store().find(upload.id()) instanceof UploadLookup.Found found ? found.upload() : upload;
                return new WriteResult(current, WriteStatus.BODY_FAILED, null);
            } catch (IOException | RuntimeException lookupFailure) {
                return new WriteResult(upload, WriteStatus.BODY_FAILED, null);
            }
        } finally {
            activeWriters.remove(signal);
        }
    }

    /** The answer a listener asked for when it stopped a transfer (B3). */
    private static TusResponse stoppedResponse(WriteResult result, String location) {
        TransferImpl transfer = result.transfer();
        TusResponse.Builder response = TusResponse.status(transfer.stopStatus).body(transfer.stopMessage);
        if (!transfer.terminate && location != null) {
            response.header(LOCATION, location).header(UPLOAD_OFFSET, result.upload().offset());
        }
        return response.build();
    }

    private TusResponse createFinal(TusRequestContext ctx, String headerValue, OptionalLong length,
                                    Optional<String> defer, UploadMetadata metadata, boolean hasBody,
                                    OptionalLong maxSize) throws IOException, InterruptedException {
        if (length.isPresent()) {
            throw badRequest("Upload-Length must not be sent when creating a final upload"); // C-05
        }
        if (defer.isPresent()) {
            throw badRequest("Upload-Defer-Length must not be sent when creating a final upload");
        }
        if (hasBody) {
            throw badRequest("A final upload cannot carry a body"); // C-05
        }
        List<String> urls = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (String url : headerValue.substring("final;".length()).strip().split("\\s+")) {
            if (!url.isEmpty()) {
                urls.add(url);
                ids.add(config.urlResolver().resolveUploadId(ctx, url)
                        .orElseThrow(() -> badRequest("Not an upload URL of this server: " + url))); // C-06
            }
        }
        if (ids.isEmpty()) {
            throw badRequest("Upload-Concat final lists no partial uploads");
        }
        // Lock the complete partials (sorted: no deadlock) so none is deleted between validation and
        // concatenation; their content no longer changes. Partials still being uploaded are not
        // locked (that would stop or wait for their upload): an unfinished final reads them later.
        List<UploadLock> locks = new ArrayList<>();
        UploadInfo created;
        try {
            for (String id : new java.util.TreeSet<>(ids)) {
                if (config.store().find(id) instanceof UploadLookup.Found found && found.upload().isComplete()) {
                    locks.add(acquireWithoutInterrupting(id)
                            .orElseThrow(() -> lockTimeout("Partial upload is locked by another request")));
                }
            }
            created = concatenateLocked(ctx, headerValue, urls, ids, metadata, maxSize);
        } finally {
            locks.forEach(UploadLock::close);
        }
        if (!created.isComplete()) {
            // a partial may have completed while the final was being recorded: check once now
            tryAssembleFinal(ctx, created.id());
        }
        return TusResponse.status(201).header(LOCATION, config.urlResolver().location(ctx, created.id())).build();
    }

    private UploadInfo concatenateLocked(TusRequestContext ctx, String headerValue, List<String> urls, List<String> ids,
                                         UploadMetadata metadata, OptionalLong maxSize) throws IOException {
        boolean unfinishedAllowed = config.offers(TusExtension.CONCATENATION_UNFINISHED);
        boolean allComplete = true;
        boolean lengthKnown = true;
        List<UploadInfo> partials = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < ids.size(); i++) {
            String url = urls.get(i);
            UploadInfo partial = switch (config.store().find(ids.get(i))) {
                case UploadLookup.Found found -> found.upload();
                case UploadLookup.Gone gone -> throw badRequest("Partial upload is gone: " + url);
                case UploadLookup.Missing missing -> throw badRequest("Partial upload not found: " + url);
            };
            authorize(ctx, TusOperation.CREATE, partial);
            if (!(partial.kind() instanceof UploadKind.Partial)) {
                throw badRequest("Not a partial upload: " + url);
            }
            if (!partial.isComplete()) {
                if (!unfinishedAllowed) {
                    throw badRequest("Partial upload is not complete: " + url); // C-10
                }
                allComplete = false;
            }
            if (partial.length().isPresent()) {
                try {
                    total = Math.addExact(total, partial.length().getAsLong()); // C-07
                } catch (ArithmeticException e) {
                    throw badRequest("Total length of partial uploads overflows");
                }
            } else {
                lengthKnown = false; // a deferred partial: the final's length is known later
            }
            partials.add(partial);
        }
        checkSize(total, maxSize); // with deferred partials: the known part already must fit

        OptionalLong finalLength = lengthKnown ? OptionalLong.of(total) : OptionalLong.empty();
        CreationRequest request = beforeCreate(ctx,
                new CreationRequest(finalLength, metadata, new UploadKind.Final(ids, headerValue)));
        UploadSpec spec = newSpec(ctx, request);
        ConcatenationSupport concatenation = (ConcatenationSupport) config.store();
        UploadInfo upload = allComplete
                ? concatenation.concatenate(spec, List.copyOf(partials))
                : concatenation.createUnfinishedFinal(spec); // completed when the last partial completes
        notifyListeners(l -> l.onCreated(ctx, upload));
        if (upload.isComplete()) {
            notifyListeners(l -> l.onCompleted(ctx, upload));
        }
        return upload;
    }

    private CreationRequest beforeCreate(TusRequestContext ctx, CreationRequest original) {
        CreationRequest request = original;
        for (UploadListener listener : config.listeners()) {
            request = listener.beforeCreate(ctx, request);
            if (request == null || !request.length().equals(original.length()) || !request.kind().equals(original.kind())) {
                throw new IllegalStateException("UploadListener.beforeCreate may only change metadata: " + listener);
            }
        }
        return request;
    }

    private UploadInfo createUpload(TusRequestContext ctx, CreationRequest request) throws IOException {
        UploadInfo upload = config.store().create(newSpec(ctx, request));
        notifyListeners(l -> l.onCreated(ctx, upload));
        if (upload.isComplete() && !(upload.kind() instanceof UploadKind.Partial)) {
            notifyListeners(l -> l.onCompleted(ctx, upload)); // CR-06: Upload-Length 0
        }
        return upload;
    }

    private UploadSpec newSpec(TusRequestContext ctx, CreationRequest request) {
        String id = config.idGenerator().generate(ctx, request);
        validateId(id);
        Instant now = config.clock().instant();
        Optional<Instant> expiresAt = Optional.empty();
        if (config.offers(TusExtension.EXPIRATION)) {
            UploadInfo prospective = new UploadInfo(id, 0, request.length(), request.metadata(), request.kind(),
                    now, Optional.empty());
            // E-01: complete uploads never expire; an unfinished final waits for partials that make
            // their own progress, so it would expire while the client is still uploading
            if (!prospective.isComplete() && !(request.kind() instanceof UploadKind.Final)) {
                expiresAt = config.expirationPolicy().expiresAt(prospective, now);
            }
        }
        return new UploadSpec(id, request.length(), request.metadata(), request.kind(), now, expiresAt);
    }

    // ---------------------------------------------------------------- PATCH

    private TusResponse patch(TusRequestContext ctx, String uploadId, UploadBody body) throws IOException, InterruptedException {
        TusHeaders headers = ctx.headers();
        if (!HeaderParsing.isOffsetOctetStream(headers)) {
            throw unsupportedMediaType(); // P-01
        }
        long clientOffset = HeaderParsing.nonNegativeLong(headers, UPLOAD_OFFSET)
                .orElseThrow(() -> badRequest("Upload-Offset is required")); // P-03
        OptionalLong declaredLength = HeaderParsing.nonNegativeLong(headers, UPLOAD_LENGTH);
        Optional<ChecksumVerifier> checksum = checksumFor(headers, body);

        UploadInfo upload = lookup(uploadId); // P-05
        authorize(ctx, TusOperation.PATCH, upload);
        if (upload.kind() instanceof UploadKind.Final) {
            throw new TusRejectException(403, "Final uploads cannot be patched"); // P-12
        }

        ReleaseSignal signal = new ReleaseSignal(body);
        TusResponse response;
        UploadInfo after;
        startWriting(signal);
        try (UploadLock ignored = acquire(uploadId, signal)) {
            upload = lookup(uploadId);
            if (upload.offset() != clientOffset) {
                throw new TusRejectException(409, "Upload-Offset " + clientOffset
                        + " does not match the current offset " + upload.offset()); // P-02
            }
            OptionalLong length = upload.length();
            if (declaredLength.isPresent()) {
                validateDeclaredLength(ctx, upload, declaredLength.getAsLong()); // CR-05
                length = declaredLength;
            }
            long limit = writeLimit(length, upload.offset(), config.sizeLimit().maxSize(ctx));
            rejectIfBodyTooLarge(body, limit); // P-08, P-09, P-11; before any state changes
            if (declaredLength.isPresent() && upload.isLengthDeferred()) {
                upload = declareLength(ctx, upload, declaredLength.getAsLong());
            }

            WriteResult result = writeBody(ctx, upload, body, limit, signal, checksum);
            after = result.upload();
            response = switch (result.status()) {
                case COMPLETE -> {
                    TusResponse.Builder ok = TusResponse.status(204)
                            .header(UPLOAD_OFFSET, result.upload().offset()); // P-04
                    addExpires(ok, result.upload()); // E-02
                    yield ok.build();
                }
                case CHECKSUM_MISMATCH -> TusResponse.status(460).body("Checksum Mismatch").build(); // K-02
                case CHECKSUM_INVALID -> TusResponse.status(400)
                        .body("Upload-Checksum trailer is malformed, uses an unsupported algorithm, or was not "
                                + "announced in the Trailer header").build(); // K-02, K-05
                case LIMIT_EXCEEDED -> TusResponse.status(413)
                        .body("Request body exceeds the upload length or size limit").build();
                case RELEASED -> shuttingDown
                        ? TusResponse.status(503).header("Retry-After", "5").body("Server is shutting down").build()
                        : TusResponse.status(400).body("Upload was interrupted by another request for the same upload").build();
                case STOPPED -> stoppedResponse(result, null);
                // 5xx: clients retry it (a 4xx other than 409/423 makes tus-js-client give up), then
                // HEAD tells them what was stored (P-07)
                case BODY_FAILED -> TusResponse.status(500).body("Request body could not be read").build();
            };
        } finally {
            activeWriters.remove(signal);
        }
        partialProgressed(ctx, after);
        return response;
    }

    /**
     * After a partial completed, outside its lock: assemble the unfinished finals waiting on it, on
     * the configured executor (inline by default).
     */
    private void partialProgressed(TusRequestContext ctx, UploadInfo upload) {
        if (upload.isComplete() && upload.kind() instanceof UploadKind.Partial
                && config.offers(TusExtension.CONCATENATION_UNFINISHED)) {
            config.assemblyExecutor().execute(() -> assembleWaitingFinals(ctx, upload));
        }
    }

    /** K-01, K-05: header checksum, announced trailer checksum, or none. */
    private Optional<ChecksumVerifier> checksumFor(TusHeaders headers, UploadBody body) {
        Optional<String> header = HeaderParsing.single(headers, UPLOAD_CHECKSUM);
        if (config.offers(TusExtension.CHECKSUM) && header.isPresent()) {
            return Optional.of(ChecksumVerifier.forHeader(header.get(), config.checksumAlgorithms()));
        }
        if (config.offers(TusExtension.CHECKSUM_TRAILER) && ChecksumVerifier.trailerAnnounced(headers)) {
            if (!body.trailersSupported()) {
                // never commit unverified data because an adapter cannot deliver trailers
                throw badRequest("This server cannot receive HTTP trailers; send Upload-Checksum as a header");
            }
            return Optional.of(ChecksumVerifier.forTrailer(config.trailerChecksumAlgorithms()));
        }
        return Optional.empty(); // without the extension: unknown headers
    }

    /** Sum of the partials' lengths, overriding some with {@code known}; empty while any is deferred. */
    private OptionalLong sumOfPartialLengths(List<String> partialIds, Map<String, Long> known) throws IOException {
        long total = 0;
        for (String id : partialIds) {
            Long override = known.get(id);
            if (override != null) {
                total += override;
                continue;
            }
            if (!(config.store().find(id) instanceof UploadLookup.Found found) || found.upload().length().isEmpty()) {
                return OptionalLong.empty();
            }
            total += found.upload().length().getAsLong();
        }
        return OptionalLong.of(total);
    }

    private void validateDeclaredLength(TusRequestContext ctx, UploadInfo upload, long length) {
        if (upload.length().isPresent()) {
            // as tusd: Upload-Length in a PATCH only declares a deferred length, even if it repeats the value
            throw badRequest("Upload-Length is already set");
        }
        if (!config.offers(TusExtension.CREATION_DEFER_LENGTH)) {
            throw badRequest("Deferred upload length is not supported");
        }
        if (length < upload.offset()) {
            throw badRequest("Upload-Length " + length + " is smaller than the current offset " + upload.offset());
        }
        checkSize(length, config.sizeLimit().maxSize(ctx));
        if (upload.kind() instanceof UploadKind.Partial && config.offers(TusExtension.CONCATENATION_UNFINISHED)) {
            try {
                for (UploadInfo waiting : ((ConcatenationSupport) config.store()).unfinishedFinalsOf(upload.id())) {
                    OptionalLong total = sumOfPartialLengths(((UploadKind.Final) waiting.kind()).partialIds(),
                            Map.of(upload.id(), length));
                    if (total.isPresent()) {
                        checkSize(total.getAsLong(), config.sizeLimit().maxSize(ctx)); // final stays within the limit
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    private UploadInfo declareLength(TusRequestContext ctx, UploadInfo upload, long length) throws IOException {
        UploadInfo updated = refreshExpiration(((DeferredLengthSupport) config.store()).declareLength(upload, length));
        if (updated.isComplete()) {
            uploadCompleted(ctx, updated);
        }
        return updated;
    }

    // ---------------------------------------------------------------- DELETE

    private TusResponse delete(TusRequestContext ctx, String uploadId) throws IOException, InterruptedException {
        authorize(ctx, TusOperation.DELETE, lookup(uploadId));
        UploadInfo upload;
        try (UploadLock ignored = acquire(uploadId, () -> { })) { // T-04: asks a running PATCH to stop
            upload = lookup(uploadId);
            ((TerminationSupport) config.store()).terminate(upload); // T-02
        }
        UploadInfo terminated = upload;
        notifyListeners(l -> l.onTerminated(ctx, terminated));
        return TusResponse.status(204).build();
    }

    // ---------------------------------------------------------------- body streaming

    private enum WriteStatus { COMPLETE, LIMIT_EXCEEDED, RELEASED, BODY_FAILED, CHECKSUM_MISMATCH, CHECKSUM_INVALID, STOPPED }

    private record WriteResult(UploadInfo upload, WriteStatus status, TransferImpl transfer) {
    }

    /** What {@link UploadListener#onTransfer} sees; a listener may stop the request through it. */
    private static final class TransferImpl implements com.emtdev.tus.core.customize.UploadTransfer {
        private final UploadInfo upload;
        private volatile long received;
        private volatile boolean stopped;
        private int stopStatus;
        private String stopMessage = "";
        private boolean terminate;

        TransferImpl(UploadInfo upload) {
            this.upload = upload;
        }

        @Override
        public UploadInfo upload() {
            return upload;
        }

        @Override
        public long bytesReceived() {
            return received;
        }

        @Override
        public synchronized void stop(int status, String message, boolean terminate) {
            if (status < 400 || status > 599) {
                throw new IllegalArgumentException("Stop status must be 4xx or 5xx, got " + status);
            }
            this.stopStatus = status;
            this.stopMessage = message == null ? "" : message;
            this.terminate = terminate;
            this.stopped = true;
        }
    }

    private void reportTransfer(TusRequestContext ctx, TransferImpl transfer) {
        for (UploadListener listener : config.listeners()) {
            try {
                listener.onTransfer(ctx, transfer); // during the write by design: not deferred
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "UploadListener " + listener + " failed", e);
            }
        }
    }

    /**
     * Streams the body into the store and commits. Body failures are not exceptions here: what
     * arrived is committed (P-07). A store failure also keeps what was already stored (commit of
     * the written prefix, unless a checksum is pending), then propagates.
     */
    private WriteResult writeBody(TusRequestContext ctx, UploadInfo upload, UploadBody body, long limit,
                                  ReleaseSignal signal, Optional<ChecksumVerifier> checksum) throws IOException {
        long written = 0;
        WriteStatus status = WriteStatus.COMPLETE;
        long newOffset;
        IOException storeFailure = null;
        TransferImpl transfer = new TransferImpl(upload);
        long interval = config.progressInterval().toNanos();
        long lastReport = System.nanoTime();
        boolean reporting = !config.listeners().isEmpty() && interval > 0;
        try (WriteSession session = config.store().openWrite(upload)) {
            while (true) {
                if (signal.requested()) {
                    status = WriteStatus.RELEASED;
                    break;
                }
                Chunk chunk;
                try {
                    chunk = body.next();
                } catch (IOException e) {
                    status = signal.requested() ? WriteStatus.RELEASED : WriteStatus.BODY_FAILED;
                    LOG.log(System.Logger.Level.DEBUG, "Body of upload {0} ended early: {1}", upload.id(), e.toString());
                    break;
                }
                if (chunk == null) {
                    if (signal.requested()) {
                        status = WriteStatus.RELEASED;
                    }
                    break;
                }
                try (chunk) {
                    ByteBuffer data = chunk.buffer();
                    long remaining = limit - written;
                    ByteBuffer toWrite = data;
                    if (data.remaining() > remaining) {
                        toWrite = data.duplicate();
                        toWrite.limit(toWrite.position() + (int) remaining);
                        status = WriteStatus.LIMIT_EXCEEDED;
                    }
                    written += toWrite.remaining();
                    transfer.received = written;
                    checksum.ifPresent(c -> c.update(data));
                    try {
                        session.write(toWrite);
                    } catch (IOException e) {
                        storeFailure = e;
                        break;
                    }
                    if (status == WriteStatus.LIMIT_EXCEEDED) {
                        break;
                    }
                    transfer.received = written;
                    if (reporting && System.nanoTime() - lastReport >= interval) {
                        lastReport = System.nanoTime();
                        reportTransfer(ctx, transfer);
                        if (transfer.stopped) {
                            status = WriteStatus.STOPPED;
                            break;
                        }
                    }
                }
            }
            ctx.attributes().get(BYTES_RECEIVED).ifPresent(total -> total.addAndGet(transfer.received));
            if (storeFailure != null) {
                newOffset = upload.offset();
                if (checksum.isEmpty()) {
                    try {
                        newOffset = session.commit(); // what the store already holds stays (P-07)
                    } catch (IOException commitFailure) {
                        storeFailure.addSuppressed(commitFailure);
                    }
                } else {
                    session.abort(); // K-03: an unverified chunk never counts
                }
            } else if ((status == WriteStatus.STOPPED && transfer.terminate)
                    || (status = verifyChecksum(status, checksum, body)) == WriteStatus.CHECKSUM_MISMATCH
                    || status == WriteStatus.CHECKSUM_INVALID
                    || (checksum.isPresent() && status != WriteStatus.COMPLETE)) {
                // K-03: a chunk that fails or cannot be verified is discarded, the offset stays
                session.abort();
                newOffset = upload.offset();
            } else {
                newOffset = session.commit();
            }
        }
        if (newOffset < upload.offset() || newOffset > upload.offset() + written) {
            throw new IllegalStateException("Store committed offset " + newOffset + " outside ["
                    + upload.offset() + ", " + (upload.offset() + written) + "] for upload " + upload.id());
        }
        UploadInfo updated = upload;
        if (newOffset != upload.offset()) {
            UploadInfo progressed = refreshExpiration(upload.withOffset(newOffset));
            // (a stopped and terminated upload never reaches here: its session was aborted)
            notifyListeners(l -> l.onProgress(ctx, progressed));
            if (progressed.isComplete()) {
                uploadCompleted(ctx, progressed);
            }
            updated = progressed;
        }
        if (storeFailure != null) {
            throw storeFailure;
        }
        if (status == WriteStatus.STOPPED && transfer.terminate) {
            terminateStopped(ctx, upload);
        }
        return new WriteResult(updated, status, transfer);
    }

    /** B3: a listener stopped the transfer and asked to remove the upload (tusd's StopUpload). */
    private void terminateStopped(TusRequestContext ctx, UploadInfo upload) throws IOException {
        if (config.store() instanceof TerminationSupport termination) {
            termination.terminate(upload);
            notifyListeners(l -> l.onTerminated(ctx, upload));
        }
    }

    private WriteStatus verifyChecksum(WriteStatus status, Optional<ChecksumVerifier> checksum, UploadBody body) {
        if (status != WriteStatus.COMPLETE) {
            return status;
        }
        if (checksum.isEmpty()) {
            // a checksum trailer we did not hash for (not announced) cannot be verified: refuse it
            boolean unverifiable = config.offers(TusExtension.CHECKSUM_TRAILER)
                    && body.trailers().contains(UPLOAD_CHECKSUM);
            return unverifiable ? WriteStatus.CHECKSUM_INVALID : status;
        }
        return switch (checksum.get().verify(body.trailers(), config.trailerChecksumAlgorithms())) {
            case MATCH, ABSENT -> WriteStatus.COMPLETE;
            case MISMATCH -> WriteStatus.CHECKSUM_MISMATCH;
            case INVALID -> WriteStatus.CHECKSUM_INVALID;
        };
    }

    // ---------------------------------------------------------------- helpers

    private UploadInfo lookup(String uploadId) throws IOException {
        return switch (config.store().find(uploadId)) {
            case UploadLookup.Found found -> {
                UploadInfo upload = found.upload();
                if (isExpired(upload, config.clock().instant())) {
                    throw new TusRejectException(410, "Upload has expired"); // E-04, before the sweep ran
                }
                yield upload;
            }
            case UploadLookup.Gone gone -> throw new TusRejectException(410, "Upload is gone"); // E-04, T-03
            case UploadLookup.Missing missing -> throw new TusRejectException(404, "Upload not found"); // H-03, P-05
        };
    }

    /**
     * A regular upload is announced to listeners (C-03: partials are not processed on their own); a
     * completed partial may let unfinished finals waiting on it be assembled.
     */
    private void uploadCompleted(TusRequestContext ctx, UploadInfo upload) {
        if (!(upload.kind() instanceof UploadKind.Partial)) {
            notifyListeners(l -> l.onCompleted(ctx, upload));
        }
    }

    /** Assembles every unfinished final waiting on a completed partial; failures are retried by HEAD. */
    private void assembleWaitingFinals(TusRequestContext ctx, UploadInfo upload) {
        if (!config.offers(TusExtension.CONCATENATION_UNFINISHED)) {
            return;
        }
        try {
            for (UploadInfo waiting : ((ConcatenationSupport) config.store()).unfinishedFinalsOf(upload.id())) {
                tryAssembleFinal(ctx, waiting.id());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // the HEAD on the final retries assembly, so the upload is not lost
            LOG.log(System.Logger.Level.WARNING, "Assembling finals waiting on " + upload.id() + " failed", e);
        }
    }

    /**
     * Assembles an unfinished final if all its partials are complete. Takes the final's lock; the
     * caller may hold a partial's lock (partial before final, so no deadlock).
     *
     * @return the final's current state, or empty if it is gone or locked by someone else
     */
    private Optional<UploadInfo> tryAssembleFinal(TusRequestContext ctx, String finalId)
            throws IOException, InterruptedException {
        if (!config.offers(TusExtension.CONCATENATION_UNFINISHED)) {
            return Optional.empty();
        }
        if (!(config.store().find(finalId) instanceof UploadLookup.Found peek)
                || !(peek.upload().kind() instanceof UploadKind.Final peekKind)) {
            return Optional.empty();
        }
        if (peek.upload().isComplete()) {
            return Optional.of(peek.upload());
        }
        for (String partialId : peekKind.partialIds()) { // without locks: a partial being written is incomplete
            if (!(config.store().find(partialId) instanceof UploadLookup.Found partial) || !partial.upload().isComplete()) {
                return Optional.of(peek.upload());
            }
        }
        List<Runnable> events = startDeferringEvents(); // also when run on the assembly executor
        // lock order everywhere: partials (sorted), then the final; no request holds a final while
        // waiting for a partial, so this cannot deadlock
        List<UploadLock> locks = new ArrayList<>();
        try {
            for (String partialId : new java.util.TreeSet<>(peekKind.partialIds())) {
                Optional<UploadLock> partialLock = acquireWithoutInterrupting(partialId);
                if (partialLock.isEmpty()) {
                    return Optional.empty();
                }
                locks.add(partialLock.get());
            }
            Optional<UploadLock> finalLock = acquireWithoutInterrupting(finalId);
            if (finalLock.isEmpty()) {
                return Optional.empty();
            }
            locks.add(finalLock.get());
            if (!(config.store().find(finalId) instanceof UploadLookup.Found found)) {
                return Optional.empty();
            }
            UploadInfo fin = found.upload();
            if (fin.isComplete() || !(fin.kind() instanceof UploadKind.Final kind)) {
                return Optional.of(fin);
            }
            List<UploadInfo> partials = new ArrayList<>();
            for (String partialId : kind.partialIds()) {
                if (!(config.store().find(partialId) instanceof UploadLookup.Found partial) || !partial.upload().isComplete()) {
                    return Optional.of(fin); // not yet (or a partial was deleted: stays unfinished)
                }
                partials.add(partial.upload());
            }
            UploadInfo assembled = refreshExpiration(((ConcatenationSupport) config.store()).assembleFinal(fin, partials));
            notifyListeners(l -> l.onCompleted(ctx, assembled));
            return Optional.of(assembled);
        } finally {
            for (int i = locks.size() - 1; i >= 0; i--) {
                locks.get(i).close();
            }
            runDeferredEvents(events);
        }
    }

    static boolean isExpired(UploadInfo upload, Instant now) {
        return !upload.isComplete() && upload.expiresAt().filter(expiry -> !expiry.isAfter(now)).isPresent();
    }

    /** E-02: recompute the expiry after progress; completed uploads lose it (E-01). */
    private UploadInfo refreshExpiration(UploadInfo upload) throws IOException {
        if (!config.offers(TusExtension.EXPIRATION)) {
            return upload;
        }
        Optional<Instant> next = upload.isComplete()
                ? Optional.empty()
                : config.expirationPolicy().expiresAt(upload, config.clock().instant());
        if (next.equals(upload.expiresAt())) {
            return upload;
        }
        return ((ExpirationSupport) config.store()).updateExpiration(upload, next);
    }

    private static void addExpires(TusResponse.Builder response, UploadInfo upload) {
        if (!upload.isComplete()) {
            upload.expiresAt().ifPresent(e -> response.header(UPLOAD_EXPIRES, IMF_FIXDATE.format(e)));
        }
    }

    private void authorize(TusRequestContext ctx, TusOperation operation, UploadInfo upload) {
        for (TusInterceptor interceptor : config.interceptors()) {
            interceptor.authorize(ctx, operation, upload);
        }
    }

    /** For a client taking over the upload: asks the current holder (e.g. a stalled PATCH) to let go. */
    private UploadLock acquire(String uploadId, Runnable onReleaseRequested) throws InterruptedException {
        return config.locker().acquire(uploadId, config.lockTimeout(), true, onReleaseRequested)
                .orElseThrow(() -> lockTimeout("Upload is locked by another request"));
    }

    /** As tusd: 500, which clients retry; the holder did not let go within {@code lockTimeout}. */
    private static TusRejectException lockTimeout(String message) {
        return new TusRejectException(500, message + " (lock timeout)");
    }

    /** For the server's own work: waits for the holder, never interrupts an upload in progress. */
    private Optional<UploadLock> acquireWithoutInterrupting(String uploadId) throws InterruptedException {
        return config.locker().acquire(uploadId, config.lockTimeout(), false, () -> { });
    }

    private UploadMetadata parseMetadata(TusHeaders headers) {
        Optional<String> raw = HeaderParsing.single(headers, UPLOAD_METADATA);
        if (raw.isEmpty() || raw.get().isBlank()) {
            return UploadMetadata.empty(); // a blank header (some clients and proxies send one) means none
        }
        if (raw.get().length() > config.maxMetadataLength()) {
            throw badRequest("Upload-Metadata exceeds " + config.maxMetadataLength() + " characters"); // CR-10
        }
        try {
            return UploadMetadata.parse(raw.get()); // CR-09
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
    }

    /** With a known length, any bytes; with an unknown length, only an offset+octet-stream body. */
    private static boolean hasBody(TusHeaders headers, UploadBody body) {
        OptionalLong contentLength = body.contentLength();
        return contentLength.isPresent() ? contentLength.getAsLong() > 0 : HeaderParsing.isOffsetOctetStream(headers);
    }

    private static long writeLimit(OptionalLong length, long offset, OptionalLong maxSize) {
        if (length.isPresent()) {
            return length.getAsLong() - offset;
        }
        if (maxSize.isPresent()) {
            return Math.max(0, maxSize.getAsLong() - offset); // P-09
        }
        return Long.MAX_VALUE;
    }

    private static void rejectIfBodyTooLarge(UploadBody body, long limit) {
        OptionalLong contentLength = body.contentLength();
        if (contentLength.isPresent() && contentLength.getAsLong() > limit) {
            throw new TusRejectException(413, "Request body exceeds the upload length or size limit");
        }
    }

    private static void checkSize(long length, OptionalLong maxSize) {
        if (maxSize.isPresent() && length > maxSize.getAsLong()) {
            throw new TusRejectException(413, "Upload length exceeds the maximum of " + maxSize.getAsLong());
        }
    }

    private static void validateId(String id) {
        boolean valid = id != null && !id.isEmpty() && id.length() <= 255 && !id.equals(".") && !id.equals("..")
                && id.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~');
        if (!valid) {
            throw new IllegalStateException("UploadIdGenerator returned an invalid id: '" + id
                    + "' (1-255 characters of A-Z a-z 0-9 - . _ ~)");
        }
    }

    private static TusRejectException unsupportedMediaType() {
        return new TusRejectException(415, "Content-Type must be application/offset+octet-stream");
    }

    private static TusResponse methodNotAllowed(String allow) {
        return TusResponse.status(405).header(ALLOW, allow).body("Method not allowed").build();
    }

    private void notifyListeners(Consumer<UploadListener> event) {
        List<Runnable> deferred = DEFERRED_EVENTS.get();
        if (deferred != null) {
            deferred.add(() -> dispatch(event));
        } else {
            dispatch(event);
        }
    }

    private void dispatch(Consumer<UploadListener> event) {
        for (UploadListener listener : config.listeners()) {
            try {
                event.accept(listener);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "UploadListener " + listener + " failed", e);
            }
        }
    }

    // ---------------------------------------------------------------- responses

    private static TusResponse fromRejection(TusRejectException e) {
        TusResponse.Builder response = TusResponse.status(e.status()).body(e.getMessage() == null ? "" : e.getMessage());
        for (String name : e.headers().names()) {
            if (ResponseView.isProtocolHeader(name)) {
                LOG.log(System.Logger.Level.WARNING, "Ignoring protocol header {0} on a TusRejectException", name);
                continue;
            }
            e.headers().all(name).forEach(value -> response.addHeader(name, value));
        }
        return response.build();
    }

    /** Responses produced by customizations must not fake protocol state. */
    private static TusResponse withoutProtocolHeaders(TusResponse response, String source) {
        TusHeaders.Builder headers = response.headers().toBuilder();
        for (String name : response.headers().names()) {
            if (ResponseView.isProtocolHeader(name)) {
                LOG.log(System.Logger.Level.WARNING, "Ignoring protocol header {0} from {1}", name, source);
                headers.remove(name);
            }
        }
        return new TusResponse(response.status(), headers.build(), response.body());
    }

    private TusResponse mapException(TusRequestContext ctx, Throwable error) {
        for (ExceptionMapper mapper : config.exceptionMappers()) {
            try {
                Optional<TusResponse> mapped = mapper.map(ctx, error);
                if (mapped.isPresent()) {
                    if (mapped.get().status() < 400) {
                        // a failed operation must not look successful (e.g. 204 without Upload-Offset)
                        LOG.log(System.Logger.Level.ERROR, "ExceptionMapper " + mapper + " returned status "
                                + mapped.get().status() + " for a failure; answering 500", error);
                        break;
                    }
                    return withoutProtocolHeaders(mapped.get(), "ExceptionMapper " + mapper);
                }
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "ExceptionMapper " + mapper + " failed", e);
            }
        }
        LOG.log(System.Logger.Level.ERROR, "Unhandled error for " + ctx.method() + " " + ctx.uri() + " (request "
                + ctx.attributes().get(com.emtdev.tus.core.context.TusAttributes.REQUEST_ID).orElse("?") + ")", error);
        return TusResponse.status(500).body("Internal server error").build();
    }

    /** G-03 and guarded customizers, applied to every response, errors included. */
    private TusResponse finish(TusRequestContext ctx, TusResponse response) {
        TusResponse.Builder builder = response.toBuilder().header(TUS_RESUMABLE, TusServer.PROTOCOL_VERSION);
        if (response.status() == 412) {
            builder.header(TUS_VERSION, TusServer.PROTOCOL_VERSION); // G-01
        }
        if (config.requestIdHeader() != null) {
            ctx.attributes().get(com.emtdev.tus.core.context.TusAttributes.REQUEST_ID)
                    .ifPresent(id -> builder.header(config.requestIdHeader(), id));
        }
        ResponseView view = new ResponseView(builder.build());
        for (ResponseCustomizer customizer : config.responseCustomizers()) {
            try {
                customizer.customize(ctx, view);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "ResponseCustomizer " + customizer + " failed", e);
            }
        }
        boolean head = ctx.method().equals("HEAD") || ctx.originalMethod().equals("HEAD");
        boolean bodyAllowed = !head && view.status() != 204 && view.status() != 304; // H-08
        return view.toResponse(bodyAllowed);
    }
}
