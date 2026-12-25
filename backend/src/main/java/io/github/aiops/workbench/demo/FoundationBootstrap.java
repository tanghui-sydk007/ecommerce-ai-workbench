package io.github.aiops.workbench.demo;

import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Anchor;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.DataClass;
import io.github.aiops.workbench.evidence.Revisions.Location;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.evidence.Revisions.Source;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import io.github.aiops.workbench.security.AuthMode;
import io.github.aiops.workbench.security.AuthService;
import org.flywaydb.core.Flyway;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Disposable loopback-only bootstrap for formal-auth foundation verification and local development.
 * Never activates under default settings; requires explicit {@code foundation} profile, active local
 * auth mode, loopback-only bindings, and per-run random credentials supplied via environment variables.
 */
@Profile("foundation")
@Conditional(AuthMode.EnabledCondition.class)
@Configuration(proxyBeanMethods = false)
class FoundationBootstrap {
    private static final String PASSWORD_PATTERN = "[A-Za-z0-9_-]{24,72}";

    private final UUID merchantId;
    private final UUID storeId;
    private final UUID objectId;
    private final UUID adminId;
    private final UUID operatorId;
    private final String adminPassword;
    private final String operatorPassword;

    FoundationBootstrap(Environment env) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))
                || !env.getRequiredProperty("spring.datasource.url")
                        .matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/workbench")
                || !"127.0.0.1".equals(env.getProperty("spring.data.redis.host"))
                || !AuthMode.resolve(env).allowsLocal()) {
            throw new IllegalStateException("Use the isolated local foundation launcher");
        }
        this.merchantId = env.getRequiredProperty("workbench.foundation.merchant-id", UUID.class);
        this.storeId = env.getRequiredProperty("workbench.foundation.store-id", UUID.class);
        this.objectId = env.getRequiredProperty("workbench.foundation.object-id", UUID.class);
        this.adminId = env.getRequiredProperty("workbench.foundation.admin-id", UUID.class);
        this.operatorId = env.getRequiredProperty("workbench.foundation.operator-id", UUID.class);
        if (adminId.equals(operatorId)) {
            throw new IllegalStateException("Foundation launcher requires distinct admin and operator subjects");
        }
        this.adminPassword = env.getRequiredProperty("workbench.foundation.admin-password");
        this.operatorPassword = env.getRequiredProperty("workbench.foundation.operator-password");
        if (!adminPassword.matches(PASSWORD_PATTERN) || !operatorPassword.matches(PASSWORD_PATTERN)
                || adminPassword.equals(operatorPassword)) {
            throw new IllegalStateException("Foundation launcher requires distinct random credentials");
        }
    }

    @Bean
    ApplicationRunner seedFoundation(Flyway flyway, Revisions revisions) {
        return args -> {
            var ds = flyway.getConfiguration().getDataSource();
            var db = JdbcClient.create(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            String adminHash = AuthService.hashPassword(adminPassword);
            String operatorHash = AuthService.hashPassword(operatorPassword);

            tx.executeWithoutResult(status -> {
                db.sql("""
                        insert into auth_account (merchant_id, subject_id, username, display_name, password_hash, status)
                        values (?, ?, 'admin', '本地管理员', ?, 'ACTIVE'),
                               (?, ?, 'operator', '本地运营', ?, 'ACTIVE')
                        on conflict do nothing
                        """).params(merchantId, adminId, adminHash, merchantId, operatorId, operatorHash).update();

                db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                        .params(merchantId.toString(), adminId.toString())
                        .query((rs, n) -> rs.getString(1)).single();

                db.sql("""
                        insert into store_access_admin (merchant_id, subject_id, store_id)
                        values (?, ?, ?)
                        on conflict do nothing
                        """).params(merchantId, adminId, storeId).update();

                db.sql("""
                        insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                        select ?, ?, ?, 'PRODUCT', ?, f.field, a.op
                        from (values ('SUMMARY'), ('ORIGINAL')) as f(field)
                        cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT')) as a(op)
                        on conflict do nothing
                        """).params(merchantId, adminId, storeId, objectId).update();
            });

            var target = new ObjectKey(merchantId, storeId, Workspace.PRODUCT, objectId);
            var ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    new Identity(merchantId, adminId), null, List.of()));
            SecurityContextHolder.setContext(ctx);
            try {
                var source = new Source(target, UUID.randomUUID(), 1, DataClass.SANDBOX);
                long regRev = revisions.register(source, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
                revisions.cite(target, source, new Location(Anchor.PAGE, 1),
                        new Change(UUID.randomUUID(), regRev, Reason.REVIEW));
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
    }
}
