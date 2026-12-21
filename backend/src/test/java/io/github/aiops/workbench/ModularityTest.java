package io.github.aiops.workbench;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;

import static org.junit.jupiter.api.Assertions.assertFalse;

class ModularityTest {
    @Test
    void modulesRespectTheirBoundaries() {
        var modules = ApplicationModules.of(WorkbenchApplication.class);
        modules.verify();
        // Without an explicit list, even a backwards dependency on a public API passes verify().
        for (var module : modules) {
            var root = module.getBasePackage();
            var policy = root.getAnnotation(ApplicationModule.class)
                    .orElseThrow(() -> new AssertionError("Missing dependency policy in " + root.getName()));
            assertFalse(Arrays.asList(policy.allowedDependencies()).contains(ApplicationModule.OPEN_TOKEN),
                    () -> "Declare allowedDependencies in " + root.getName());
        }
    }
}
