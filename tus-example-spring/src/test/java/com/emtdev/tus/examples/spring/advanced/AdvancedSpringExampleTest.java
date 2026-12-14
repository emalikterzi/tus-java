package com.emtdev.tus.examples.spring.advanced;

import com.emtdev.tus.examples.customizations.AdvancedExampleContract;
import com.emtdev.tus.examples.customizations.AdvancedSetup;
import com.emtdev.tus.spring.TusController;
import com.emtdev.tus.tck.RawHttpConnection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"uploads.directory=target/advanced-uploads", "tus.progress-interval=1ns"})
@ActiveProfiles("advanced")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD) // fresh quotas and counters per test
class AdvancedSpringExampleTest extends AdvancedExampleContract {

    @Value("${local.server.port}")
    int port;

    @Autowired
    AdvancedSetup setup;

    @Autowired
    ApplicationContext context;

    @Override
    protected int port() {
        return port;
    }

    @Override
    protected AdvancedSetup setup() {
        return setup;
    }

    @Test
    void theApplicationsControllerReplacesTheStartersAndOtherRoutesWork() throws Exception {
        create("alice-key", 3, metadata("filename", "a.txt"));

        RawHttpConnection.Response metrics = send("GET", "/admin/metrics", Map.of(), new byte[0]);

        assertThat(context.getBeansOfType(TusController.class)).containsOnlyKeys("tusController");
        assertThat(metrics.status()).isEqualTo(200);
        assertThat(metrics.body()).contains("\"requests.CREATE.201\":1");
    }
}
