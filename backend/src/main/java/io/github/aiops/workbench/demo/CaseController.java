package io.github.aiops.workbench.demo;

import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.cases.CaseDesk;
import io.github.aiops.workbench.cases.CaseIntake;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Profile("demo")
@RestController
@RequestMapping("/api/demo/cases")
@Transactional
class CaseController {
    record Inbox(CaseDesk.Queue queue, Map<UUID, String> staff, boolean needsStaff) {}
    record Sync() {}

    private final CaseDesk desk;
    private final DemoAccounts accounts;
    private final JapanInbox feed;

    CaseController(CaseDesk desk, DemoAccounts accounts, JapanInbox feed) {
        this.desk = desk;
        this.accounts = accounts;
        this.feed = feed;
    }

    private ObjectKey key(Identity user, UUID id) {
        return new ObjectKey(user.merchantId(), JapanInbox.SHOP, Workspace.CASE, id);
    }

    private Inbox inbox(Identity user, CaseDesk.Queue queue) {
        return new Inbox(queue, queue.counts() == null ? Map.of() : DemoAccounts.STAFF,
                DemoAccounts.OP.equals(user.subjectId()) && feed.needsStaff());
    }

    @GetMapping
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    Inbox list(@AuthenticationPrincipal Identity user) {
        return inbox(user, desk.queue(feed, user.merchantId(), JapanInbox.SHOP));
    }

    @PostMapping("/sync")
    @Transactional(noRollbackFor = CaseDesk.SyncConflict.class)
    Inbox sync(@AuthenticationPrincipal Identity user, @RequestBody Sync request) {
        return inbox(user, desk.sync(feed, user.merchantId(), JapanInbox.SHOP));
    }

    @GetMapping("/{id}")
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    CaseDesk.Detail detail(@AuthenticationPrincipal Identity user, @PathVariable UUID id) {
        return desk.detail(feed, key(user, id), accounts.merchant(user).materials(), DemoAccounts.colleague(user));
    }

    @PostMapping("/{id}")
    CaseDesk.Detail write(@AuthenticationPrincipal Identity user, @PathVariable UUID id,
                          @RequestBody CaseDesk.Command change) {
        return desk.change(feed, key(user, id), accounts.merchant(user).materials(), DemoAccounts.colleague(user), change);
    }

    @PostMapping("/{id}/assign/{operation}")
    Inbox assign(@AuthenticationPrincipal Identity user, @PathVariable UUID id,
                 @PathVariable Assignments.Operation operation, @RequestBody Assignments.Change change) {
        desk.assign(feed, key(user, id), accounts.merchant(user).materials(), DemoAccounts.colleague(user),
                operation, change);
        return list(user);
    }

    private ResponseEntity<String> file(String name, String text) {
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                .header("Content-Type", "text/plain;charset=UTF-8").body(text);
    }

    @GetMapping("/{id}/attachment")
    ResponseEntity<String> attachment(@AuthenticationPrincipal Identity user, @PathVariable UUID id) {
        var file = desk.download(feed, key(user, id));
        return file(file.filename(), file.text());
    }

    @GetMapping("/{id}/export")
    ResponseEntity<String> export(@AuthenticationPrincipal Identity user, @PathVariable UUID id) {
        return file("contact.txt", desk.export(key(user, id)));
    }

    @GetMapping("/{id}/intake")
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    CaseIntake.Result intake(@AuthenticationPrincipal Identity user, @PathVariable UUID id) {
        return desk.extract(feed, key(user, id));
    }

    @ExceptionHandler(CaseDesk.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
