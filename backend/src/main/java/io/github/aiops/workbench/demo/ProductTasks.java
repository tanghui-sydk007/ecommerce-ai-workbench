package io.github.aiops.workbench.demo;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/** The task and its material ledger have separate grants. Resolve both from the current principal. */
@Profile("demo")
@Component
record ProductTasks(DemoAccounts accounts, Assignments assignments, AccessControl access) {
    ObjectKey read(Identity user, String id) {
        return resolve(user, id, false);
    }

    ObjectKey write(Identity user, String id) {
        return resolve(user, id, true);
    }

    Assignments.Task assignment(Identity user, String id) {
        return assignments.get(accounts.merchant(user).resolve(id));
    }

    private ObjectKey resolve(Identity user, String id, boolean write) {
        var merchant = accounts.merchant(user);
        var task = merchant.resolve(id);
        if (task.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Unavailable");
        if (write) assignments.requireOwner(task);
        else assignments.get(task);
        access.require(task, Field.ORIGINAL, Action.READ);
        return merchant.materials();
    }

    ObjectKey materialEdit(Identity user, String id, boolean model) {
        var target = write(user, id);
        var task = accounts.merchant(user).target(Workspace.PRODUCT);
        access.require(task, Field.ORIGINAL, Action.EDIT);
        if (model) {
            access.require(task, Field.SUMMARY, Action.MODEL_INPUT);
            access.require(task, Field.ORIGINAL, Action.MODEL_INPUT);
        }
        return target;
    }
}
