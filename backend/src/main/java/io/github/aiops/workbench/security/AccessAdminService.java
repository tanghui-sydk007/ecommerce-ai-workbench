package io.github.aiops.workbench.security;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Store-scoped multi-store field-level authorization administration.
 * Holding a store admin grant NEVER implies business data read/write permission in object_access.
 */
@Lazy
@Service
public class AccessAdminService {
    public record GrantEntry(UUID storeId, UUID subjectId, Workspace workspace, UUID objectId,
                             Field field, Action action, Instant createdAt) {}

    public record AuditEntry(long id, UUID storeId, UUID actorId, UUID targetSubjectId,
                             Workspace workspace, UUID objectId, Field field, Action action,
                             String mutation, String reason, Instant createdAt) {}

    private final AccessControl access;
    private final JdbcClient jdbc;

    AccessAdminService(AccessControl access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    @Transactional
    public boolean grant(UUID storeId, UUID targetSubjectId, Workspace workspace, UUID objectId,
                         Field field, Action action, String reason) {
        return mutate(storeId, targetSubjectId, workspace, objectId, field, action, "GRANT", reason);
    }

    @Transactional
    public boolean revoke(UUID storeId, UUID targetSubjectId, Workspace workspace, UUID objectId,
                          Field field, Action action, String reason) {
        return mutate(storeId, targetSubjectId, workspace, objectId, field, action, "REVOKE", reason);
    }

    @Transactional(readOnly = true)
    public List<GrantEntry> listGrants(UUID storeId, UUID targetSubjectId) {
        if (storeId == null || targetSubjectId == null) throw new IllegalArgumentException("Store and target subject required");
        var actor = access.bindCurrentIdentity();
        requireStoreAdmin(actor, storeId);
        try {
            return jdbc.sql("""
                    select store_id, subject_id, workspace, object_id, field_name, operation, created_at
                    from admin_list_store_grants(?, ?)
                    """).params(storeId, targetSubjectId).query((rs, n) -> new GrantEntry(
                    rs.getObject("store_id", UUID.class),
                    rs.getObject("subject_id", UUID.class),
                    Workspace.valueOf(rs.getString("workspace")),
                    rs.getObject("object_id", UUID.class),
                    Field.valueOf(rs.getString("field_name")),
                    Action.valueOf(rs.getString("operation")),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant()
            )).list();
        } catch (DataAccessException e) {
            throw new AccessDeniedException("Access denied");
        }
    }

    @Transactional(readOnly = true)
    public List<AuditEntry> auditLog(UUID storeId, int limit) {
        if (storeId == null || limit < 1 || limit > 200) throw new IllegalArgumentException("Invalid store or limit");
        var actor = access.bindCurrentIdentity();
        requireStoreAdmin(actor, storeId);
        return jdbc.sql("""
                select id, store_id, actor_id, target_subject_id, workspace, object_id,
                       field_name, operation, action, reason, created_at
                from access_audit
                where merchant_id = ? and store_id = ?
                order by id desc limit ?
                """).params(actor.merchantId(), storeId, limit).query((rs, n) -> new AuditEntry(
                rs.getLong("id"),
                rs.getObject("store_id", UUID.class),
                rs.getObject("actor_id", UUID.class),
                rs.getObject("target_subject_id", UUID.class),
                Workspace.valueOf(rs.getString("workspace")),
                rs.getObject("object_id", UUID.class),
                Field.valueOf(rs.getString("field_name")),
                Action.valueOf(rs.getString("operation")),
                rs.getString("action"),
                rs.getString("reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()
        )).list();
    }

    private boolean mutate(UUID storeId, UUID targetSubjectId, Workspace workspace, UUID objectId,
                           Field field, Action action, String mutation, String reason) {
        if (storeId == null || targetSubjectId == null || workspace == null || objectId == null
                || field == null || action == null || reason == null || reason.isBlank() || reason.trim().length() > 300) {
            throw new IllegalArgumentException("All grant fields and a non-blank reason (<=300 chars) are required");
        }
        var actor = access.bindCurrentIdentity();
        requireStoreAdmin(actor, storeId);
        try {
            return Boolean.TRUE.equals(jdbc.sql("select admin_mutate_object_access(?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(storeId, targetSubjectId, workspace.name(), objectId,
                            field.name(), action.name(), mutation, reason.trim())
                    .query(Boolean.class).single());
        } catch (DataAccessException e) {
            throw new AccessDeniedException("Access mutation denied");
        }
    }

    private void requireStoreAdmin(Identity actor, UUID storeId) {
        boolean allowed = Boolean.TRUE.equals(jdbc.sql("""
                select exists (select 1 from store_access_admin
                    where merchant_id = ? and subject_id = ? and store_id = ?)
                """).params(actor.merchantId(), actor.subjectId(), storeId).query(Boolean.class).single());
        if (!allowed) {
            throw new AccessDeniedException("Store access administration not granted");
        }
    }
}
