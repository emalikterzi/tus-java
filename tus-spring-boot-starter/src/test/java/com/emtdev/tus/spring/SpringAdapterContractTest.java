package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.tck.HttpAdapterContract;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

/**
 * The HTTP contract over Spring MVC on Tomcat. The server under test comes from the contract and is
 * registered as the application's own {@code TusServer} bean, which also proves that the default one
 * backs off.
 */
class SpringAdapterContractTest extends HttpAdapterContract {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableTusServer
    static class Application {
    }

    private ConfigurableApplicationContext context;

    @Override
    protected int startServer(TusServer server) {
        context = new SpringApplicationBuilder(Application.class)
                .web(WebApplicationType.SERVLET)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("tusServer", server))
                .properties("server.port=0", "spring.main.banner-mode=off", "tus.body.idle-timeout=10s")
                .run();
        return context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    @Override
    protected void stopServer() {
        context.close();
    }
}
