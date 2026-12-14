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
import com.emtdev.tus.core.spi.UploadLocker;
import com.emtdev.tus.core.spi.UploadStore;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable, fully resolved server configuration. */
record ServerConfig(UploadStore store,
                    UploadUrlResolver urlResolver,
                    UploadIdGenerator idGenerator,
                    UploadLocker locker,
                    SizeLimitPolicy sizeLimit,
                    List<TusInterceptor> interceptors,
                    List<UploadListener> listeners,
                    List<ResponseCustomizer> responseCustomizers,
                    List<ExceptionMapper> exceptionMappers,
                    Clock clock,
                    Duration lockTimeout,
                    boolean lockOnHead,
                    int maxMetadataLength,
                    Map<String, ChecksumAlgorithm> checksumAlgorithms,
                    ExpirationPolicy expirationPolicy,
                    Map<String, ChecksumAlgorithm> trailerChecksumAlgorithms,
                    java.util.concurrent.Executor assemblyExecutor,
                    com.emtdev.tus.core.customize.MethodOverridePolicy methodOverridePolicy,
                    Duration progressInterval,
                    String requestIdHeader,
                    List<com.emtdev.tus.core.customize.TusObserver> observers,
                    com.emtdev.tus.core.customize.DownloadPolicy downloadPolicy,
                    Set<TusExtension> extensions) {

    boolean offers(TusExtension extension) {
        return extensions.contains(extension);
    }
}
