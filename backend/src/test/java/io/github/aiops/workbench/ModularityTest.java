package io.github.aiops.workbench;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

class ModularityTest {
    @Test
    void modulesRespectTheirBoundaries() {
        ApplicationModules.of(WorkbenchApplication.class).verify();
    }
}
