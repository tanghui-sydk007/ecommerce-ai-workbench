package io.github.aiops.workbench.security;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Call inside the business transaction, before reading any protected rows. */
public class AccessControl {
    private static final Logger AUDIT = LoggerFactory.getLogger(AccessControl.class);

    /** Supplied by a trusted authentication provider after verifying membership. */
    public record Identity(UUID merchantId, UUID subjectId) {}

    public enum Workspace { PRODUCT, CASE }
    public enum Field { SUMMARY, ORIGINAL, ATTACHMENT }
    public enum Action { READ, MODEL_INPUT, EXPORT, EDIT, REVIEW, READ_PUBLIC }

    private final JdbcClient jdbc;
    private final AuthenticationTrustResolverImpl trust = new AuthenticationTrustResolverImpl();

    AccessControl(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Identity bindCurrentIdentity() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Active transaction required before binding RLS identity");
        }
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!trust.isAuthenticated(auth) || !(auth.getPrincipal() instanceof Identity user)
                || user.merchantId() == null || user.subjectId() == null) {
            throw denied();
        }
        jdbc.sql("""
                select set_config('workbench.merchant', ?, true),
                       set_config('workbench.subject', ?, true)
                """).params(user.merchantId().toString(), user.subjectId().toString())
                .query((rs, row) -> rs.getString(1)).single();
        return user;
    }

    public record ObjectKey(UUID merchantId, UUID storeId, Workspace workspace, UUID objectId) {}

    /** Only these keys may enter search, task lists and counts for this operation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ObjectKey> visible(Workspace workspace, Field field, Action action) {
        Identity user = bindCurrentIdentity();
        return jdbc.sql("""
                select store_id, object_id from object_access
                where merchant_id = ? and subject_id = ?
                  and workspace = ? and field_name = ? and operation = ?
                """).params(user.merchantId(), user.subjectId(), workspace.name(), field.name(), action.name())
                .query((rs, row) -> new ObjectKey(user.merchantId(), rs.getObject(1, UUID.class),
                        workspace, rs.getObject(2, UUID.class))).list();
    }

    /** The caller chooses field and action from the operation, never from role hints in a URL. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ObjectKey require(UUID store, Workspace workspace, UUID object, Field field, Action action) {
        Identity user = bindCurrentIdentity();
        var key = new ObjectKey(user.merchantId(), store, workspace, object);
        check(user, key, field, action);
        return key;
    }

    /** Recheck a stored reference and obtain the authenticated actor for this operation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Identity require(ObjectKey key, Field field, Action action) {
        Identity user = bindCurrentIdentity();
        check(user, key, field, action);
        return user;
    }

    private void check(Identity user, ObjectKey key, Field field, Action action) {
        if (!user.merchantId().equals(key.merchantId())) {
            throw denied();
        }
        if (!jdbc.sql("""
                select exists (select 1 from object_access
                    where merchant_id = ? and subject_id = ?
                      and store_id = ? and workspace = ? and object_id = ?
                      and field_name = ? and operation = ?)
                """).params(user.merchantId(), user.subjectId(), key.storeId(), key.workspace().name(), key.objectId(),
                        field.name(), action.name())
                .query(Boolean.class).single()) {
            // No business data, credentials or foreign tenant IDs. The denied transaction rolls back.
            if (action == Action.REVIEW) {
                AUDIT.warn("review_denied merchant={} subject={} store={} object={} field={}",
                        user.merchantId(), user.subjectId(), key.storeId(), key.objectId(), field);
            }
            throw denied();
        }
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Access denied");
    }
}
