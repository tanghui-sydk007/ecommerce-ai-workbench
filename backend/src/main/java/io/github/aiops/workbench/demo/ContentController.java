package io.github.aiops.workbench.demo;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.github.aiops.workbench.advice.AnswerPreview;
import io.github.aiops.workbench.content.CopyDesk;
import io.github.aiops.workbench.content.CutoverChecklist;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
    record CopyPage(@JsonUnwrapped CopyDesk.State state, Map<UUID, String> staff, List<String> editableShops) {}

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

    @GetMapping("/copies")
    CopyPage read(@AuthenticationPrincipal Identity user, @PathVariable String id,
                  @RequestParam(required = false) String mapping) {
        var target = tasks.read(user, id);
        return new CopyPage(copies.read(target, mapping), DemoAccounts.STAFF,
                tasks.mine(user, id) ? copies.editableShops(target) : List.of());
    }

    @PostMapping("/copies")
    CopyPage update(@AuthenticationPrincipal Identity user, @PathVariable String id,
                    @RequestBody CopyDesk.Change change) {
        var target = switch (change.operation()) {
            case GENERATE, TIMEOUT -> tasks.materialEdit(user, id, true);
            case CONFIRM -> tasks.read(user, id); // Independent shop reviewer. CopyDesk checks the exact grant.
            default -> tasks.write(user, id);
        };
        return new CopyPage(copies.apply(target, change), DemoAccounts.STAFF,
                tasks.mine(user, id) ? copies.editableShops(target) : List.of());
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
