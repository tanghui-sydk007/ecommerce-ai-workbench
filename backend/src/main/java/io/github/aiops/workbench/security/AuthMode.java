package io.github.aiops.workbench.security;

import java.util.Locale;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Strict allowlist for {@code workbench.auth.mode}.
 * Unset/blank disables formal auth routes (fail-closed). Any unrecognized non-blank value fails fast.
 */
public enum AuthMode {
    DISABLED, LOCAL, OIDC, DUAL;

    static final String PROPERTY = "workbench.auth.mode";

    public static AuthMode resolve(Environment env) {
        String raw = env == null ? null : env.getProperty(PROPERTY);
        if (raw == null) return DISABLED;
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) return DISABLED;
        return switch (normalized) {
            case "local" -> LOCAL;
            case "oidc" -> OIDC;
            case "dual" -> DUAL;
            default -> throw new IllegalStateException("Unsupported workbench.auth.mode: " + raw);
        };
    }

    public boolean allowsLocal() {
        return this == LOCAL || this == DUAL;
    }

    public boolean allowsOidc() {
        return this == OIDC || this == DUAL;
    }

    public boolean isEnabled() {
        return this != DISABLED;
    }

    public static final class EnabledCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return resolve(context.getEnvironment()).isEnabled();
        }
    }
}
