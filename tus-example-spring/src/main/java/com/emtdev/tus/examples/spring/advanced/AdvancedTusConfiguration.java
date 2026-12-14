package com.emtdev.tus.examples.spring.advanced;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExceptionMapper;
import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusObserver;
import com.emtdev.tus.core.customize.UploadIdGenerator;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.customize.UploadUrlResolver;
import com.emtdev.tus.core.spi.UploadLocker;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.examples.customizations.AdvancedSetup;
import com.emtdev.tus.spring.TusController;
import com.emtdev.tus.spring.TusProperties;
import com.emtdev.tus.spring.TusServerConfigurer;
import com.emtdev.tus.store.file.FileUploadStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.Executors;

/**
 * The advanced Spring example ({@code --spring.profiles.active=advanced}): every customization
 * point of {@link AdvancedSetup}. Pluggable parts are plain beans, which the starter picks up;
 * listeners run in {@code @Order}. Settings that exist only on the builder go through the
 * configurer. Declaring {@link TusController} replaces the starter's.
 */
@Configuration(proxyBeanMethods = false)
@Profile("advanced")
public class AdvancedTusConfiguration {

    @Bean(destroyMethod = "")
    AdvancedSetup advancedSetup(TusProperties tus, @Value("${uploads.directory}") Path directory,
                                @Value("${uploads.url-secret}") String urlSecret) {
        return new AdvancedSetup(tus.getPath(), directory, urlSecret, tus.getProgressInterval());
    }

    /** Exactly one configurer: the store, then builder-only settings (it runs after the beans). */
    @Bean
    TusServerConfigurer advancedConfigurer(AdvancedSetup setup, @Value("${uploads.directory}") Path directory) {
        return new TusServerConfigurer() {
            @Override
            public UploadStore uploadStore() throws IOException {
                return FileUploadStore.builder(directory)
                        .filePermissions(PosixFilePermissions.fromString("rw-r-----"))
                        .directoryPermissions(PosixFilePermissions.fromString("rwxr-x---"))
                        .build();
            }

            @Override
            public void configure(TusServer.Builder builder) {
                setup.applySettings(builder);
            }
        };
    }

    @Bean
    UploadUrlResolver signedUrls(AdvancedSetup setup) {
        return setup.urls;
    }

    @Bean
    UploadIdGenerator userScopedIds(AdvancedSetup setup) {
        return setup.ids;
    }

    @Bean
    UploadLocker timedLocker(AdvancedSetup setup) {
        return setup.locker;
    }

    @Bean
    TusInterceptor apiKeys(AdvancedSetup setup) {
        return setup.authentication;
    }

    @Bean
    @Order(1)
    UploadListener diskSpaceGuard(AdvancedSetup setup) {
        return setup.diskSpace;
    }

    @Bean
    @Order(2)
    UploadListener ownership(AdvancedSetup setup) {
        return setup.ownership;
    }

    @Bean
    @Order(3)
    UploadListener quota(AdvancedSetup setup) {
        return setup.quota;
    }

    @Bean
    ResponseCustomizer securityHeaders(AdvancedSetup setup) {
        return setup.securityHeaders;
    }

    @Bean
    ExceptionMapper storageFull(AdvancedSetup setup) {
        return setup.storageFull;
    }

    @Bean
    TusObserver metrics(AdvancedSetup setup) {
        return setup.metrics;
    }

    /** Replaces the starter's controller: tus requests on named virtual threads. */
    @Bean
    TusController tusController(TusServer server, TusProperties properties) {
        return new TusController(server, properties.getBody(),
                Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("tus-", 0).factory()));
    }
}
