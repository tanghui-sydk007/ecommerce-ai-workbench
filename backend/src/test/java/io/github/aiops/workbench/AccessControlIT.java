package io.github.aiops.workbench;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=1")
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class AccessControlIT {
    private static final UUID JP = UUID.randomUUID();
    private static final UUID US = UUID.randomUUID();
    private static final UUID ITEM = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String LINK = "/history/" + JP + "/" + ITEM;
    private final Identity alice = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity bob = new Identity(UUID.randomUUID(), UUID.randomUUID());

    @Autowired JdbcClient runtime;
    @Autowired TransactionTemplate transaction;
    @Autowired AccessControl access;
    @Autowired Flyway flyway;
    private MockMvc mvc;

    // No login endpoint, credentials or test identity provider in the application.
    private MockHttpSession session(Object principal, String role) {
        var session = new MockHttpSession();
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null,
                List.of(new SimpleGrantedAuthority(role)));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }

    private void provision(Identity user, String statement) {
        var source = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(source);
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(user.merchantId().toString(), user.subjectId().toString())
                    .query((rs, row) -> rs.getString(1)).single();
            admin.sql(statement).update();
        });
    }

    private void seed(Identity user) {
        provision(user, """
                insert into object_access
                    (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                select current_setting('workbench.merchant')::uuid, current_setting('workbench.subject')::uuid,
                       '%s', w, lpad(n::text, 32, '0')::uuid, 'SUMMARY', 'READ'
                from (values ('PRODUCT', 1000), ('CASE', 200)) as sizes(w, total),
                     lateral generate_series(1, total) as n
                """.formatted(JP));
    }

    // Deliberately omit WHERE to verify the database independently of the service predicates.
    private int rowsUnderPolicy(Identity identity) {
        return transaction.execute(status -> {
            runtime.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(identity.merchantId().toString(), identity.subjectId().toString())
                    .query((rs, row) -> rs.getString(1)).single();
            return runtime.sql("select count(*) from object_access").query(Integer.class).single();
        });
    }

    private int pid() {
        return runtime.sql("select pg_backend_pid()").query(Integer.class).single();
    }

    private void check(MockHttpSession session, String path, String expected) throws Exception {
        var response = mvc.perform(get(path).session(session)).andReturn().getResponse();
        assertEquals(expected.isEmpty() ? 403 : 200, response.getStatus(), path);
        assertEquals(expected, response.getContentAsString(), path);
    }

    @Test
    void sameNumberSeparateSessionsAndRevocation() throws Exception {
        mvc = MockMvcBuilders.standaloneSetup(new Samples(access, transaction, Map.of(
                new ObjectKey(alice.merchantId(), JP, Workspace.PRODUCT, ITEM), new Product("rack", "A"),
                new ObjectKey(alice.merchantId(), US, Workspace.PRODUCT, ITEM), new Product("rack", "A-US"),
                new ObjectKey(bob.merchantId(), JP, Workspace.PRODUCT, ITEM), new Product("rack", "B"))))
                .addFilters(new SecurityContextHolderFilter(new HttpSessionSecurityContextRepository())).build();
        var a = session(alice, "ROLE_READER");
        var b = session(bob, "ROLE_READER");
        var manager = session(new Identity(alice.merchantId(), UUID.randomUUID()), "ROLE_ADMIN");
        int connection = pid();
        assertFalse(runtime.sql("select has_table_privilege(current_user, 'object_access', 'INSERT,UPDATE,DELETE')")
                .query(Boolean.class).single());
        try {
            seed(alice);
            seed(bob);
            provision(alice, """
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select merchant_id, subject_id, '%s', workspace, object_id, field_name, operation
                    from object_access where object_id = '%s' and workspace = 'PRODUCT'
                    """.formatted(US, ITEM));
            assertEquals(0, runtime.sql("select count(*) from object_access").query(Integer.class).single());
            assertEquals(1201, rowsUnderPolicy(alice));
            assertEquals(1200, rowsUnderPolicy(bob));
            assertEquals(0, rowsUnderPolicy(new Identity(bob.merchantId(), alice.subjectId())));
            assertEquals(0, rowsUnderPolicy(new Identity(alice.merchantId(), UUID.randomUUID())));
            check(new MockHttpSession(), LINK, "");
            check(session("unmapped", "ROLE_ADMIN"), LINK, "");
            check(session(new Identity(bob.merchantId(), alice.subjectId()), "ROLE_READER"), LINK, "");
            check(manager, LINK + "?subject=" + alice.subjectId() + "&role=READER", "");
            check(manager, "/search", "0");
            check(a, LINK + "?merchant=" + bob.merchantId(), "rack-A");
            check(b, LINK, "rack-B");
            check(a, "/search", "1001");
            check(b, "/search", "1000");
            check(a, "/todo", "200");
            check(a, "/history/" + JP + "/" + UUID.randomUUID(), "");
            for (String route : List.of("original", "attachment", "edit", "export", "ai")) {
                check(a, LINK.replace("history", route), "");
            }
            provision(bob, """
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select merchant_id, subject_id, store_id, workspace, object_id, 'ATTACHMENT', operation
                    from object_access where object_id = '%s' and workspace = 'PRODUCT'
                    """.formatted(ITEM));
            check(b, LINK.replace("history", "attachment"), "attachment-B");
            check(a, LINK.replace("history", "attachment"), "");
            measure(a, b);
            provision(alice, "delete from object_access where store_id = '" + JP + "'");
            check(a, LINK, "");
            check(a, LINK.replace(JP.toString(), US.toString()), "rack-A-US");
            check(a, "/search", "1");
            check(a, "/todo", "0");
            check(b, LINK, "rack-B");
            check(b, "/todo", "200");
            assertEquals(connection, pid());
            assertEquals(0, runtime.sql("select count(*) from object_access").query(Integer.class).single());
        } finally {
            provision(alice, "delete from object_access");
            provision(bob, "delete from object_access");
        }
    }

    private void measure(MockHttpSession a, MockHttpSession b) throws Exception {
        String forbidden = LINK.replace("history", "original");
        for (int i = 0; i < 10; i++) {
            check(a, LINK, "rack-A");
            check(b, forbidden, "");
        }
        long[] nanos = new long[30];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            check(a, LINK, "rack-A");
            nanos[i] = System.nanoTime() - start;
            check(b, forbidden, "");
        }
        Arrays.sort(nanos);
        System.out.printf("Access MockMvc P95 = %.3f ms, false allows 0/30, false denials 0/30%n",
                nanos[28] / 1e6);
    }

    record Product(String name, String revision) {}

    @TestComponent
    @RestController
    record Samples(AccessControl access, TransactionTemplate transaction, Map<ObjectKey, Product> products) {
        @GetMapping({"/search", "/todo"})
        String count(jakarta.servlet.http.HttpServletRequest request) {
            var workspace = request.getRequestURI().equals("/todo") ? Workspace.CASE : Workspace.PRODUCT;
            return transaction.execute(status ->
                    String.valueOf(access.visible(workspace, Field.SUMMARY, Action.READ).size()));
        }

        @GetMapping("/{route}/{store}/{id}")
        String open(@PathVariable String route, @PathVariable UUID store, @PathVariable UUID id) {
            return transaction.execute(status -> {
                var field = switch (route) {
                    case "original" -> Field.ORIGINAL;
                    case "attachment" -> Field.ATTACHMENT;
                    default -> Field.SUMMARY;
                };
                var action = switch (route) {
                    case "history", "original", "attachment" -> Action.READ;
                    case "ai" -> Action.MODEL_INPUT;
                    case "edit" -> Action.EDIT;
                    case "export" -> Action.EXPORT;
                    default -> throw new AccessDeniedException("Access denied");
                };
                var key = access.require(store, Workspace.PRODUCT, id, field, action);
                var product = products.get(key);
                if (product == null) {
                    throw new AccessDeniedException("Access denied");
                }
                return switch (field) {
                    case SUMMARY -> product.name() + "-" + product.revision();
                    case ORIGINAL -> "original-" + product.revision();
                    case ATTACHMENT -> "attachment-" + product.revision();
                };
            });
        }

        @ExceptionHandler(AccessDeniedException.class)
        ResponseEntity<Void> denied() {
            return ResponseEntity.status(403).build();
        }
    }
}
