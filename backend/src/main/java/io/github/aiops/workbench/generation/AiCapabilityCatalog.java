package io.github.aiops.workbench.generation;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Versioned AI capability catalog with strict DRAFT -> TRIALED -> ACTIVE -> RETIRED lifecycle.
 * Activating a trialed capability re-validates both underlying field permissions and non-withdrawn trial evidence.
 */
@Lazy
@Service
@Transactional
public class AiCapabilityCatalog {
    public enum LifecycleStatus { DRAFT, TRIALED, ACTIVE, RETIRED }

    public record Capability(String code, String version, Workspace workspace, Purpose purpose,
                             Set<Field> allowedFields, ModelTier tier, ProviderMode providerMode,
                             int maxUnits, LifecycleStatus status, UUID createdBy, UUID trialedBy,
                             UUID activatedBy, UUID trialStoreId, UUID trialObjectId,
                             Long trialEvidenceRevision, Instant createdAt, Instant updatedAt) {}

    private static final String CODE_REGEX = "^[a-z][a-z0-9._-]{1,63}$";
    private static final String VERSION_REGEX = "^v[1-9][0-9]{0,8}$";

    private final AccessControl access;
    private final Revisions revisions;
    private final JdbcClient jdbc;

    AiCapabilityCatalog(AccessControl access, Revisions revisions, JdbcClient jdbc) {
        this.access = access;
        this.revisions = revisions;
        this.jdbc = jdbc;
    }

    public Capability registerDraft(ObjectKey scopeTarget, String code, String version, Purpose purpose,
                                    Set<Field> allowedFields, ModelTier tier, ProviderMode providerMode,
                                    int maxUnits) {
        if (scopeTarget == null || code == null || !code.matches(CODE_REGEX)
                || version == null || !version.matches(VERSION_REGEX)
                || purpose == null || allowedFields == null || allowedFields.isEmpty()
                || allowedFields.stream().anyMatch(java.util.Objects::isNull)
                || tier == null || providerMode == null
                || maxUnits < 1 || maxUnits > 100) {
            throw new IllegalArgumentException("Invalid capability definition");
        }
        var actor = access.require(scopeTarget, Field.SUMMARY, Action.EDIT);
        String fieldCsv = allowedFields.stream().map(Field::name).sorted().reduce((a, b) -> a + "," + b).orElseThrow();
        try {
            jdbc.sql("""
                    insert into ai_capability (merchant_id, capability_code, version, workspace, purpose,
                        allowed_fields, model_tier, provider_mode, max_units, status, created_by)
                    values (?, ?, ?, ?, ?, string_to_array(?, ','), ?, ?, ?, 'DRAFT', ?)
                    """).params(scopeTarget.merchantId(), code, version, scopeTarget.workspace().name(),
                    purpose.name(), fieldCsv, tier.name(), providerMode.name(), maxUnits, actor.subjectId()).update();
        } catch (DuplicateKeyException e) {
            throw new Generations.Conflict("Capability version already exists");
        }
        return load(scopeTarget.merchantId(), code, version);
    }

    Capability markTrialedInternal(ObjectKey target, UUID actorId, String code, String version, long evidenceRevision) {
        int updated = jdbc.sql("""
                update ai_capability
                   set status = 'TRIALED',
                       trialed_by = ?,
                       trial_store_id = ?,
                       trial_object_id = ?,
                       trial_evidence_revision = ?,
                       updated_at = clock_timestamp()
                 where merchant_id = ? and capability_code = ? and version = ? and status = 'DRAFT'
                """).params(actorId, target.storeId(), target.objectId(), evidenceRevision,
                target.merchantId(), code, version).update();
        if (updated != 1) {
            throw new Generations.Conflict("Capability is not in DRAFT state");
        }
        return load(target.merchantId(), code, version);
    }

    /**
     * Promote a TRIALED capability to ACTIVE only after re-verifying caller permissions on all declared
     * allowedFields AND confirming the trialed evidence revision is still active and non-withdrawn.
     */
    public Capability activate(ObjectKey target, String code, String version) {
        if (target == null || code == null || version == null) {
            throw new IllegalArgumentException("Target, code, and version are required");
        }
        var actor = access.require(target, Field.SUMMARY, Action.EDIT);
        var current = loadForUpdate(target.merchantId(), code, version);
        if (current.status() != LifecycleStatus.TRIALED) {
            throw new Generations.Conflict("Capability must pass trial before activation");
        }
        if (current.workspace() != target.workspace()
                || !target.storeId().equals(current.trialStoreId())
                || !target.objectId().equals(current.trialObjectId())
                || current.trialEvidenceRevision() == null) {
            throw new AccessDeniedException("Activation target must match trialed evidence scope");
        }
        for (Field field : current.allowedFields()) {
            access.require(target, field, Action.MODEL_INPUT);
        }
        var citation = revisions.forModel(target, current.trialEvidenceRevision());
        if (citation.purpose() != current.purpose()) {
            throw new AccessDeniedException("Trial evidence purpose mismatch");
        }
        int updated = jdbc.sql("""
                update ai_capability
                   set status = 'ACTIVE',
                       activated_by = ?,
                       updated_at = clock_timestamp()
                 where merchant_id = ? and capability_code = ? and version = ? and status = 'TRIALED'
                """).params(actor.subjectId(), target.merchantId(), code, version).update();
        if (updated != 1) {
            throw new Generations.Conflict("Capability state changed concurrently");
        }
        return load(target.merchantId(), code, version);
    }

    public Capability retire(ObjectKey scopeTarget, String code, String version) {
        if (scopeTarget == null || code == null || version == null) {
            throw new IllegalArgumentException("Target, code, and version are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.EDIT);
        var current = loadForUpdate(scopeTarget.merchantId(), code, version);
        if (current.workspace() != scopeTarget.workspace()) {
            throw new AccessDeniedException("Capability workspace mismatch");
        }
        if (current.status() == LifecycleStatus.RETIRED) {
            throw new Generations.Conflict("Capability already retired");
        }
        int updated = jdbc.sql("""
                update ai_capability
                   set status = 'RETIRED',
                       updated_at = clock_timestamp()
                 where merchant_id = ? and capability_code = ? and version = ? and status <> 'RETIRED'
                """).params(scopeTarget.merchantId(), code, version).update();
        if (updated != 1) {
            throw new Generations.Conflict("Capability unavailable or already retired");
        }
        return load(scopeTarget.merchantId(), code, version);
    }

    @Transactional(readOnly = true)
    public Capability get(ObjectKey scopeTarget, String code, String version) {
        if (scopeTarget == null || code == null || version == null) {
            throw new IllegalArgumentException("Target, code, and version are required");
        }
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        return load(scopeTarget.merchantId(), code, version);
    }

    @Transactional(readOnly = true)
    public List<Capability> list(ObjectKey scopeTarget) {
        if (scopeTarget == null) throw new IllegalArgumentException("Target required");
        access.require(scopeTarget, Field.SUMMARY, Action.READ);
        return jdbc.sql("""
                select * from ai_capability
                where merchant_id = ?
                order by capability_code, version
                """).param(scopeTarget.merchantId()).query((rs, n) -> mapRow(rs)).list();
    }

    Capability load(UUID merchantId, String code, String version) {
        return jdbc.sql("""
                select * from ai_capability
                where merchant_id = ? and capability_code = ? and version = ?
                """).params(merchantId, code, version).query((rs, n) -> mapRow(rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Capability unavailable"));
    }

    Capability loadForUpdate(UUID merchantId, String code, String version) {
        return jdbc.sql("""
                select * from ai_capability
                where merchant_id = ? and capability_code = ? and version = ?
                for update
                """).params(merchantId, code, version).query((rs, n) -> mapRow(rs)).optional()
                .orElseThrow(() -> new AccessDeniedException("Capability unavailable"));
    }

    private static Capability mapRow(ResultSet rs) throws SQLException {
        Array sqlArray = rs.getArray("allowed_fields");
        String[] rawFields = sqlArray == null ? new String[0] : (String[]) sqlArray.getArray();
        var fields = new LinkedHashSet<Field>();
        Arrays.stream(rawFields).map(Field::valueOf).forEach(fields::add);
        Long trialRev = rs.getObject("trial_evidence_revision", Long.class);
        return new Capability(
                rs.getString("capability_code"),
                rs.getString("version"),
                Workspace.valueOf(rs.getString("workspace")),
                Purpose.valueOf(rs.getString("purpose")),
                Set.copyOf(fields),
                ModelTier.valueOf(rs.getString("model_tier")),
                ProviderMode.valueOf(rs.getString("provider_mode")),
                rs.getInt("max_units"),
                LifecycleStatus.valueOf(rs.getString("status")),
                rs.getObject("created_by", UUID.class),
                rs.getObject("trialed_by", UUID.class),
                rs.getObject("activated_by", UUID.class),
                rs.getObject("trial_store_id", UUID.class),
                rs.getObject("trial_object_id", UUID.class),
                trialRev,
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
