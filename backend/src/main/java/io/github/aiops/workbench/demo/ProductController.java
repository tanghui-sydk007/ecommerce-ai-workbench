package io.github.aiops.workbench.demo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactParser;
import io.github.aiops.workbench.facts.FactQuery;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("demo")
@RestController
@RequestMapping("/api/demo/tasks/{id}")
@Transactional
class ProductController {
    record Review(String mapping, UUID actorId, Map<UUID, String> staff, List<Catalog.Listing> listings,
                  List<Catalog.Proof> proofs, FactImports.State imports, FactReviews.State reviews,
                  FactSupply.State supply) {}

    private final ProductTasks tasks;
    private final FactImports imports;
    private final Catalog catalog;
    private final FactReviews reviews;
    private final FactSupply supply;
    private final FactQuery query;

    ProductController(ProductTasks tasks, FactImports imports, Catalog catalog, FactReviews reviews,
                      FactSupply supply, FactQuery query) {
        this.tasks = tasks;
        this.imports = imports;
        this.catalog = catalog;
        this.reviews = reviews;
        this.supply = supply;
        this.query = query;
    }

    @GetMapping("/imports")
    FactImports.State read(@AuthenticationPrincipal Identity user, @PathVariable String id) {
        return imports.read(tasks.read(user, id));
    }

    @PostMapping("/imports")
    FactImports.State submit(@AuthenticationPrincipal Identity user, @PathVariable String id,
                             @RequestBody FactImports.Upload upload) {
        var target = tasks.importTarget(user, id, upload.format() != FactParser.Format.MANUAL);
        return imports.submit(target, upload);
    }

    @GetMapping("/review")
    Review review(@AuthenticationPrincipal Identity user, @PathVariable String id,
                  @RequestParam(required = false) String mapping) {
        return state(user, tasks.read(user, id), mapping);
    }

    @PostMapping("/decisions")
    Review decide(@AuthenticationPrincipal Identity user, @PathVariable String id,
                  @RequestBody FactReviews.Change change) {
        var target = tasks.write(user, id);
        reviews.decide(target, change);
        return state(user, target, change.mapping());
    }

    @PostMapping("/supply")
    Review supply(@AuthenticationPrincipal Identity user, @PathVariable String id,
                  @RequestBody FactSupply.Change change) {
        var target = tasks.write(user, id);
        supply.update(target, change);
        return state(user, target, change.mapping());
    }

    @PostMapping("/resolve")
    FactQuery.Result resolve(@AuthenticationPrincipal Identity user, @PathVariable String id,
                             @RequestBody FactQuery.Query input) {
        return query.resolve(tasks.read(user, id), input);
    }

    private Review state(Identity user, ObjectKey target, String mapping) {
        var listings = catalog.visible(target);
        if (listings.isEmpty()) throw new AccessDeniedException("Unavailable");
        var selected = mapping == null ? listings.getFirst().mapping() : mapping;
        var staff = Map.of(DemoAccounts.OP, "林夏", DemoAccounts.CS, "陈默");
        return new Review(selected, user.subjectId(), staff, listings, catalog.proofs(target),
                imports.read(target), reviews.read(target, selected), supply.read(target, selected));
    }
}
