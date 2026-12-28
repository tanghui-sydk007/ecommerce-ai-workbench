package io.github.aiops.workbench.content;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.aiops.workbench.facts.Catalog.Listing;

import static io.github.aiops.workbench.content.DisplaySource.*;

/** One authorized location and one purpose. Rebuilt in recording order, ranked by observation time. */
public final class DisplayReview {
    public enum Status { UNVERIFIED, MATCH, MISMATCH, UNCLEAR, CONFLICT }
    public record Finding(Kind delivery, String receiptAt, Status current, Status display, String value,
                          String asOf, boolean missing, boolean eligible, boolean closed, int reopened) {}

    private final Listing listing;
    private final Target target;
    private final Instant start;
    private final Instant end;
    private Evidence receipt;
    private Evidence observation;
    private final Map<EventKey, Evidence> observations = new HashMap<>();
    private final Set<EventKey> receipts = new HashSet<>();
    private final Set<String> revisions = new HashSet<>();
    private final Set<String> operations = new HashSet<>();
    private boolean receiptConflict;
    private boolean conflict;
    private boolean review;
    private boolean missing = true;
    private boolean closed;
    private int reopened;

    DisplayReview(Listing listing, Target target, Instant end) {
        this(listing, target, instant(target.changedAt()), end);
    }

    DisplayReview(Listing listing, Target target, Instant start, Instant end) {
        this.listing = listing;
        this.target = target;
        this.start = start;
        this.end = end;
    }

    private Status current() {
        if (conflict) return Status.CONFLICT;
        if (observation == null) return review ? Status.UNCLEAR : Status.UNVERIFIED;
        return target.expected().equals(observation.value()) ? Status.MATCH : Status.MISMATCH;
    }

    private boolean linked(Evidence item) {
        return target.goal() == Goal.CURRENT || target.revision().equals(item.observedRevision())
                && (!supplied(item.operation()) || target.operation().equals(item.operation()));
    }

    // The same winning original as finding(), including its time-window and dispute checks.
    Evidence currentObservation() {
        return conflict ? null : observation;
    }

    // The same reading can establish the present value even when its revision is disputed.
    private boolean revisionConflict() {
        return target.goal() != Goal.CURRENT && (revisions.size() > 1 || operations.size() > 1);
    }

    // Only originals actually admitted to the latest time group can corroborate its result.
    // A weaker clue cannot borrow a revision from a later proof at the same instant.
    boolean supports(Evidence original) {
        var current = currentObservation();
        return current != null && original != null && observations.get(original.key()) == original
                && original.value().equals(current.value())
                && Objects.toString(original.observedRevision(), "").equals(Objects.toString(current.observedRevision(), ""))
                && linked(original) == linked(current)
                && (!supplied(original.operation()) || !supplied(current.operation())
                    || original.operation().equals(current.operation()));
    }

    Finding finding() {
        Kind delivery = receipt == null || receiptConflict ? Kind.UNKNOWN : receipt.kind();
        Status current = current();
        Status display = revisionConflict() ? Status.CONFLICT
                : observation == null || conflict || linked(observation) ? current : Status.UNVERIFIED;
        boolean eligible = display == Status.MATCH && (target.goal() != Goal.BOTH || delivery == Kind.ACCEPTED);
        return new Finding(delivery, receipt == null ? null : receipt.observedAt(), current, display,
                observation == null || conflict ? null : observation.value(),
                observation == null ? null : observation.observedAt(), missing, eligible, closed, reopened);
    }

    void close() {
        if (closed || !finding().eligible()) throw new IllegalArgumentException("目标尚未核实或已完成。");
        closed = true;
    }

    String record(Evidence item, boolean disputed) {
        // A conflicting revision of the proof in use invalidates it even when it claims an earlier time.
        if (disputed) {
            if (observations.containsKey(item.key())) conflict = true;
            if (receipts.contains(item.key())) receiptConflict = true;
        }
        String note = consider(item, disputed);
        if (closed && !finding().eligible()) {
            closed = false;
            reopened++;
        }
        return note;
    }

    private String consider(Evidence item, boolean disputed) {
        String exclusion = item.excluded(listing, target);
        if (exclusion != null) return exclusion;
        var at = instant(item.observedAt());
        if (item.kind() != Kind.OBSERVATION) {
            if (item.method() == Method.TRANSCRIPT) return "转写不能证明操作结果";
            if (at.isBefore(start) && item.kind() != Kind.EXPORTED && item.kind() != Kind.UNDELIVERED) {
                return "早于本次操作";
            }
            int order = receipt == null ? 1 : at.compareTo(instant(receipt.observedAt()));
            if (order < 0) return "较早回执，仅补历史";
            if (order > 0) {
                receiptConflict = false;
                receipts.clear();
            }
            receipts.add(item.key());
            receiptConflict |= disputed || order == 0 && receipt.kind() != item.kind();
            receipt = item;
            if (receiptConflict) return "回执矛盾，待复核";
            return "仅记录交付与提交";
        }
        if (start != null && !at.isAfter(start)) return "未晚于变更，仅补历史";
        if (end != null && !at.isBefore(end)) return "已进入下一变更时段";
        missing = false;
        if (item.method() == Method.TRANSCRIPT || item.coverage() != Coverage.CLEAR || !supplied(item.value())) {
            review = true;
            if (item.method() == Method.TRANSCRIPT && supplied(item.value())) {
                return (target.expected().equals(item.value()) ? "转写文字相符" : "转写文字不符") + "，需核对原件";
            }
            return "未看清完整位置，需人工复核";
        }

        int order = observation == null ? 1 : at.compareTo(instant(observation.observedAt()));
        if (order < 0) return "较早观察，仅补历史";
        // Compare the whole latest time group. A row without a revision cannot erase two competing revisions.
        if (order > 0) {
            conflict = false;
            observations.clear();
            revisions.clear();
            operations.clear();
        }
        observations.put(item.key(), item);
        if (supplied(item.observedRevision())) revisions.add(item.observedRevision());
        if (supplied(item.operation())) operations.add(item.operation());
        conflict |= disputed || order == 0 && !item.value().equals(observation.value());
        if (order > 0 || linked(item)) observation = item;
        if (conflict) return "证据矛盾，待复核";
        if (revisionConflict()) return "现状读数一致，修订或操作有冲突，待复核";
        return linked(item) ? "已核对目标位置" : "仅能说明当时现状，不能指认本次修订";
    }
}
