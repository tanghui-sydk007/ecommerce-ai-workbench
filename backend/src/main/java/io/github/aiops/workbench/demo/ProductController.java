package io.github.aiops.workbench.demo;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("demo")
@RestController
@RequestMapping("/api/demo/tasks/{id}")
@Transactional
class ProductController {
    private final DemoAccounts accounts;
    private final Assignments assignments;
    private final AccessControl access;
    private final FactImports imports;

    ProductController(DemoAccounts accounts, Assignments assignments, AccessControl access, FactImports imports) {
        this.accounts = accounts;
        this.assignments = assignments;
        this.access = access;
        this.imports = imports;
    }

    private ObjectKey materials(Identity user, String id, boolean write, boolean model) {
        var merchant = accounts.merchant(user);
        var task = merchant.resolve(id);
        if (task.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Unavailable");
        if (write) assignments.requireOwner(task);
        else assignments.get(task);
        access.require(task, Field.ORIGINAL, Action.READ);
        if (write) access.require(task, Field.ORIGINAL, Action.EDIT);
        if (model) {
            access.require(task, Field.SUMMARY, Action.MODEL_INPUT);
            access.require(task, Field.ORIGINAL, Action.MODEL_INPUT);
        }
        return merchant.materials();
    }

    @GetMapping("/imports")
    FactImports.State read(@AuthenticationPrincipal Identity user, @PathVariable String id) {
        return imports.read(materials(user, id, false, false));
    }

    @PostMapping("/imports")
    FactImports.State submit(@AuthenticationPrincipal Identity user, @PathVariable String id,
                             @RequestBody FactImports.Upload upload) {
        var target = materials(user, id, true, upload.format() != FactParser.Format.MANUAL);
        return imports.submit(target, upload);
    }
}
