package io.github.aiops.workbench.demo;

import java.util.EnumSet;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.demo.DemoDesk.Desk;
import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/demo")
@Profile("demo")
class DemoController {
    record Handoff(UUID requestId, long revision, Assignments.Reason reason) {}
    record Start(UUID requestId, long evidenceRevision, Long version, Generations.Mode mode) {}
    record Save(UUID requestId, Long version, String draft, UUID adoptedRunId) {}
    record Receipt(UUID runId) {}

    private final DemoAccounts accounts;
    private final AccessControl access;
    private final Assignments assignments;
    private final Generations generations;
    private final DemoDesk desk;
    private final TransactionTemplate transaction;

    DemoController(DemoAccounts accounts, AccessControl access, Assignments assignments,
                   Generations generations, DemoDesk desk, TransactionTemplate transaction) {
        this.accounts = accounts;
        this.access = access;
        this.assignments = assignments;
        this.generations = generations;
        this.desk = desk;
        this.transaction = transaction;
    }

    @GetMapping("/desk")
    Desk read(@AuthenticationPrincipal Identity user) {
        return desk.read(user);
    }

    @PostMapping("/tasks/{id}/{action:claim|transfer|release}")
    Desk handoff(@AuthenticationPrincipal Identity user, @PathVariable String id,
                 @PathVariable String action, @RequestBody Handoff request) {
        if (request.requestId() == null || !EnumSet.of(Assignments.Reason.HANDOFF, Assignments.Reason.CORRECTION,
                Assignments.Reason.ABSENCE, Assignments.Reason.REASSIGNED).contains(request.reason())) {
            throw new IllegalArgumentException();
        }
        ObjectKey target = accounts.merchant(user).resolve(id);
        var change = new Assignments.Change(request.requestId(), request.revision(), request.reason());
        transaction.executeWithoutResult(status -> {
            access.require(target, Field.ORIGINAL, Action.READ);
            switch (action) {
                case "claim" -> assignments.claim(target, change);
                case "transfer" -> assignments.transfer(target, DemoAccounts.colleague(user), change);
                case "release" -> assignments.release(target, change);
                default -> throw new IllegalArgumentException();
            }
        });
        return desk.read(user);
    }

    @PostMapping("/tasks/{id}/start")
    Desk start(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestBody Start request) {
        if (request.version() == null || request.evidenceRevision() < 1) throw new IllegalArgumentException();
        ObjectKey target = accounts.merchant(user).resolve(id);
        generations.start(target, request.evidenceRevision(), request.version(), request.requestId(), request.mode(),
                () -> assignments.requireOwner(target));
        return desk.read(user);
    }

    @PostMapping("/tasks/{id}/save")
    Desk save(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestBody Save request) {
        if (request.version() == null) throw new IllegalArgumentException();
        ObjectKey target = accounts.merchant(user).resolve(id);
        transaction.executeWithoutResult(status -> {
            assignments.requireOwner(target);
            generations.save(target, request.version(), request.requestId(), request.draft(), request.adoptedRunId());
        });
        return desk.read(user);
    }

    @PostMapping("/tasks/{id}/late")
    Desk late(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestBody Receipt request) {
        if (request.runId() == null) throw new IllegalArgumentException();
        ObjectKey target = accounts.merchant(user).resolve(id);
        transaction.executeWithoutResult(status -> {
            assignments.requireOwner(target);
            generations.late(target, request.runId());
        });
        return desk.read(user);
    }

}

@Profile("demo")
@RestControllerAdvice(basePackageClasses = DemoController.class)
class DemoErrors {
    @ExceptionHandler({Assignments.Conflict.class, Generations.Conflict.class, CopyDesk.Conflict.class,
            FactImports.Conflict.class, Revisions.Conflict.class, FactReviews.Conflict.class, FactSupply.Conflict.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}

    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    void denied() {}

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    void invalid() {}
}
