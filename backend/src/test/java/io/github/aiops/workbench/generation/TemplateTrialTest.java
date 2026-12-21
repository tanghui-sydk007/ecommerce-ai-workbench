package io.github.aiops.workbench.generation;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.generation.FixedCapability.Proposal;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class TemplateTrialTest {
    @Test
    void rejectUnsafeManifestsBeforeFetchingAnySourceOrSpendingARatePermit() {
        var access = mock(AccessControl.class);
        var revisions = mock(Revisions.class);
        var rate = mock(GenerationRateLimit.class);
        var jdbc = mock(JdbcClient.class);
        var transaction = mock(TransactionTemplate.class);
        var executor = new Generations(access, revisions, rate, jdbc, transaction);
        var target = new ObjectKey(UUID.randomUUID(), UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
        var inputs = Set.of("SUMMARY", "ORIGINAL");
        var purpose = Purpose.SPEC_REVIEW;
        for (var rejected : List.of(
                new Proposal("spec-v2", purpose, Set.of("SUMMARY", "ORIGINAL", "COST"), "manual.read", false, 1),
                new Proposal("spec-v2", purpose, inputs, "manual.read", true, 1),
                new Proposal("spec-v2", purpose, inputs, "manual.read", false, 0),
                new Proposal("spec-v2", purpose, inputs, "publish", false, 1),
                new Proposal("spec-v1", purpose, inputs, "manual.read", false, 1),
                new Proposal("reply-v2", purpose, inputs, "manual.read", false, 1),
                new Proposal("spec-v2", Purpose.CUSTOMER_REPLY, inputs, "manual.read", false, 1))) {
            assertThrows(AccessDeniedException.class, () -> executor.trial(target, 1, 0, UUID.randomUUID(), rejected));
        }
        verifyNoInteractions(access, revisions, rate, jdbc, transaction);
    }
}
