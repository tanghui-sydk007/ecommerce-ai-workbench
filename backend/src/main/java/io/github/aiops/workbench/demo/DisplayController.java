package io.github.aiops.workbench.demo;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.aiops.workbench.content.DisplayDesk;
import io.github.aiops.workbench.security.AccessControl.Identity;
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
    record Page(@JsonUnwrapped DisplayDesk.State state, Map<UUID, String> staff) {}

    private final ProductTasks tasks;
    private final DisplayDesk desk;

    DisplayController(ProductTasks tasks, DisplayDesk desk) {
        this.tasks = tasks;
        this.desk = desk;
    }

    @GetMapping
    Page read(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestParam String mapping) {
        return new Page(desk.read(tasks.read(user, id), mapping), DemoAccounts.STAFF);
    }

    @GetMapping("/observations/{reference}")
    DisplayDesk.Observation observation(@AuthenticationPrincipal Identity user, @PathVariable String id,
                                        @PathVariable UUID reference, @RequestParam String mapping) {
        return desk.observation(tasks.read(user, id), mapping, reference);
    }

    @PostMapping
    Page update(@AuthenticationPrincipal Identity user, @PathVariable String id, @RequestBody DisplayDesk.Change change) {
        return new Page(desk.apply(tasks.materialEdit(user, id, false), change), DemoAccounts.STAFF);
    }

    @ExceptionHandler(DisplayDesk.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
