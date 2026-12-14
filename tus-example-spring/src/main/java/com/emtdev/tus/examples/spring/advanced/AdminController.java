package com.emtdev.tus.examples.spring.advanced;

import com.emtdev.tus.examples.customizations.AdvancedSetup;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The application's other routes live next to tus as usual: here the metrics the observer collects. */
@RestController
@Profile("advanced")
public class AdminController {

    private final AdvancedSetup setup;

    public AdminController(AdvancedSetup setup) {
        this.setup = setup;
    }

    @GetMapping("/admin/metrics")
    public Map<String, Long> metrics() {
        return setup.metrics.snapshot();
    }
}
