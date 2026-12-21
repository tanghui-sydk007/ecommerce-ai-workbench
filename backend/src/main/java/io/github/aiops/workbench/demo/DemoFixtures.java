package io.github.aiops.workbench.demo;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.generation.FixedCapability;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Seed through the same runtime services as any other caller. Only the separate migration can grant access. */
@Component
@Profile("demo")
record DemoFixtures(DemoAccounts accounts, AccessControl access, Revisions revisions,
                    Assignments assignments, TransactionTemplate transaction) implements ApplicationRunner {
    @Override
    public void run(ApplicationArguments args) {
        var now = Instant.now();
        for (var merchant : accounts.merchants) {
            seed(merchant.target(Workspace.PRODUCT), DemoAccounts.OP, now.plus(Duration.ofHours(2)));
            seed(merchant.target(Workspace.CASE), DemoAccounts.CS, now.plus(Duration.ofHours(3)));
        }
    }

    private void seed(ObjectKey target, UUID actor, Instant due) {
        DemoAccounts.authenticate(new Identity(target.merchantId(), actor));
        try {
            transaction.executeWithoutResult(status -> {
                if (!access.visible(target.workspace(), Field.SUMMARY, Action.READ).contains(target)
                        || !access.visible(target.workspace(), Field.ORIGINAL, Action.READ).contains(target)
                        || assignments.visible().stream().anyMatch(task -> target.equals(task.target()))) return;
                var capability = FixedCapability.forWorkspace(target.workspace());
                var source = capability.source(target);
                revisions.register(source, new Revisions.Change(UUID.randomUUID(), 0, Revisions.Reason.RECEIVED));
                revisions.cite(target, source, capability.location(), new Revisions.Change(UUID.randomUUID(), 1,
                        target.workspace() == Workspace.PRODUCT ? Revisions.Reason.REVIEW : Revisions.Reason.MISSING_PROOF));
                assignments.initialize(target, actor, due, true);
            });
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
