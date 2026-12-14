package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusExtension;
import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.customize.ExceptionMapper;
import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.customize.SizeLimitPolicy;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.UploadIdGenerator;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.customize.UploadUrlResolver;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;
import com.emtdev.tus.core.spi.UploadLocker;
import com.emtdev.tus.core.spi.UploadStore;
import org.apache.coyote.ProtocolHandler;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.tomcat.TomcatProtocolHandlerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * Auto-configuration of the tus endpoint, registered in
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} but active
 * only in a servlet web application that is annotated with {@link EnableTusServer}. Exclude it like
 * any auto-configuration ({@code spring.autoconfigure.exclude}); {@code --debug} shows why it did or
 * did not apply.
 * <p>
 * The {@code TusServer} is built from the application's single {@link TusServerConfigurer}, which
 * must supply the {@link UploadStore}; then {@code tus.*} properties; then any
 * {@link UploadUrlResolver}, {@link UploadIdGenerator}, {@link UploadLocker}, {@link TusInterceptor},
 * {@link UploadListener}, {@link ResponseCustomizer}, {@link ExceptionMapper} and {@code TusObserver}
 * beans; then the
 * configurer's {@code configure(builder)}. Declaring a {@code TusServer} bean yourself replaces all
 * of this. {@link TusController}, {@link TusExpirationSweeper} and {@link TusGracefulShutdown} back off
 * the same way.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(EnableTusServer.Marker.class)
@EnableConfigurationProperties(TusProperties.class)
public class TusAutoConfiguration {

    static final String NO_CONFIGURER = "tus needs to know where to store uploads: declare a bean extending "
            + "TusServerConfigurer and return a store from uploadStore() (e.g. new FileUploadStore(directory) "
            + "or S3UploadStore.builder(s3Client, bucket).build()), or declare your own TusServer bean.";

    @Bean
    @ConditionalOnMissingBean
    public TusServer tusServer(TusProperties properties, Environment environment,
                               ObjectProvider<UploadUrlResolver> urlResolver,
                               ObjectProvider<UploadIdGenerator> idGenerator,
                               ObjectProvider<UploadLocker> locker,
                               ObjectProvider<TusInterceptor> interceptors,
                               ObjectProvider<UploadListener> listeners,
                               ObjectProvider<ResponseCustomizer> responseCustomizers,
                               ObjectProvider<ExceptionMapper> exceptionMappers,
                               ObjectProvider<com.emtdev.tus.core.customize.TusObserver> observers,
                               ObjectProvider<TusServerConfigurer> configurers) throws Exception {
        List<TusServerConfigurer> all = configurers.orderedStream().toList();
        if (all.isEmpty()) {
            throw new IllegalStateException(NO_CONFIGURER);
        }
        if (all.size() > 1) {
            throw new IllegalStateException("Exactly one TusServerConfigurer is allowed, found " + all.size() + ": "
                    + all.stream().map(c -> c.getClass().getName()).toList());
        }
        TusServerConfigurer configurer = all.get(0);
        UploadStore store = configurer.uploadStore();
        if (store == null) {
            throw new IllegalStateException(configurer.getClass().getName() + ".uploadStore() returned null");
        }
        String contextPath = environment.getProperty("server.servlet.context-path", "");
        TusServer.Builder builder = TusServer.builder(store)
                .urlResolver(urlResolver.getIfAvailable(() -> new PathUploadUrlResolver(contextPath + properties.getPath())))
                .lockTimeout(properties.getLockTimeout())
                .lockOnHead(properties.isLockOnHead())
                .maxMetadataLength(properties.getMaxMetadataLength())
                .progressInterval(properties.getProgressInterval())
                .requestIdHeader(properties.getRequestIdHeader() == null || properties.getRequestIdHeader().isBlank()
                        ? null : properties.getRequestIdHeader())
                .disable(properties.getDisabledExtensions().toArray(TusExtension[]::new));
        if (properties.getMaxSize() != null) {
            builder.sizeLimit(SizeLimitPolicy.fixed(properties.getMaxSize().toBytes()));
        }
        if (properties.getExpiration().getAfter() != null) {
            builder.expirationPolicy(ExpirationPolicy.afterLastActivity(properties.getExpiration().getAfter()));
        }
        idGenerator.ifAvailable(builder::idGenerator);
        locker.ifAvailable(builder::locker);
        interceptors.orderedStream().forEach(builder::addInterceptor);
        listeners.orderedStream().forEach(builder::addListener);
        responseCustomizers.orderedStream().forEach(builder::addResponseCustomizer);
        exceptionMappers.orderedStream().forEach(builder::addExceptionMapper);
        observers.orderedStream().forEach(builder::addObserver);
        if (properties.isDownloads()) {
            builder.downloads(com.emtdev.tus.core.customize.DownloadPolicy.safeDefaults());
        }
        configurer.configure(builder);
        return builder.build();
    }

    @Bean
    @ConditionalOnMissingBean
    public TusController tusController(TusServer server, TusProperties properties) {
        return new TusController(server, properties.getBody());
    }

    @Bean
    @ConditionalOnMissingBean
    public TusExpirationSweeper tusExpirationSweeper(TusServer server, TusProperties properties) {
        return new TusExpirationSweeper(server, properties.getExpiration().getSweepInterval(),
                properties.getExpiration().getSweepBatch());
    }

    @Bean
    @ConditionalOnMissingBean
    public TusGracefulShutdown tusGracefulShutdown(TusServer server, TusProperties properties) {
        return new TusGracefulShutdown(server, properties.getShutdownTimeout());
    }

    /**
     * Tomcat settings tus needs: send {@code 100 Continue} only when the body is read (the default
     * sends it before the request is even validated), and keep the {@code Upload-Checksum} trailer
     * (Tomcat drops trailer fields it was not told about).
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"org.springframework.boot.tomcat.TomcatProtocolHandlerCustomizer",
            "org.apache.coyote.http11.AbstractHttp11Protocol"})
    static class TomcatSettings {

        @Bean
        TomcatProtocolHandlerCustomizer<ProtocolHandler> tusTomcatProtocol() {
            return handler -> {
                if (handler instanceof AbstractHttp11Protocol<?> http) {
                    http.setContinueResponseTiming("onRead");
                    http.addAllowedTrailerHeader("Upload-Checksum");
                }
            };
        }
    }
}
