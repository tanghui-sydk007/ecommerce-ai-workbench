package io.github.aiops.workbench;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.generation.FixedCapability;
import io.github.aiops.workbench.generation.FixedCapability.Proposal;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.generation.Generations.Conflict;
import io.github.aiops.workbench.generation.Generations.Mode;
import io.github.aiops.workbench.generation.Generations.Status;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R1aTemplateIT extends R1aFixture {
    @Autowired Generations jobs;

    private static final Set<String> ALLOWED = Set.of("SUMMARY", "ORIGINAL");
    private static final Set<String> PRIVATE = Set.of("SUMMARY", "ORIGINAL", "COST");
    private static final Proposal LOCAL = proposal(ALLOWED, false, 1);

    private static Proposal proposal(Set<String> inputs, boolean paid, int units) {
        return new Proposal("spec-v2", Purpose.SPEC_REVIEW, inputs, "manual.read", paid, units);
    }

    private void prepare(int dailyLimit) {
        var capability = FixedCapability.SPEC;
        var source = capability.source(target);
        revisions.register(source, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
        revisions.cite(target, source, capability.location(), new Change(UUID.randomUUID(), 1, Reason.REVIEW));
        admin(editor, db -> db.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit)
                values (?, (clock_timestamp() at time zone 'UTC')::date, ?)
                """).params(editor.merchantId(), dailyLimit).update());
    }

    private void assertUsage(int jobs, int spent) {
        admin(editor, db -> {
            assertEquals(jobs, db.sql("select count(*) from generation_job").query(Integer.class).single());
            assertEquals(jobs, db.sql("select count(*) from generation_attempt").query(Integer.class).single());
            assertEquals(1, db.sql("select count(*) from generation_budget where reserved = 0 and spent = ?")
                    .param(spent).query(Integer.class).single());
        });
    }

    @Test
    void f07DisallowedInputsPaymentOrZeroTrialLimitNeverConsumeTheOldFlowsBudget() {
        // The pack gives a scenario, not a payload. Exercise its combination and each control alone.
        var scenario = input("F07").required("scenario").asString();
        assertTrue(scenario.contains("成本") && scenario.contains("付费") && scenario.contains("预算设为零"));
        prepare(1);
        for (var invalid : List.of(proposal(PRIVATE, true, 0), proposal(PRIVATE, false, 1),
                proposal(ALLOWED, true, 1), proposal(ALLOWED, false, 0))) {
            assertThrows(AccessDeniedException.class, () -> jobs.trial(target, 2, 0, UUID.randomUUID(), invalid));
        }
        assertUsage(0, 0);
        var normal = jobs.start(target, 2, 0, UUID.randomUUID(), Mode.NORMAL).runs().getFirst();
        assertEquals("spec-v1", normal.template());
        assertEquals(Status.READY, normal.status());
        assertTrue(normal.candidate().contains("15–32 mm"));
        assertUsage(1, 1);
    }

    @Test
    void f07TrialIsScopedReplayableAndCannotReplaceOrBeAdoptedAsATeamCandidate() {
        prepare(2);
        var saved = jobs.start(target, 2, 0, UUID.randomUUID(), Mode.NORMAL);
        var request = UUID.randomUUID();
        var test = jobs.trial(target, 2, 0, request, LOCAL);
        assertEquals("spec-v1", test.template());
        assertEquals("spec-v2", test.proposedVersion());
        assertEquals(2, test.evidenceRevision());
        assertEquals(Status.READY, test.status());
        assertEquals(1, test.simulatedUnits());
        assertFalse(test.finishedAt().isBefore(test.startedAt()));
        assertEquals(saved.runs().getFirst().candidate(), test.candidate());
        assertEquals(test, jobs.trial(target, 2, 0, request, LOCAL));
        assertThrows(Conflict.class, () -> jobs.trial(target, 2, 0, request, proposal(ALLOWED, false, 2)));
        assertThrows(Conflict.class, () -> jobs.start(target, 2, 0, request, Mode.NORMAL));
        assertEquals(saved, jobs.read(target));
        assertThrows(Conflict.class, () -> jobs.save(target, 0, UUID.randomUUID(), test.candidate(), test.id()));
        var active = saved.runs().getFirst();
        assertEquals(active.id(), jobs.save(target, 0, UUID.randomUUID(), active.candidate(), active.id()).adoptedRunId());

        login(new Identity(UUID.randomUUID(), editor.subjectId()));
        assertThrows(AccessDeniedException.class, () -> jobs.trial(target, 2, 0, request, LOCAL));
        login(editor);
        admin(editor, db -> db.sql("""
                delete from object_access where subject_id = ? and object_id = ?
                    and field_name = 'ORIGINAL' and operation = 'MODEL_INPUT'
                """).params(editor.subjectId(), target.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> jobs.trial(target, 2, 0, request, LOCAL));
        assertEquals(active.candidate(), jobs.read(target).draft());
        assertUsage(2, 2);
    }

    @Test
    void f07TrialLimitCannotOverrideMerchantBudgetOrBlockManualEditing() {
        prepare(0);
        var id = UUID.randomUUID();
        var none = jobs.trial(target, 2, 0, id, LOCAL);
        assertEquals(Status.NO_BUDGET, none.status());
        assertNull(none.candidate());
        assertEquals(0, none.simulatedUnits());
        assertEquals(none, jobs.trial(target, 2, 0, id, LOCAL));
        assertTrue(jobs.read(target).runs().isEmpty());
        assertEquals("手工稿", jobs.save(target, 0, UUID.randomUUID(), "手工稿", null).draft());
        assertUsage(1, 0);
    }
}
