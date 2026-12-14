# tus for Java: Netty and Spring Boot

<img alt="tus logo" src="https://github.com/tus/tus.io/blob/main/assets/img/tus1.png?raw=true" width="25%" align="right" />

A server for the [tus resumable upload protocol](https://tus.io/protocols/resumable-upload) **1.0.0**, with
**every extension** of the protocol. A framework-agnostic core does all protocol work; thin adapters plug it
into **Netty** (one handler in your pipeline) or **Spring Boot** (one annotation).

- Java 21+, blocking I/O on virtual threads, bodies streamed with backpressure (no buffering of whole uploads)
- Every decision point is replaceable: URL layout, ids, authorization, hooks, limits, expiry, checksums, storage
- One contract test suite (`tus-tck`) that every store and every adapter must pass

> Status: `2.0.0-SNAPSHOT`, not released yet.

## Modules

| Module | Published | What it is |
|---|---|---|
| `tus-netty-adapter` | yes | `TusNettyHandler`: put it into an existing Netty pipeline, it serves tus on its path |
| `tus-spring-boot-starter` | yes | `@EnableTusServer` for Spring MVC: controller, `TusServerConfigurer`, `tus.*` properties |
| `tus-core` | yes (dependency) | Protocol engine and extension points, no third-party dependencies |
| `tus-store-file` | yes (dependency) | Stores uploads in a directory |
| `tus-store-s3` | yes | Stores uploads in Amazon S3 or an S3-compatible service (multipart uploads) |
| `tus-store-gcs` | yes | Stores uploads in Google Cloud Storage (chunk objects joined with compose) |
| `tus-store-azure` | yes | Stores uploads in Azure Blob Storage (block blobs) |
| `tus-tck` | test kit | Contract tests for store and adapter authors |
| `tus-example-netty` | no | Standalone Netty server, runnable; `advanced.AdvancedNettyServer` uses every customization point |
| `tus-example-spring` | no | Spring Boot application, with a browser demo page at `/`; profile `advanced` uses every customization point |
| `tus-example-customizations` | no | One implementation of every customization point, shared by both advanced examples |
| `tus-e2e` | no | End-to-end tests with the official tus-js-client (Node), not a Maven module |

## Spring Boot

Add the starter and the store you want (`tus-store-file` or `tus-store-s3`):

```xml
<dependency>
    <groupId>com.emtdev.tus</groupId>
    <artifactId>tus-spring-boot-starter</artifactId>
    <version>2.0.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>com.emtdev.tus</groupId>
    <artifactId>tus-store-file</artifactId>
    <version>2.0.0-SNAPSHOT</version>
</dependency>
```

Enable it, and say where uploads go. The store is mandatory and created in code by your
`TusServerConfigurer`, with the store's own settings; the starter has no storage defaults:

```java
@SpringBootApplication
@EnableTusServer
public class Application {
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}

@Component
class UploadsConfigurer extends TusServerConfigurer {

    @Value("${uploads.directory}")
    Path directory;

    @Override
    public UploadStore uploadStore() throws IOException {
        return new FileUploadStore(directory);
        // or: S3UploadStore.builder(s3Client, "my-bucket").prefix("uploads/").maxUploadSize(10L << 30).build()
    }

    @Override
    public void configure(TusServer.Builder builder) {   // optional, runs last
        builder.addListener(new UploadListener() {
            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) { /* process the file */ }
        });
    }
}
```

Exactly one configurer is allowed; without one the application fails at startup with a message saying so.
The starter on the classpath alone does nothing: `@EnableTusServer` switches the auto-configuration on.

`tus.*` properties set the protocol side (your IDE completes them from the generated metadata):

```yaml
tus:
  path: /files                 # below server.servlet.context-path
  max-size: 10GB               # advertised as Tus-Max-Size
  expiration:
    after: 24h                 # incomplete uploads expire 24h after their last write
    sweep-interval: 1m
  lock-timeout: 20s             # then 500, which clients retry
  disabled-extensions: [termination]
  downloads: true              # GET on an upload URL serves the complete file
  shutdown-timeout: 10s        # graceful shutdown, see below
  progress-interval: 1s        # UploadListener.onTransfer while a write runs
  request-id-header: X-Request-ID
  body:
    idle-timeout: 30s
```

On shutdown the starter calls `TusServer.shutdown(...)` before the web server's own graceful shutdown, so
long uploads do not hold the application up: they keep what they stored and answer `503`, which clients
retry.

**More customization:** `TusInterceptor`, `UploadListener`, `ResponseCustomizer`, `ExceptionMapper`,
`TusObserver`, `UploadIdGenerator`, `UploadLocker` and `UploadUrlResolver` beans are picked up automatically, before the
configurer's `configure` runs. For full control declare your own `TusServer` bean instead of a configurer:
then neither a configurer nor `tus.*` server settings are used. `TusController`, `TusExpirationSweeper` and
`TusGracefulShutdown` back off the same way when you declare your own.

## Netty

`TusNettyHandler` is the whole adapter. Add it after your HTTP codec; it serves the tus base path and passes
every other request on to your handlers unchanged.

```java
TusServer tus = TusServer.builder(new FileUploadStore(Path.of("uploads"))).build();
TusNettyHandler.Settings settings = TusNettyHandler.settings(tus).build(); // once, shared

@Override
protected void initChannel(SocketChannel channel) {
    channel.pipeline()
           .addLast(new HttpServerCodec())
           .addLast(new TusNettyHandler(settings))   // a new handler per channel
           .addLast(new MyApplicationHandler());     // everything outside /files
}
```

`Settings` covers the path filter, the executor (default: a virtual thread per request), backpressure
watermarks, the body idle timeout, and how much of an unread body is drained after an early response.
`TusNettyHandler.CHANNEL` and `HTTP_REQUEST` expose Netty objects to customization points. Do not put an
`HttpObjectAggregator` in front of it: bodies are streamed.

The handler only times out stalled bodies. Connection-level timeouts are the pipeline's job, so add them in
front of the codec, as for any Netty HTTP server: an idle connection that never sends a request, or a client
that trickles its headers, is not the handler's to see.

```java
channel.pipeline()
       .addLast(new IdleStateHandler(0, 0, 120, TimeUnit.SECONDS)) // plus a handler closing on IdleStateEvent
       .addLast(new HttpServerCodec())
       .addLast(new TusNettyHandler(settings));
```

Call `tus.shutdown(Duration.ofSeconds(10))` before closing the event loops: running uploads keep what they
stored and answer `503`, so clients retry instead of seeing a reset.

`tus-example-netty` wraps this into a runnable server:
`--port=1080 --dir=uploads --base-path=/files --max-size=... --expire-after=PT24H` (or `TUS_*` environment variables).

## Without a framework

```java
TusServer server = TusServer.builder(new FileUploadStore(Path.of("uploads")))
        .urlResolver(new PathUploadUrlResolver("/files"))
        .sizeLimit(SizeLimitPolicy.fixed(10L << 30))
        .expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(24)))
        .addInterceptor(myAuthorization)
        .build();

TusResponse response = server.handle(request); // TusRequest from your HTTP layer
```

Customization points: `UploadUrlResolver`, `UploadIdGenerator`, `TusInterceptor` (authentication,
authorization, short-circuit), `UploadListener` (lifecycle hooks; `beforeCreate` can amend or reject),
`ExpirationPolicy`, `SizeLimitPolicy`, `ChecksumAlgorithm`, `ResponseCustomizer`, `ExceptionMapper`,
`MethodOverridePolicy`, `DownloadPolicy`, `TusObserver`, `UploadLocker`, `UploadStore`, `Clock`. Each sees the request read-only; guardrails keep customizations from
breaking the protocol (protocol headers cannot be overwritten, ids must be URL-safe, and so on).

**Upload URLs.** `Location` is relative by default (`/files/<id>`), which works behind any proxy that keeps
the path. For absolute URLs, `PathUploadUrlResolver.publicBaseUrl("https://uploads.example.com")` uses a fixed
public origin (also when a proxy adds a path prefix), and `absolute(trustProxyHeaders)` builds them per
request from the connection's scheme, which both adapters report, and the `Host` header, or from validated
`Forwarded` / `X-Forwarded-*` headers when a trusted proxy sets them.

**Method override.** `X-HTTP-Method-Override` serves clients that cannot send PATCH or DELETE. By default
only a POST may become PATCH or DELETE; an override on any other method is ignored, so for example a HEAD
carrying `DELETE` cannot terminate an upload or slip past method-based firewall rules.
`MethodOverridePolicy.disabled()` turns it off; `any()` follows the protocol text literally.

**HEAD and locks.** By default a `HEAD` takes no lock: it answers at once with the stored offset and never
interrupts an upload that is being written. When a connection drops, the server may not notice right away,
and the old `PATCH` can still hold the upload; the offset a `HEAD` reports can then be slightly behind. The
client's next `PATCH` stops the old request, gets `409` because the offset moved, asks again with `HEAD`
and continues from the right place: one extra round trip, no data lost. `lockOnHead(true)` (Spring:
`tus.lock-on-head=true`) makes every `HEAD` take the lock and stop a running write first, as tusd does: the
offset is exact on the first try, but any `HEAD` (another tab, a monitoring probe) interrupts an active
upload. Choose by which costs you more.

**Metadata.** `Upload-Metadata` is parsed strictly: a malformed pair is rejected with `400` instead of being
dropped. A blank header counts as no metadata.

**Shutdown.** `server.shutdown(timeout)` answers new requests with `503`, asks running writes to stop (they
commit what arrived and answer `503`, which clients retry), and waits for requests in flight.

**Progress and stopping uploads.** `UploadListener.onTransfer` runs every `progressInterval(...)` (default
1 s) while a request writes, on the request thread. The `UploadTransfer` it gets can `stop(status, message,
terminate)` the request, for a quota or a virus found while streaming; with `terminate` the upload is removed.
The other listener events run after the upload's lock is released, before the response is sent.

**Observation.** A `TusObserver` sees every finished request: its `TusOperation`, status, bytes received and
duration, for metrics or access logs; upload lifecycle events come from `UploadListener`. Every request has
an id (`TusAttributes.REQUEST_ID`): a safe `X-Request-ID` value from the client, or a generated one. It is
echoed in the response and in error logs; `requestIdHeader(...)` changes the header.

**Downloads.** `downloads(DownloadPolicy.safeDefaults())` serves complete uploads with `GET` on their URL (not
part of tus; off by default; the store must implement `DownloadSupport`), with single `Range` requests. The
default policy follows tusd: `Content-Type` comes from the `filetype` metadata, only types browsers render
safely (plain text, images, audio, video) are shown `inline`, everything else, HTML and SVG included, is sent
as an `attachment`, with `X-Content-Type-Options: nosniff`, so uploaded files cannot run scripts on your
origin. Authorize downloads in `TusInterceptor.authorize(context, DOWNLOAD, upload)`; a `GET` needs no
`Tus-Resumable` header, so browsers can follow the link.

## Customization reference

Every decision point is an interface with a default. Each one sees the request read-only
(`TusRequestContext`: method, URI, headers, scheme, remote address) plus typed `Attributes` that
customizations share within a request. The advanced examples implement all of them (classes in
`tus-example-customizations`).

| Point | Builder method | Decides | Advanced example |
|---|---|---|---|
| `UploadUrlResolver` | `urlResolver` | Which URL creates uploads, how an id maps to a URL (`Location`) and back | `SignedUrlResolver`: HMAC-signed upload URLs, forged ones answer 404 |
| `UploadIdGenerator` | `idGenerator` | Ids of new uploads (must be URL-safe) | `UserScopedIdGenerator`: `<user>-<random>` |
| `TusInterceptor` | `addInterceptor` | `preHandle`: authenticate, short-circuit; `authorize`: may this request touch this upload | `ApiKeyInterceptor`: bearer API keys (401), owner-only access (403) |
| `UploadListener` | `addListener` | `beforeCreate` validates or amends metadata, or rejects; `onCreated`, `onProgress`, `onCompleted`, `onTerminated`, `onExpired`; `onTransfer` during writes, can stop them | `OwnershipListener` (required filename, blocked types, owner stamp, event log), `QuotaListener` (stops uploads past a storage quota), `DiskSpaceGuard` |
| `SizeLimitPolicy` | `sizeLimit` | `Tus-Max-Size` and the limit per request | `PerUserSizeLimit` |
| `ExpirationPolicy` | `expirationPolicy` | When an incomplete upload expires | `KindBasedExpiration`: partials 1 h, others 24 h |
| `ChecksumAlgorithm` | `checksumAlgorithm`, `removeChecksumAlgorithm`, `trailerChecksumAlgorithms` | Algorithms for `Upload-Checksum` (header and trailer) | adds `sha384`, removes `md5` |
| `ResponseCustomizer` | `addResponseCustomizer` | Extra headers or body on every response (protocol headers are protected) | `SecurityHeaders` |
| `ExceptionMapper` | `addExceptionMapper` | Response for an unexpected exception (4xx/5xx only) | `StorageFullMapper`: `507` with `Retry-After` |
| `MethodOverridePolicy` | `methodOverride` | Which `X-HTTP-Method-Override` values are honoured | only POST→PATCH |
| `DownloadPolicy` | `downloads` | Enables `GET` downloads; `Content-Type` and `Content-Disposition` | `AttachmentOnlyDownloads` |
| `TusObserver` | `addObserver` | Sees every finished request (operation, status, bytes, duration) | `Metrics`: counters and an access log |
| `UploadLocker` | `locker` | Per-upload locking, also across instances | `TimedUploadLocker`: a decorator with lock metrics |
| `UploadStore` | `TusServer.builder(store)` | Where bytes and state live | `FileUploadStore` with permissions |
| `Clock` | `clock` | Time for creation dates and expiration | system UTC (a fixed clock in tests) |
| `Executor` | `assemblyExecutor` | Where unfinished concatenated uploads are assembled | virtual threads |
| settings | `progressInterval`, `requestIdHeader`, `lockTimeout`, `lockOnHead`, `maxMetadataLength`, `disable(...)` | | all set |

Adapters add their own: Netty's `TusNettyHandler.Settings` (path filter, executor, watermarks, body
idle timeout, drain after early responses); Spring's beans, `tus.*` properties, and replaceable
`TusController`, `TusExpirationSweeper` and `TusGracefulShutdown` beans.

## Advanced examples

Both use every customization point above with the same classes, and both pass the same HTTP checks
(`AdvancedExampleContract`). Demo API keys: `alice-key` (64 MiB per upload, 256 MiB quota) and
`bob-key` (1 MiB per upload, 1.5 KiB quota).

- **Netty:** `com.emtdev.tus.examples.netty.advanced.AdvancedNettyServer` builds its own pipeline:
  `IdleStateHandler` → `HttpServerCodec` → `CorsHandler` → `TusNettyHandler` → the application's own routes
  (`GET /admin/metrics`), with an expiration sweep and a graceful shutdown.
- **Spring Boot:** `--spring.profiles.active=advanced` (`application-advanced.yml`). The pluggable parts are
  beans in `AdvancedTusConfiguration`, builder-only settings go through its `TusServerConfigurer`, and a
  `TusController` bean replaces the starter's. `GET /admin/metrics` is an ordinary `@RestController`.

```bash
curl -i -X POST localhost:8080/files -H 'Tus-Resumable: 1.0.0' -H 'Authorization: Bearer alice-key' \
     -H 'Upload-Length: 5' -H "Upload-Metadata: filename $(printf a.txt | base64)"
```

Replace the URL secret (`uploads.url-secret`, or the constant in `AdvancedNettyServer`) and the demo API keys
before using any of this outside a demo.

## Extension support

The core implements every extension. Some need help from the store: a store opts in by implementing the
matching `*Support` interface, and the server advertises exactly what both sides support (minus what you
disable). Extensions marked *core* work with every store.

| Extension | Needs from the store | File store | S3 store | GCS store | Azure store | In-memory store ¹ |
|---|---|:---:|:---:|:---:|:---:|:---:|
| `creation` | *core* | ✅ | ✅ | ✅ | ✅ | ✅ |
| `creation-with-upload` | *core* | ✅ | ✅ | ✅ | ✅ | ✅ |
| `creation-defer-length` | `DeferredLengthSupport` | ✅ | ✅ ² | ✅ | ✅ ³ | ✅ |
| `expiration` | `ExpirationSupport` + an `ExpirationPolicy` | ✅ | ✅ | ✅ | ✅ | ✅ |
| `checksum` (sha1, md5, sha256, sha512, crc32) | *core* (`WriteSession.abort`) | ✅ | ✅ | ✅ | ✅ | ✅ |
| `checksum-trailer` | *core*, plus an adapter that delivers HTTP trailers | ✅ | ✅ | ✅ | ✅ | ✅ |
| `termination` | `TerminationSupport` | ✅ | ✅ | ✅ | ✅ | ✅ |
| `concatenation` | `ConcatenationSupport` | ✅ | ✅ | ✅ | ✅ | ✅ |
| `concatenation-unfinished` | `ConcatenationSupport.supportsUnfinishedPartials()` | ✅ | ✅ | ✅ | ✅ | ✅ |

¹ For tests and demos only, see below.
² Deferred uploads are limited by the part size unless `maxUploadSize` is set, see the S3 notes.
³ Deferred uploads are limited to about `blockSize × 50,000` unless `maxUploadSize` is set, see the Azure notes.

A new store gets a column here, checked only for what passes the TCK (see [Writing a store](#writing-a-store)).

## Store notes

Every store documents where it deviates from "just works": limits, costs, and conditions it needs. A store
that behaves specially in some case must list it here.

### File store (`tus-store-file`)

- **Layout:** per upload `<id>.bin` (bytes), `<id>.info` (state), `<id>.gone` (tombstone),
  `<id>.awaiting/` (markers for unfinished finals). Override the `*Path` methods to change it, e.g. to shard
  directories.
- **Durability:** with `syncOnCommit` (default) data is forced to disk before the offset moves, so a crash
  never reports unstored bytes. Turning it off is faster, but a power loss can lose acknowledged bytes; the
  next lookup then lowers the offset to what the data file really holds, so the client resends the rest.
  Bytes written past the committed offset (an aborted or crashed write) are cut away on the next write.
  When the disk fails in the middle of a request, the bytes already written are kept. With
  `syncDirectories` (default on) directory entries are forced too, so renames, new files and tombstones
  survive a power loss (one extra fsync per commit; platforms that cannot sync directories, such as Windows,
  log one warning and go on).
- **Configuration:** `FileUploadStore.builder(dir).syncOnCommit(..).syncDirectories(..).filePermissions(..)
  .directoryPermissions(..).staleTempFileAge(..).build()`; the plain constructors remain. Permissions are set
  exactly (not filtered by the umask) on everything the store creates, and ignored without POSIX support.
- **Leftovers:** a crash between writing and renaming a state file leaves `<id>.info.tmp`; it is overwritten
  by the next write, removed on termination, and deleted at start once older than `staleTempFileAge`
  (default 1 h, base directory only; call `removeStaleTempFiles(Duration)` for custom layouts). A directory
  deleted at runtime is recreated on the next write; the uploads that were in it answer `404`.
- **Filesystem requirements:** atomic rename (`ATOMIC_MOVE`) for state files. Network filesystems without
  atomic rename fail. Upload size is limited only by the filesystem.
- **Several server instances or JVMs on one directory:** set `new FileUploadLocker(dir)` as the server's
  `UploadLocker` (the default locker only coordinates requests within one JVM). It holds an OS file lock on
  `<id>.lock`, which the OS releases when a process dies, so no lock goes stale. A resuming client's release
  request reaches the holder through `<id>.stop`, checked every 250 ms (`releaseCheckInterval`). The file
  system must support file locks across all hosts (NFSv4, or NFS with lockd; many FUSE and SMB mounts do
  not), and NFS attribute caching can delay release requests. Use `deleteLockFiles(false)` on Windows and
  close the locker on shutdown. Tested between JVMs on one host, not on NFS.
- **Tombstones:** every terminated or expired upload leaves an empty `<id>.gone` file, so the server can
  answer `410`. `removeTombstonesOlderThan(Duration)` deletes old ones; those ids then answer `404`.
- **Downloads:** complete uploads are served from `<id>.bin`, with ranges.
- **Expiration sweep** reads every `.info` file in the directory, so its cost grows with the number of uploads.
- **Concatenation copies:** a final upload is a new file holding a copy of its partials, which stay as
  they are (complete partials never expire). Delete partials you no longer need.

### S3 store (`tus-store-s3`)

```java
S3UploadStore store = S3UploadStore.builder(s3Client, "my-bucket")
        .prefix("uploads/")
        .partSize(8 * 1024 * 1024)      // default 8 MiB, minimum 5 MiB
        .maxUploadSize(10L << 30)       // for deferred-length uploads, usually your Tus-Max-Size
        .build();
```

- **Layout:** the finished file is `<prefix><id>`; state lives under `<prefix>.tus/`: `<id>.info`,
  `<id>.part.<random>` (tail), `<id>.gone` (tombstone), `<partial>.awaiting/<final>` (markers). Override the
  `*Key` methods to change it.
- **Memory:** bytes are buffered in memory up to one part before they go to S3, so every active write holds
  up to one part (8 MiB by default; 100 concurrent uploads ≈ 800 MB). The buffer grows with the bytes
  actually received, so small requests stay small. Parts never exceed `maxPartSize` (default 1 GiB), and
  uploads larger than S3's 5 TiB are refused at creation. Set a `SizeLimitPolicy` on the server to refuse
  oversized uploads with `413` before any byte arrives. Nothing touches the local disk.
- **Uploads smaller than one part never use multipart:** their bytes wait as a tail object and become the
  final object with a single PUT when the upload completes.
- **Requests per PATCH:** 2 reads of the state (before and under the lock), then the tail object and the
  state are rewritten (2 PUTs) and the previous tail deleted, plus one `UploadPart` per full part; with a
  sliding expiration one more PUT of the state. A PATCH after an earlier one also reads the previous tail:
  typically 7 requests (5 for the first PATCH). Within a request the store reuses the state it just read or
  wrote instead of reading it again (`stateReuseWindow`, default 10 s; `Duration.ZERO` turns it off). Many
  tiny PATCH requests are still expensive; prefer large chunks.
- **Completing or terminating** an upload lists `<id>.part.*` once and deletes every tail, including ones
  left by a crash between writing the state and deleting the previous tail. Terminating or assembling a
  final also removes its `<partial>.awaiting/<final>` markers.
- **Part limits:** S3 allows 10,000 parts of at least 5 MiB (except the last) and objects up to 5 TiB. With a
  known `Upload-Length` the part size grows automatically. With a **deferred length** the total is unknown, so
  parts are sized from `maxUploadSize`; without it a deferred upload is limited to about
  `partSize × 10,000` (≈ 78 GiB at 8 MiB) and fails beyond that. Once the length is declared, the remaining
  bytes are spread over the parts still available.
- **Checksum mismatch:** parts already sent during the rejected request stay in S3 unrecorded until the
  next write overwrites those part numbers or the upload completes.
- **Failures:** when S3 fails in the middle of a request, the parts already uploaded are kept. Completion is
  recorded before the multipart upload is completed, so a crash in between is finished by the next lookup
  instead of leaving the upload stuck.
- **Concatenation:** copied inside S3 (`UploadPartCopy`, no traffic through the server) when every partial
  except the last is at least 5 MiB; otherwise the partials are streamed through the server. Partials are
  kept.
- **Conditional writes** (`conditionalWrites`, default on): `If-None-Match: *` claims ids atomically, and
  every state overwrite carries `If-Match` with the ETag it was read as. If two instances write the same
  upload (a missing or broken distributed `UploadLocker`), the later one fails with
  `S3UploadStore.StateConflictException` and drops its tail and new multipart upload instead of
  overwriting the other's part list. Parts and single-PUT final objects are not protected that way. For
  services without conditional writes call `conditionalWrites(false)` (then racy across instances).
  S3-compatible services usually need path-style access on the client.
- **Operations:** add a bucket lifecycle rule that aborts incomplete multipart uploads after a few days, to
  collect parts orphaned by crashes. Several server instances need a distributed `UploadLocker`.
  Tombstones (`.gone`) are never deleted.
- **Expiration sweep:** lists `<prefix>.tus/` (markers folded away) and reads a state object only if its
  ETag changed since this instance last saw it, or it has expired (`stateSummaryCacheSize`, default 10,000
  entries; 0 turns it off). The listing still grows with the number of uploads, complete ones included.
- `S3ObjectCustomizer` sets content type, storage class, encryption or tags on the final object.
  `S3ObjectCustomizer.fromTusMetadata()` (opt-in) sets `Content-Type` from `filetype` (valid media types
  only) and copies `Upload-Metadata` into S3 user metadata: keys lower-cased, invalid name characters → `_`,
  non-ASCII value characters → `?`, entries beyond S3's 2 KB limit left out. Combine customizers with
  `andThen`.
- **Downloads:** served with ranged `GetObject` on the finished file.
- Tested against S3Mock in Docker; set `TUS_S3_ENDPOINT` (and `TUS_S3_BUCKET`, `TUS_S3_REGION`) to run the
  same tests against real S3 or MinIO.

### GCS store (`tus-store-gcs`)

```java
GcsUploadStore store = GcsUploadStore.builder(StorageOptions.getDefaultInstance().getService(), "my-bucket")
        .prefix("uploads/")
        .chunkSize(8 * 1024 * 1024)     // default 8 MiB
        .objectCustomizer(GcsObjectCustomizer.fromTusMetadata())
        .build();
```

- **Layout:** the finished file is `<prefix><id>`; state lives under `<prefix>.tus/`: `<id>.info` (state object),
  `chunks/<id>/<random>` (chunk objects), `<id>.gone` (tombstone), `<partial>.awaiting/<final>` (markers).
  Override the `*Name` methods to change it.
- **State object:** the state is kept as custom metadata of an empty object, so a lookup is one metadata request
  and the expiration sweep needs only the listing. A state above `inlineStateLimit` (default 7 KiB, below GCS's
  8 KiB metadata limit; e.g. long `Upload-Metadata`) moves into the object's content and costs one more read per
  lookup.
- **Memory:** every active write buffers up to one chunk (`chunkSize`, default 8 MiB; 100 concurrent uploads ≈
  800 MB). The buffer grows with the bytes actually received. Each full chunk is uploaded at once as its own
  object with a single request; nothing touches the local disk.
- **Compose:** chunk objects are joined with GCS `compose` (no bytes through the server). GCS allows 32 sources
  per compose, so once more than `maxSegments` (default 32) chunks are recorded, a commit composes them into one
  (in a tree of 32-way composes when one request brought many chunks); completing an upload is then a single
  compose. An upload that completes within its first PATCH is written with one upload and no chunk. Chunks
  (and orphans) are deleted when the upload completes. Objects are limited to 5 TiB; larger uploads are refused
  at creation. Unlike S3 there is no minimum part size and no part count limit.
- **Requests per PATCH:** 2 state reads (before and under the lock), one upload per chunk, one state write, plus
  one more state write with a sliding expiration: typically 5 requests. Every ~32 commits one compose and one
  batch delete are added; the completing PATCH adds a compose, a listing and a batch delete.
- **Write rate:** GCS allows about one write per second to the same object name, and each PATCH writes the state
  object once (twice with a sliding expiration). Many tiny PATCH requests in quick succession are throttled (the
  client retries with backoff); prefer large chunks.
- **Failures:** chunks are recorded only at commit. A checksum mismatch deletes the chunks of the rejected
  request; a crash between uploading a chunk and writing the state leaves an unrecorded chunk that is never
  counted. When GCS fails in the middle of a request, the chunks already stored are kept and the offset reports
  them. A crash after composing the final object but before recording it is repaired by the client's resend.
- **Conditional writes** (`conditionalWrites`, default on): `ifGenerationMatch=0` claims ids atomically, and every
  state overwrite carries `ifGenerationMatch` with the generation it was read as. If two instances write the same
  upload (a missing or broken distributed `UploadLocker`), the later one fails with
  `GcsUploadStore.StateConflictException` and deletes its own chunks. Compose pins the generations of recorded
  chunks. The final object is not protected that way.
- **Soft delete / versioning:** buckets have soft delete on by default (7 days), so every deleted chunk and every
  overwritten state object is retained and billed for that period. Disable soft delete (or keep it short) on the
  bucket holding uploads.
- **Storage class:** compose needs all sources in one storage class. Keep chunks in the bucket's default class
  (`GcsObjectCustomizer` distinguishes chunks from the finished file); move finished files to colder classes with
  a lifecycle rule rather than writing chunks there (early-deletion fees).
- **Operations:** several server instances need a distributed `UploadLocker`. Tombstones (`.gone`) are never
  deleted. A crash right after an upload is recorded as complete can leave chunk objects under
  `<prefix>.tus/chunks/<id>/` until the upload is terminated; a lifecycle rule on that prefix is safe only with an
  age longer than your expiration period.
- **Expiration sweep:** lists `<prefix>.tus/` and decodes the state from the listing; no state object is read
  unless it expired and its state lives in the content. The listing still grows with the number of uploads,
  complete ones included.
- `GcsObjectCustomizer` sets content type, metadata or other attributes on the final object and chunks.
  `GcsObjectCustomizer.fromTusMetadata()` (opt-in) sets the content type from `filetype` (valid media types only)
  and copies `Upload-Metadata` into custom metadata: keys lower-cased, invalid name characters → `_`, control
  characters in values → `?`, entries beyond GCS's 8 KiB limit left out. Combine with `andThen`.
- **Downloads:** served with ranged reads on the finished file.
- **Concatenation:** composed inside GCS from the partials' finished files; partials are kept.
- Tested against fake-gcs-server in Docker (which ignores compose source generations and `cacheControl`); set
  `TUS_GCS_BUCKET` (application default credentials, optionally `TUS_GCS_PROJECT`) to run the same tests against
  real GCS, or `TUS_GCS_ENDPOINT` for another emulator.

### Azure store (`tus-store-azure`)

```java
AzureUploadStore store = AzureUploadStore.builder(containerClient)   // the container must exist
        .prefix("uploads/")
        .blockSize(8 * 1024 * 1024)     // default 8 MiB
        .maxUploadSize(10L << 30)       // for deferred-length uploads, usually your Tus-Max-Size
        .build();
```

- **Layout:** the finished file is the block blob `<prefix><id>`; state lives under `<prefix>.tus/`:
  `<id>.info` (tus state and block list), `<id>.gone` (tombstone), `<partial>.awaiting/<final>` (markers).
  Override the `*Name` methods to change it. Ids ending with a dot are refused (unsafe blob names).
- **Transport:** the module uses the JDK `HttpClient` transport (`azure-core-http-jdk-httpclient`) and excludes
  the SDK's Netty transport, so it never pulls in a second Netty version.
- **Memory:** bytes are buffered up to one block, then staged (`Put Block`), so every active write holds up to one
  block (8 MiB by default; 100 concurrent uploads ≈ 800 MB). The buffer grows with the bytes received. For a known
  length the block size grows so the upload fits in 50,000 blocks, never above `maxBlockSize` (default 1 GiB);
  uploads that cannot fit are refused at creation. Unlike S3 there is no minimum block size. Nothing touches the
  local disk.
- **Commit mode** (`commitMode`):
  - `EVERY_WRITE` (default): the block list is committed after every PATCH, so data of paused uploads is kept for
    as long as the blob exists. Incomplete uploads are visible as blobs under their final name, with the bytes so
    far and no customizer applied (`customizeIntermediateCommit` can mark them).
  - `ON_COMPLETION`: blocks stay uncommitted until the upload completes, so incomplete uploads stay invisible and
    every PATCH saves one request. But Azure discards uncommitted blocks when a blob sees no write for a week: an
    upload paused longer loses its data and completing it fails. Keep expiration below a week in this mode. A
    blob also holds at most 100,000 uncommitted blocks, aborted ones included.
- **Requests per PATCH:** 2 reads of the state (before and under the lock), one `Put Block` per block (at least
  one), the state write, `Put Block List` (`EVERY_WRITE`), and with a sliding expiration one more state write:
  typically 6 requests. When the previous PATCH ended in a block smaller than `mergeTailBelow` (default 1 MiB),
  that block is read back and merged into the next write, so the block count follows the upload's size rather
  than its number of PATCH requests: one ranged read more, and up to 1 MiB uploaded again. `ON_COMPLETION` never
  merges. State reuse (`stateReuseWindow`) works as in the S3 store.
- **Block limits:** Azure allows 50,000 committed blocks of up to 4000 MiB per blob. With a **deferred length**
  blocks are sized from `maxUploadSize`; without it a deferred upload is limited to about `blockSize × 50,000`
  (≈ 390 GiB at 8 MiB) and fails beyond that.
- **Durability and failures:** the state is written only after Azure acknowledged every block it lists, and
  before the block list is committed; a crash in between leaves staged blocks that the next commit includes.
  When Azure fails mid-request, the blocks already staged are kept and the offset says so. A failed intermediate
  `Put Block List` does not fail the PATCH; the next one retries. Completion is recorded before the final block
  list commit, and a crash in between is finished by the next lookup. Blocks of a checksum mismatch or an aborted
  write are never recorded; Azure discards them with the next block list commit (or after a week).
- **Conditional writes** (`conditionalWrites`, default on): `If-None-Match: *` claims ids atomically, and every
  state overwrite carries `If-Match`. If two instances write the same upload, the later one fails with
  `AzureUploadStore.StateConflictException` and its blocks are never recorded. `Put Block List` itself is not
  conditional, so several instances still need a distributed `UploadLocker`.
- **State size:** the block list is recorded per commit (about 25 bytes each) and read twice per PATCH; an upload
  sent in 10,000 PATCH requests carries a state of about 250 KB.
- **Concatenation:** copied inside Azure (`Put Block From URL`, no traffic through the server) in ranges of
  `maxCopyBlockSize` (default 100 MiB), authorized with a one-hour read SAS. That needs a container client with a
  shared key; with token credentials override `copySourceUrl` (e.g. a user delegation SAS) or the partials are
  streamed through the server. A refused copy falls back to streaming. Partials are kept.
- **Termination** deletes the data blob (with snapshots), the state and the markers, and leaves the tombstone.
  Tombstones (`.gone`) are never deleted. With soft delete or versioning on the account, deleted blobs are
  retained as configured there.
- **Expiration sweep:** lists `<prefix>.tus/` and reads a state blob only if its ETag changed since this instance
  last saw it, or it has expired (`stateSummaryCacheSize`, default 10,000). The listing still grows with the
  number of uploads, complete ones and tombstones included.
- `AzureBlobCustomizer` adjusts the commit of the finished blob: headers (content type), metadata, index tags,
  access tier (`AzureBlobCustomizer.accessTier(AccessTier.COOL)`), immutability, legal hold.
  `AzureBlobCustomizer.fromTusMetadata()` (opt-in) sets `Content-Type` from `filetype` (valid media types only)
  and copies `Upload-Metadata` into blob metadata: names lower-cased and made C# identifiers (invalid characters
  → `_`, leading digit → `_` prefix), non-ASCII value characters → `?`, entries without a value or beyond Azure's
  8 KiB limit left out. Combine customizers with `andThen`.
- **Downloads:** ranged reads of the finished blob in chunks of `downloadBlockSize` (default 4 MiB); a download
  fails if the blob changes meanwhile.
- Tested against Azurite in Docker, which does not enforce block limits, never discards uncommitted blocks, and
  serves server-side copies from itself; set `TUS_AZURE_CONNECTION_STRING` (and `TUS_AZURE_CONTAINER`) to run the
  same tests against a real storage account. Hierarchical-namespace (Data Lake) accounts are untested.

### In-memory store (`InMemoryUploadStore`, in `tus-core`)

- For tests, demos and the TCK. Every byte lives on the heap and everything is lost on restart.
- One upload is limited to 2 GB (byte arrays), and memory use is the sum of all uploads.

### Adapter notes

- **Netty:** HTTP/1.1 (`HttpServerCodec`); HTTP/2 is not supported yet. A response that leaves part of a body
  unread shuts the output down, drains the rest up to a limit and closes the connection, so clients see the
  status instead of a reset.
- **Spring Boot:** Spring MVC on a servlet container. On Tomcat the starter sets
  `continueResponseTiming=onRead` (no `100 Continue` before the request is validated) and allows the
  `Upload-Checksum` trailer; trailers are verified on Tomcat only. Because Tomcat sends `100 Continue` only on
  a blocking read, the first read of an `Expect: 100-continue` body blocks: a client that vanishes right
  after its headers is released by the container's read timeout instead of at once.

## CORS

CORS is the application's decision (origins, credentials, other endpoints), so the library does not set it.
It publishes the tus-specific header lists, which are easy to get wrong:

```java
registry.addMapping("/files/**")
        .allowedOrigins("https://app.example.com")
        .allowedMethods(TusHeaderNames.CORS_ALLOWED_METHODS.toArray(String[]::new))
        .allowedHeaders(TusHeaderNames.CORS_ALLOWED_HEADERS.toArray(String[]::new))
        .exposedHeaders(TusHeaderNames.CORS_EXPOSED_HEADERS.toArray(String[]::new));
```

Without the exposed headers, browsers hide `Location` and `Upload-Offset` from tus-js-client. The allowed
headers include `Authorization`, `X-Request-ID` and `X-Requested-With`, which tus clients commonly send.

With Netty, put Netty's `CorsHandler` in front of the tus handler:

```java
CorsConfig cors = CorsConfigBuilder.forOrigin("https://app.example.com")
        .allowedRequestMethods(TusHeaderNames.CORS_ALLOWED_METHODS.stream().map(HttpMethod::valueOf).toArray(HttpMethod[]::new))
        .allowedRequestHeaders(TusHeaderNames.CORS_ALLOWED_HEADERS.toArray(String[]::new))
        .exposeHeaders(TusHeaderNames.CORS_EXPOSED_HEADERS.toArray(String[]::new))
        .build();

channel.pipeline()
       .addLast(new HttpServerCodec())
       .addLast(new CorsHandler(cors))   // answers preflights, adds headers to tus responses
       .addLast(new TusNettyHandler(settings));
```

## Writing a store

Implement `UploadStore` and the `*Support` interfaces for the extensions you can back, then extend both
contract suites from `tus-tck` in your tests:

```java
class MyStoreTckTest {
    @Nested class Spi extends UploadStoreContract { /* createStore(), readCompleted() */ }
    @Nested class Protocol extends TusServerContract { /* same two methods */ }
}
```

`UploadStoreContract` checks the SPI (two-phase writes, abort, buffer ownership, every capability);
`TusServerContract` drives every extension end to end. Pick a `boundary()` that crosses your store's
internal unit. Then add a column to the table above and a section to the store notes.

Adapters have their own suite, `HttpAdapterContract`, which talks raw HTTP/1.1 over a socket.

## End-to-end tests with tus-js-client

`tus-e2e` drives both example servers with the official [tus-js-client](https://github.com/tus/tus-js-client),
each with the file store and with S3 (S3Mock in Docker), and checks every stored upload byte for byte:

```
mvn install -DskipTests
(cd tus-e2e && npm install)
tus-e2e/run.sh                  # netty-file netty-s3 spring-file spring-s3, or name one of them
```

Scenarios: one request with metadata; chunks of 1 MiB and of 6 MiB; data in the creation request; parallel
uploads (concatenation) with large partials, small partials and uneven boundaries; deferred length from a
stream; `X-HTTP-Method-Override`; pause and resume by URL; resume by fingerprint as the browser demo does; a
connection dropped mid-request with automatic retry and resume; termination; an empty file; refusal above
`Tus-Max-Size`; one 40 MiB request; five uploads at once. Needs JDK 21+, Node 20+ and Docker for the S3 runs.

The Spring example serves a small version of tus-js-client's browser demo at `/`: chunk size, parallel
uploads, pause and resume, and resuming a previous upload after a page reload.

## Building

```
mvn verify
```

Needs JDK 21 or newer. Runs about 300 tests, including both adapters over real sockets and Netty buffer-leak
detection in paranoid mode.
