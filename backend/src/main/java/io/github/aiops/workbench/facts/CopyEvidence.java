package io.github.aiops.workbench.facts;

import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The current CONTENT projection for one review. No original, rejected value, author or private note. */
@Lazy
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class CopyEvidence {
    public record Term(String lot, String attribute, UUID decisionId, UUID rowId, long sourceVersion,
                       long evidenceRevision, String approvedValue, String unit) {}

    private static final String KEY = " merchant_id = ? and store_id = ? and workspace = 'PRODUCT' and object_id = ? ";
    private final AccessControl access;
    private final JdbcClient jdbc;

    CopyEvidence(AccessControl access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    public List<Catalog.Listing> listings(ObjectKey target) {
        if (target.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Unavailable");
        access.require(target, Field.SUMMARY, Action.READ);
        return jdbc.sql("select mapping, sku, variant, market from copy_review_scope where " + KEY
                        + " order by (mapping = 'L-US') desc, mapping")
                .params(target.merchantId(), target.storeId(), target.objectId()).query(Catalog.Listing.class).list();
    }

    public List<Term> terms(ObjectKey target, String mapping) {
        if (listings(target).stream().noneMatch(l -> l.mapping().equals(mapping))) {
            throw new AccessDeniedException("Unavailable");
        }
        return jdbc.sql("""
                select lot, attribute, decision_id, row_id, coalesce(source_version, 0) as source_version,
                       coalesce(evidence_revision, 0) as evidence_revision, approved_value, unit
                from copy_review_terms where
                """ + KEY + " and mapping = ? order by lot, attribute")
                .params(target.merchantId(), target.storeId(), target.objectId(), mapping).query(Term.class).list();
    }
}
