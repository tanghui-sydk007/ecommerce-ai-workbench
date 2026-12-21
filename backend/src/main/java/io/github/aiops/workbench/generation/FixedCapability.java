package io.github.aiops.workbench.generation;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.aiops.workbench.evidence.Revisions.Anchor;
import io.github.aiops.workbench.evidence.Revisions.Citation;
import io.github.aiops.workbench.evidence.Revisions.DataClass;
import io.github.aiops.workbench.evidence.Revisions.Location;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.evidence.Revisions.Source;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.security.access.AccessDeniedException;

/** Closed catalogue of synthetic documents and read-only capabilities. No prompt or tool comes from the client. */
public enum FixedCapability {
    SPEC(Purpose.SPEC_REVIEW, "manual.read", "spec-v1", "manual-b2", 2, new Location(Anchor.PAGE, 2),
            "B2 批次适用于厚度 15–32 mm 的平直桌板，切换前订单须查实际批次。",
            "B2 批次适用于厚度 15–32 mm 的平直桌板。",
            "B2 说明书第 2 页", "切换前订单须另查实际批次。", "核对厚度上下限与适用批次。"),
    REPLY(Purpose.CUSTOMER_REPLY, "message.read", "reply-v1", "incoming-mail", 1, new Location(Anchor.MESSAGE, 1),
            "I have a 35 mm thick desk. Will the B model fit? My package has not arrived yet.",
            "Could you send a photo of the batch label when your package arrives? "
                    + "We need it to check whether the B model fits your 35 mm desk.",
            "客户来信第 1 封", "尚未确认实物批次，不能承诺安装。", "先追问包装批次，收到证明后再核实。");

    // Keep proposed field names untrusted until the entire manifest matches the closed catalogue.
    public record Proposal(String version, Purpose purpose, Set<String> inputs, String tool, boolean paid, int maxUnits) {
        public Proposal {
            inputs = Set.copyOf(inputs);
        }
    }

    record Template(Purpose purpose, Set<Field> inputs, String tool, String version) {}
    record Response(Citation citation, String text) {}

    final Template template;
    private final UUID document;
    private final long version;
    private final Location location;
    private final String excerpt;
    private final String candidate;
    final String evidence;
    final String unresolved;
    final String nextStep;

    FixedCapability(Purpose purpose, String tool, String templateVersion, String name, long version, Location location,
                    String excerpt, String candidate, String evidence, String unresolved, String nextStep) {
        this.template = new Template(purpose, Set.of(Field.SUMMARY, Field.ORIGINAL), tool, templateVersion);
        this.document = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        this.version = version;
        this.location = location;
        this.excerpt = excerpt;
        this.candidate = candidate;
        this.evidence = evidence;
        this.unresolved = unresolved;
        this.nextStep = nextStep;
    }

    public static FixedCapability forWorkspace(Workspace workspace) {
        return switch (workspace) {
            case PRODUCT -> SPEC;
            case CASE -> REPLY;
        };
    }

    /** A trial can only replay this fixed implementation under a distinct version. It grants no activation. */
    void requireTrial(Proposal proposal) {
        var prefix = template.version().substring(0, template.version().lastIndexOf('v') + 1);
        if (proposal == null || proposal.paid() || proposal.maxUnits() < 1
                || proposal.purpose() != template.purpose() || !template.tool().equals(proposal.tool())
                || !template.inputs().stream().map(Field::name).collect(Collectors.toSet()).equals(proposal.inputs())
                || proposal.version() == null || !proposal.version().startsWith(prefix)
                || !proposal.version().substring(prefix.length()).matches("[1-9][0-9]{0,8}")
                || proposal.version().equals(template.version())) {
            throw new AccessDeniedException("Unsupported local template trial");
        }
    }

    public Source source(ObjectKey target) {
        return new Source(target, document, version, DataClass.DEMO);
    }

    public Location location() {
        return location;
    }

    public String excerpt() {
        return excerpt;
    }

    void check(ObjectKey target, Template requested, Citation input, String text) {
        var expected = source(target);
        if (this != forWorkspace(target.workspace()) || !template.equals(requested)
                || !new Citation(expected, template.purpose(), location).equals(input) || !excerpt.equals(text)) {
            throw new AccessDeniedException("Unsupported template or source");
        }
    }

    Response simulate(Citation input) {
        return new Response(input, candidate);
    }

    String validate(Citation input, Response output) {
        if (!input.equals(output.citation()) || !candidate.equals(output.text())) {
            throw new IllegalArgumentException("Unexpected fixed response");
        }
        return output.text();
    }
}
