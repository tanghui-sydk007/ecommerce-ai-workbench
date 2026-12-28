package io.github.aiops.workbench.demo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("demo")
@RestController
@RequestMapping("/api/demo/tasks/{id}/display")
@Transactional
class DisplayController {
    record Page(@JsonUnwrapped DisplayDesk.State state, Map<UUID, String> staff, List<UUID> caseReviewTargets) {}

    private final ProductTasks tasks;
    private final DisplayDesk desk;

    private final UsDisplay cases;

    DisplayController(ProductTasks tasks, DisplayDesk desk, UsDisplay cases) {
        this.tasks = tasks;
        this.desk = desk;
        this.cases = cases;
    }

    private Page page(ObjectKey material, DisplayDesk.State state) {
        // Only signal supported locations, never whether there is a case or who owns it.
        var supported = cases.supports(material, state.mapping());
        var targets = state.items().stream().filter(i -> supported && UsDisplay.POSITION.equals(i.target().location())
                        && UsDisplay.LOCALE.equals(i.target().locale()))
                .map(DisplayDesk.Item::id).toList();
        return new Page(state, DemoAccounts.STAFF, targets);
    }

    @GetMapping
    Page read(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestParam String mapping) {
        var material = tasks.read(user, id);
        return page(material, desk.read(material, mapping));
    }

    @GetMapping("/observations/{reference}")
    DisplayDesk.Observation observation(@AuthenticationPrincipal Identity user, @PathVariable String id,
                                        @PathVariable UUID reference, @RequestParam String mapping) {
        return desk.observation(tasks.read(user, id), mapping, reference);
    }

    @PostMapping
    Page update(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestBody DisplayDesk.Change change) {
        var material = tasks.materialEdit(user, id, false);
        var result = desk.apply(material, change);
        // A synchronous dependent review can wait on a case lock after the append.
        tasks.materialEdit(user, id, false);
        return page(material, result);
    }

    @ExceptionHandler(DisplayDesk.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
