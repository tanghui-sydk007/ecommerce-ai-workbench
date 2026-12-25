package io.github.aiops.workbench.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Opt-in formal API security filter chain enabled only when {@code workbench.auth.mode} is set
 * to an allowlisted value ({@code local}, {@code oidc}, or {@code dual}).
 * Leaves the default application completely fail-closed ({@code anyRequest().denyAll()}).
 */
@Configuration(proxyBeanMethods = false)
@Conditional(AuthMode.EnabledCondition.class)
class AuthSecurityConfiguration {
    @Bean
    @ConditionalOnProperty(name = "workbench.auth.oidc.hmac-secret")
    OidcVerifier hmacOidcVerifier(Environment env, Clock clock) {
        String issuer = env.getRequiredProperty("workbench.auth.oidc.issuer");
        String audience = env.getRequiredProperty("workbench.auth.oidc.audience");
        byte[] secret = env.getRequiredProperty("workbench.auth.oidc.hmac-secret").getBytes(StandardCharsets.UTF_8);
        return new OidcVerifier.HmacJwtVerifier(issuer, audience, secret, clock);
    }

    @Bean
    @Order(2)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityFilterChain apiV1(HttpSecurity http, @Lazy AuthService authService) throws Exception {
        var bearerFilter = new OncePerRequestFilter() {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                String path = request.getServletPath();
                return HttpMethod.POST.matches(request.getMethod())
                        && ("/api/v1/auth/login".equals(path) || "/api/v1/auth/oidc".equals(path));
            }

            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                var session = authService.authenticateBearer(request.getHeader("Authorization"));
                if (session.isEmpty()) {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setHeader("WWW-Authenticate", "Bearer");
                    response.setContentType("application/json");
                    response.getWriter().write("{\"error\":\"unauthorized\"}");
                    return;
                }
                var context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        session.get().identity(), session.get(), List.of()));
                SecurityContextHolder.setContext(context);
                chain.doFilter(request, response);
            }
        };
        return http.securityMatcher("/api/v1/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Bearer-token stateless API (no cookies or HTTP Basic), so CSRF does not apply.
                .csrf(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .addFilterBefore(bearerFilter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/oidc").permitAll()
                        .anyRequest().authenticated())
                .build();
    }
}
