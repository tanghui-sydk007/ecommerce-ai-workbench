package io.github.aiops.workbench.demo;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/** Only the disposable, loopback demo. The default application has no identity provider or business routes. */
@Profile("demo")
@Configuration(proxyBeanMethods = false)
class DemoAccounts {
    static final UUID OP = new UUID(0, 1);
    static final UUID CS = new UUID(0, 2);
    static final Map<UUID, String> STAFF = Map.of(OP, "林夏", CS, "陈默");
    private static final UUID STORE = new UUID(0, 3);
    private static final UUID OBJECT = new UUID(0, 4); // Same internal number in both workspaces and merchants.

    record Merchant(UUID id, String name, String product, String inquiry) {
        String label(Workspace area) {
            return area == Workspace.PRODUCT ? product : inquiry;
        }

        ObjectKey target(Workspace area) {
            return new ObjectKey(id, STORE, area, OBJECT);
        }

        // Imported documents evolve independently of the two fixed-response originals.
        ObjectKey materials() {
            return new ObjectKey(id, STORE, Workspace.PRODUCT, new UUID(0, 5));
        }

        ObjectKey resolve(String label) {
            for (Workspace area : Workspace.values()) {
                if (label(area).equals(label)) return target(area);
            }
            throw new AccessDeniedException("Unavailable");
        }
    }

    private final Map<String, Identity> accounts = new HashMap<>();
    final List<Merchant> merchants;

    DemoAccounts(Environment env) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))
                || !env.getRequiredProperty("spring.datasource.url").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/workbench")
                || !"127.0.0.1".equals(env.getProperty("spring.data.redis.host"))) {
            throw new IllegalStateException("Use the isolated local demo launcher");
        }
        merchants = List.of(new Merchant(register(env, "east"), "海岬家居", "US-103", "CS-204"),
                new Merchant(register(env, "west"), "青屿家居", "US-203", "CS-304"));
        if (merchants.getFirst().id().equals(merchants.getLast().id())) {
            throw new IllegalStateException("The demo requires separate merchants");
        }
    }

    private UUID register(Environment env, String region) {
        var merchant = env.getRequiredProperty("spring.flyway.placeholders." + region, UUID.class);
        for (var subject : List.of(OP, CS)) {
            var token = env.getRequiredProperty("workbench.demo." + region + actor(subject));
            if (!token.matches("[A-Za-z0-9_-]{32}") ||
                    accounts.putIfAbsent("Bearer " + token, new Identity(merchant, subject)) != null) {
                throw new IllegalStateException("Expected four distinct temporary demo credentials");
            }
        }
        return merchant;
    }

    static String actor(UUID subject) {
        if (subject == null) return null;
        if (OP.equals(subject)) return "op";
        if (CS.equals(subject)) return "cs";
        throw new AccessDeniedException("Unknown subject");
    }

    static UUID colleague(Identity principal) {
        return OP.equals(principal.subjectId()) ? CS : OP;
    }

    Merchant merchant(Identity principal) {
        return merchants.stream().filter(m -> m.id().equals(principal.merchantId())).findFirst()
                .orElseThrow(() -> new AccessDeniedException("Unavailable"));
    }

    static void authenticate(Identity principal) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @Bean
    @Order(1)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityFilterChain localDemo(HttpSecurity http) throws Exception {
        var filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                var identity = accounts.get(request.getHeader("Authorization"));
                if (identity == null || !"127.0.0.1".equals(request.getRemoteAddr())
                        || !"127.0.0.1".equals(request.getServerName())) {
                    response.setStatus(401);
                    return;
                }
                authenticate(identity);
                chain.doFilter(request, response);
            }
        };
        return http.securityMatcher("/api/demo/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // This chain accepts only explicit bearer credentials, never cookies or HTTP Basic.
                .csrf(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .build();
    }
}
