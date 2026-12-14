package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusExtension;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;

/**
 * {@code tus.*} protocol settings of the {@code TusServer}. Storage is not configured here: the
 * application's {@link TusServerConfigurer} creates the store with its own settings. A
 * {@code TusServer} bean of your own replaces these settings, except the {@code body} ones, which
 * belong to the controller.
 *
 * <pre>
 * tus:
 *   path: /files
 *   max-size: 10GB
 *   expiration:
 *     after: 24h
 * </pre>
 */
@ConfigurationProperties("tus")
public class TusProperties {

    /** Base path of the tus endpoint, below the servlet context path. */
    private String path = "/files";

    /** Largest upload accepted, advertised as Tus-Max-Size. Unlimited when not set. */
    private DataSize maxSize;

    /** How long a request waits for an upload that another request is writing; then 500 (retried). */
    private Duration lockTimeout = Duration.ofSeconds(20);

    /** Whether HEAD asks a running PATCH to commit first, for an exact offset (tusd behaviour). */
    private boolean lockOnHead;

    /** Longest Upload-Metadata header accepted, in characters. */
    private int maxMetadataLength = 4096;

    /** Extensions to switch off even though they are supported. */
    private Set<TusExtension> disabledExtensions = EnumSet.noneOf(TusExtension.class);

    /** Serve complete uploads with GET (not part of tus), with safe Content-Type/Disposition rules. */
    private boolean downloads;

    /** How long a shutdown waits for running requests after asking uploads to stop. */
    private Duration shutdownTimeout = Duration.ofSeconds(10);

    /** How often listeners hear about running writes (UploadListener.onTransfer); 0 turns it off. */
    private Duration progressInterval = Duration.ofSeconds(1);

    /** Header carrying a correlation id, echoed in responses; empty to neither read nor echo one. */
    private String requestIdHeader = "X-Request-ID";

    private final Expiration expiration = new Expiration();

    private final Body body = new Body();

    public static class Expiration {

        /** Incomplete uploads expire this long after their last write. Off when not set. */
        private Duration after;

        /** How often expired uploads are removed. */
        private Duration sweepInterval = Duration.ofMinutes(1);

        /** Most uploads removed per sweep. */
        private int sweepBatch = 1000;

        public Duration getAfter() {
            return after;
        }

        public void setAfter(Duration after) {
            this.after = after;
        }

        public Duration getSweepInterval() {
            return sweepInterval;
        }

        public void setSweepInterval(Duration sweepInterval) {
            this.sweepInterval = sweepInterval;
        }

        public int getSweepBatch() {
            return sweepBatch;
        }

        public void setSweepBatch(int sweepBatch) {
            this.sweepBatch = sweepBatch;
        }
    }

    /** How the controller reads request bodies. */
    public static class Body {

        /** A body that sends nothing for this long fails; what arrived is kept. */
        private Duration idleTimeout = Duration.ofSeconds(30);

        /** Buffered body bytes above which reading pauses (backpressure). */
        private DataSize highWatermark = DataSize.ofMegabytes(1);

        /** Buffered body bytes at or below which reading resumes. */
        private DataSize lowWatermark = DataSize.ofKilobytes(256);

        public Duration getIdleTimeout() {
            return idleTimeout;
        }

        public void setIdleTimeout(Duration idleTimeout) {
            this.idleTimeout = idleTimeout;
        }

        public DataSize getHighWatermark() {
            return highWatermark;
        }

        public void setHighWatermark(DataSize highWatermark) {
            this.highWatermark = highWatermark;
        }

        public DataSize getLowWatermark() {
            return lowWatermark;
        }

        public void setLowWatermark(DataSize lowWatermark) {
            this.lowWatermark = lowWatermark;
        }
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public DataSize getMaxSize() {
        return maxSize;
    }

    public void setMaxSize(DataSize maxSize) {
        this.maxSize = maxSize;
    }

    public Duration getLockTimeout() {
        return lockTimeout;
    }

    public void setLockTimeout(Duration lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public boolean isLockOnHead() {
        return lockOnHead;
    }

    public void setLockOnHead(boolean lockOnHead) {
        this.lockOnHead = lockOnHead;
    }

    public int getMaxMetadataLength() {
        return maxMetadataLength;
    }

    public void setMaxMetadataLength(int maxMetadataLength) {
        this.maxMetadataLength = maxMetadataLength;
    }

    public Set<TusExtension> getDisabledExtensions() {
        return disabledExtensions;
    }

    public void setDisabledExtensions(Set<TusExtension> disabledExtensions) {
        this.disabledExtensions = disabledExtensions;
    }

    public boolean isDownloads() {
        return downloads;
    }

    public void setDownloads(boolean downloads) {
        this.downloads = downloads;
    }

    public Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    public void setShutdownTimeout(Duration shutdownTimeout) {
        this.shutdownTimeout = shutdownTimeout;
    }

    public Duration getProgressInterval() {
        return progressInterval;
    }

    public void setProgressInterval(Duration progressInterval) {
        this.progressInterval = progressInterval;
    }

    public String getRequestIdHeader() {
        return requestIdHeader;
    }

    public void setRequestIdHeader(String requestIdHeader) {
        this.requestIdHeader = requestIdHeader;
    }

    public Expiration getExpiration() {
        return expiration;
    }

    public Body getBody() {
        return body;
    }
}
