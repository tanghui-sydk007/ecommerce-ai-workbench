package io.github.aiops.workbench.facts;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Common internal decision lookup. Public previews must project only approved fields. */
@Lazy
@Service
@Transactional
public class FactQuery {
    public enum Use { CURRENT, OWNED, HISTORY }

    public record Query(String mapping, String attribute, Purpose purpose, OffsetDateTime at, Use use, UUID proofId) {
        public Query {
            if (mapping == null || mapping.isBlank() || attribute == null
                    || !Set.of("thickness", "quantity", "color").contains(attribute)
                    || purpose == null || at == null || use == null || use != Use.OWNED && proofId != null) {
                throw new IllegalArgumentException("请核对商品、字段、用途和证明。");
            }
        }
    }

    public record Result(String mapping, String attribute, Purpose purpose, OffsetDateTime at, Use use,
                         long supplyVersion, List<String> lots, List<Decision> decisions, String pending,
                         FactSupply.Window window, UUID proofId) {}

    /** The same limited value is sufficient to evaluate staff and restricted previews. */
    public record Value(Part part, String value, String unit, String level) {
        public static Value from(Decision decision) {
            return new Value(decision.part(), decision.value(), decision.unit(), decision.level());
        }
    }
    public record PublicFacts(String sku, boolean supplied, List<Value> values) {}

    private final Catalog catalog;
    private final Revisions revisions;
    private final FactReviews reviews;
    private final FactSupply supply;
    private final AccessControl access;
    private final JdbcClient jdbc;

    FactQuery(Catalog catalog, Revisions revisions, FactReviews reviews, FactSupply supply,
              AccessControl access, JdbcClient jdbc) {
        this.catalog = catalog;
        this.revisions = revisions;
        this.reviews = reviews;
        this.supply = supply;
        this.access = access;
        this.jdbc = jdbc;
    }

    /** Current ANSWER approvals only. No historical lookup, lot selection, employee credentials or raw rows. */
    @Transactional(readOnly = true)
    public PublicFacts currentPublic(ObjectKey target, String mapping) {
        if (target.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Access denied");
        access.require(target, Field.SUMMARY, Action.READ_PUBLIC);
        record Term(String sku, boolean supplied, Value field) {}
        var terms = jdbc.sql("""
                select sku, supplied, part, approved_value, unit, level
                from public_answer
                where merchant_id = ? and store_id = ? and workspace = 'PRODUCT' and object_id = ? and mapping = ?
                """).params(target.merchantId(), target.storeId(), target.objectId(), mapping)
                .query((rs, n) -> new Term(rs.getString("sku"), rs.getBoolean("supplied"),
                        rs.getString("part") == null ? null : new Value(Part.valueOf(rs.getString("part")),
                                rs.getString("approved_value"), rs.getString("unit"), rs.getString("level")))).list();
        if (terms.isEmpty()) throw new AccessDeniedException("Access denied");
        var values = terms.stream().anyMatch(t -> t.field() == null) ? List.<Value>of()
                : terms.stream().map(Term::field).distinct().toList();
        return new PublicFacts(terms.getFirst().sku(), terms.getFirst().supplied(), values);
    }

    public Result resolve(ObjectKey target, Query query) {
        var listing = catalog.require(target, query.mapping(), Action.READ);
        boolean history = listing.market().equals("HISTORY");
        if (history != (query.use() == Use.HISTORY) || history && query.purpose() != Purpose.INTERNAL
                || query.use() == Use.OWNED && query.purpose() == Purpose.CONTENT) {
            throw new AccessDeniedException("Unavailable");
        }
        // Keep supply, approvals and evidence on the same revision until the caller completes its check.
        revisions.lockForRead(target);
        List<String> lots;
        FactSupply.Window window = null;
        String pending = "";
        long supplyVersion = 0;
        if (query.use() == Use.OWNED) {
            if (query.proofId() == null) {
                lots = List.of();
                pending = "请补充订单行或实物标签的批次证明，不能从下单日期推算。";
            } else {
                var proof = catalog.proofs(target).stream().filter(p -> p.id().equals(query.proofId())
                        && p.mapping().equals(query.mapping())).findFirst()
                        .orElseThrow(() -> new AccessDeniedException("Unavailable"));
                lots = List.of(proof.lot());
            }
        } else if (history) {
            // A reference edition is deliberately independent of any present or shipped lot.
            lots = List.of("");
        } else {
            var state = supply.read(target, query.mapping());
            supplyVersion = state.version();
            window = state.windows().stream()
                    .filter(w -> !query.at().isBefore(w.from()) && (w.until() == null || query.at().isBefore(w.until())))
                    .findFirst().orElse(null);
            if (window == null || !window.active()) {
                lots = List.of();
                pending = window == null ? "请补充该时段的供货范围。" : "供货凭据已撤回，请重新核实。";
                window = null;
            } else {
                lots = window.lots();
            }
        }
        var decisions = new ArrayList<Decision>();
        for (var lot : lots) {
            var applicable = reviews.effective(target, query.mapping(), lot, query.attribute(), query.purpose(), query.at());
            if (applicable.isEmpty()) pending = "缺少适用的字段批准，请核对批次、用途和依据。";
            decisions.addAll(applicable);
        }
        return new Result(query.mapping(), query.attribute(), query.purpose(), query.at(), query.use(),
                supplyVersion, lots, List.copyOf(decisions), pending, window, query.proofId());
    }
}
