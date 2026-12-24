package io.github.aiops.workbench.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class AuthModeTest {
    @Test
    void enforcesStrictAllowlistAndFailsClosedOrFastOnInvalidValues() {
        assertEquals(AuthMode.DISABLED, AuthMode.resolve(new MockEnvironment()));
        assertFalse(AuthMode.resolve(new MockEnvironment()).allowsLocal());
        assertFalse(AuthMode.resolve(new MockEnvironment()).allowsOidc());

        assertEquals(AuthMode.DISABLED, AuthMode.resolve(new MockEnvironment().withProperty("workbench.auth.mode", "   ")));
        assertEquals(AuthMode.LOCAL, AuthMode.resolve(new MockEnvironment().withProperty("workbench.auth.mode", " local ")));
        assertTrue(AuthMode.LOCAL.allowsLocal());
        assertFalse(AuthMode.LOCAL.allowsOidc());

        assertEquals(AuthMode.OIDC, AuthMode.resolve(new MockEnvironment().withProperty("workbench.auth.mode", "OIDC")));
        assertFalse(AuthMode.OIDC.allowsLocal());
        assertTrue(AuthMode.OIDC.allowsOidc());

        assertEquals(AuthMode.DUAL, AuthMode.resolve(new MockEnvironment().withProperty("workbench.auth.mode", "dual")));
        assertTrue(AuthMode.DUAL.allowsLocal());
        assertTrue(AuthMode.DUAL.allowsOidc());

        for (String invalid : new String[]{"off", "none", "disabled", "false", "oidc-only", "local-only", "odc"}) {
            assertThrows(IllegalStateException.class,
                    () -> AuthMode.resolve(new MockEnvironment().withProperty("workbench.auth.mode", invalid)),
                    "Expected fail-fast for mode: " + invalid);
        }
    }
}
