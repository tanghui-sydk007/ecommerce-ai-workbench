package io.github.aiops.workbench.demo;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CutoverChecklist;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Internal-only operations. The client can choose a replay time for a question, never for a delivery. */
@Profile("demo")
@RestController
@RequestMapping("/api/demo/tasks/{id}")
@Transactional
class ContentController {
    record Directory(List<Catalog.Listing> listings, List<Catalog.Proof> proofs) {}
    record CopyPage(@JsonUnwrapped CopyDesk.State state, Map<UUID, String> staff, List<String> editableShops,
                    long assignmentRevision) {}

    private final ProductTasks tasks;
    private final Catalog catalog;
    private final CopyDesk copies;
    private final AnswerPreview answers;

    ContentController(ProductTasks tasks, Catalog catalog, CopyDesk copies, AnswerPreview answers) {
        this.tasks = tasks;
        this.catalog = catalog;
        this.copies = copies;
        this.answers = answers;
    }

    @GetMapping("/cutover")
    CutoverChecklist cutover(@AuthenticationPrincipal Identity user, @PathVariable String id) {
        return copies.cutover(tasks.read(user, id));
    }

    // The assignment, grants and displayed text must describe one database snapshot.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping("/copies")
    CopyPage read(@AuthenticationPrincipal Identity user, @PathVariable String id,
                  @RequestParam(required = false) String mapping) {
        var target = tasks.read(user, id);
        return page(target, tasks.assignment(user, id), copies.read(target, mapping));
    }

    @PostMapping("/copies")
    CopyPage update(@AuthenticationPrincipal Identity user, @PathVariable String id,
                    @RequestBody CopyDesk.Change change) {
        var target = switch (change.operation()) {
            case GENERATE, TIMEOUT -> tasks.materialEdit(user, id, true);
            case CONFIRM -> tasks.read(user, id); // Independent shop reviewer. CopyDesk checks the exact grant.
            default -> tasks.write(user, id);
        };
        // For SAVE, tasks.write holds the assignment lock through copies.apply. An owner can
        // hand off and reclaim without changing either shop's content version.
        var assignment = tasks.assignment(user, id);
        if (change.operation() == CopyDesk.Operation.SAVE) {
            if (change.assignmentRevision() == null) throw new IllegalArgumentException("缺少手稿的指派版本");
            if (change.assignmentRevision() != assignment.revision()) throw new CopyDesk.Conflict();
        }
        return page(target, assignment, copies.apply(target, change));
    }

    private CopyPage page(ObjectKey target, Assignments.Task assignment, CopyDesk.State state) {
        return new CopyPage(state, DemoAccounts.STAFF, assignment.mine() ? copies.editableShops(target) : List.of(),
                assignment.revision());
    }

    @GetMapping("/copies/{mapping}/files/{fileId}")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal Identity user, @PathVariable String id,
                                    @PathVariable String mapping, @PathVariable UUID fileId) {
        var file = copies.download(tasks.read(user, id), mapping, fileId);
        var attachment = ContentDisposition.attachment().filename(file.name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, attachment.toString())
                .body(file.body().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/questions")
    Directory directory(@AuthenticationPrincipal Identity user, @PathVariable String id) {
        var target = tasks.read(user, id);
        return new Directory(catalog.visible(target), catalog.proofs(target));
    }

    @PostMapping("/questions")
    AnswerPreview.Result preview(@AuthenticationPrincipal Identity user, @PathVariable String id,
                                 @RequestBody AnswerPreview.Question question) {
        return answers.ask(tasks.read(user, id), question);
    }
}
