package io.github.aiops.workbench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.ZipFile;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Decision;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactReviews.Resolution;
import io.github.aiops.workbench.facts.FactSupply;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.aiops.workbench.ProductFixture.login;

/** One fresh tenant and real, separately committed operations per scenario. Read only the input partition. */
@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
abstract class R1aFixture {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNode CONTEXT = JSON.readTree(read("context.json"));
    private static final JsonNode CASES = JSON.readTree(read("cases.json"));
    private static final JsonNode EXTRA = JSON.readTree(read("additional-cases.json")).required("cases");

    private static String read(String name) {
        try (var zip = new ZipFile(Path.of("..", "AI运营工作台-验收样例.zip").toFile())) {
            var entry = zip.getEntry("inputs/" + name);
            if (entry == null) throw new AssertionError("Missing input " + name);
            try (var stream = zip.getInputStream(entry)) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static JsonNode context() {
        return CONTEXT.deepCopy();
    }

    static JsonNode input(String id) {
        for (var item : id.startsWith("F") ? EXTRA : CASES) {
            if (item.required("id").asString().equals(id)) return item.deepCopy();
        }
        throw new AssertionError("Missing case " + id);
    }

    static JsonNode params(String id) {
        return input(id).required("params");
    }

    private static String sourcePath(String id) {
        return CONTEXT.required("sources").valueStream().filter(d -> d.required("id").asString().equals(id))
                .findFirst().orElseThrow().required("path").asString();
    }

    static String guide(String id) {
        return read(sourcePath(id));
    }

    final Identity editor = new Identity(UUID.randomUUID(), UUID.randomUUID());
    final Identity auditor = new Identity(editor.merchantId(), UUID.randomUUID());
    final Identity buyer = new Identity(editor.merchantId(), UUID.randomUUID());
    final ObjectKey target = new ObjectKey(editor.merchantId(), UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
    @Autowired FactSupply supply;
    @Autowired Catalog catalog;
    @Autowired Revisions revisions;
    @Autowired Flyway flyway;

    void admin(Identity actor, Consumer<JdbcClient> work) {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var db = JdbcClient.create(source);
            db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(actor.merchantId().toString(), actor.subjectId().toString()).query((rs, n) -> true).single();
            work.accept(db);
        });
    }

    void provision(Identity actor) {
        admin(actor, db -> ProductFixture.provision(db, actor, target));
    }

    void grantBuyer() {
        var us = catalog.scope(target, "L-US", Action.READ);
        admin(buyer, db -> {
            for (var object : List.of(target, us)) {
                db.sql("""
                        insert into object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                        values (?, ?, ?, 'PRODUCT', ?, 'SUMMARY', 'READ_PUBLIC')
                        """).params(buyer.merchantId(), buyer.subjectId(), object.storeId(), object.objectId()).update();
            }
        });
    }

    @BeforeEach
    void empty() {
        admin(editor, db -> {
            ProductFixture.provision(db, editor, target);
            db.sql("delete from object_access where subject_id = ? and operation not in ('READ','EDIT','MODEL_INPUT','EXPORT')")
                    .param(editor.subjectId()).update();
        });
        admin(auditor, db -> {
            ProductFixture.provision(db, auditor, target);
            db.sql("delete from object_access where subject_id = ? and operation not in ('READ','REVIEW')")
                    .param(auditor.subjectId()).update();
        });
        login(editor);
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    Row row(String ref) {
        return imports.read(target).batches().stream().flatMap(batch -> batch.rows().stream())
                .filter(r -> (r.recordKey().contains("#") ? r.recordKey() : r.recordKey() + "#" + r.line()).equals(ref))
                .findFirst().orElseThrow(() -> new AssertionError("Missing source " + ref));
    }

    FactImports.State uploadGuide(String id) {
        var name = Path.of(sourcePath(id)).getFileName().toString();
        return imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(),
                name, name.endsWith(".csv") ? Format.CSV : Format.TEXT, guide(id), null));
    }

    void documents() {
        for (var doc : params("E01").required("docs")) uploadGuide(doc.asString());
    }

    void conflict() {
        documents();
        var start = OffsetDateTime.parse(params("E03").required("scope").required("effective_from").asString());
        // The manuals specify an edition, not a physical lot. Register stock independently from the input catalogue.
        StringBuilder stock = new StringBuilder("record,mapping,lot,attribute,value\n");
        for (var product : CONTEXT.required("catalog")) {
            if (!product.required("merchant").asString().equals("m1")) continue;
            var mapping = product.required("mapping").asString();
            stock.append("stock-").append(mapping).append(',').append(mapping).append(',')
                    .append(product.required("stock_lots").required(0).asString()).append(",note,供货登记\n");
        }
        var materials = imports.submit(target, new FactImports.Upload(UUID.randomUUID(), imports.read(target).version(),
                "stock.csv", Format.CSV, stock.toString(), null));
        login(auditor);
        reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), 0, materials.version(), row("A1#2").id(),
                "H-A", "", ActionType.APPROVE, Part.FULL, List.of(Purpose.INTERNAL), start, null, "旧款内部核对", null));
        for (var listing : materials.batches().getFirst().rows()) {
            var mapping = listing.recordKey().substring("stock-".length());
            supply.update(target, new FactSupply.Change(UUID.randomUUID(), 0, mapping, List.of(listing.lot()),
                    start, null, listing.id(), "目录中登记的现售批次"));
            // Revision 1 records a return for clarification. It must grant neither public use.
            reviews.decide(target, new FactReviews.Change(UUID.randomUUID(), 0, materials.version(), row("B1#2").id(),
                    mapping, listing.lot(), ActionType.RETURN, Part.FULL, List.of(Purpose.CONTENT, Purpose.ANSWER),
                    start, null, "两份来源上限不同，退回复核", null));
        }
        login(editor);
    }

    Resolution resolution(JsonNode params) {
        var scope = params.required("scope");
        // Only the upper limits differ. The accepted manual gives the full interval, endpoints and precautions.
        if (!scope.required("attribute").asString().equals("max_mm")
                || !scope.required("type").asString().equals("initial")
                || !scope.required("visibility").asString().equals("approved_public_fields")
                || scope.required("lots").size() != 1) throw new AssertionError("Unsupported resolution scope");
        var mappings = scope.required("shops").valueStream().map(shop -> CONTEXT.required("catalog").valueStream()
                .filter(l -> l.required("merchant").asString().equals("m1") && l.required("shop").equals(shop)
                        && l.required("edition").equals(params.required("edition")))
                .findFirst().orElseThrow().required("mapping").asString()).toList();
        var until = scope.required("effective_until");
        var key = UUID.nameUUIDFromBytes(params.required("key").asString().getBytes(StandardCharsets.UTF_8));
        return new Resolution(key, params.required("if_revision").asLong(), imports.read(target).version(),
                row(params.required("accept").asString()).id(), row(params.required("reject").asString()).id(),
                mappings, scope.required("lots").required(0).asString(), Part.FULL,
                List.of(Purpose.CONTENT, Purpose.ANSWER), OffsetDateTime.parse(scope.required("effective_from").asString()),
                until.isNull() ? null : OffsetDateTime.parse(until.asString()), params.required("why").asString(),
                scope.required("condition").asString());
    }

    List<Decision> approved() {
        conflict();
        login(auditor);
        var decisions = reviews.resolve(target, resolution(params("E03")));
        login(editor);
        return decisions;
    }
}
