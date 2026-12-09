package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** How {@code coord-get-entry} prints a {@link EntryView}: {@code name: value} lines, or one JSON document. */
public final class EntryViewFormat {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String INDENT = "  ";
    private static final String UNTAGGED = "untagged";

    private EntryViewFormat() {
    }

    /** The human text: one {@code name: value} line per field, list fields as indented lines under their name. */
    public static String text(EntryView view) {
        EntryView.Cells cells = view.cells();
        List<String> lines = new ArrayList<>(List.of("id: " + cells.id(), "line: " + cells.line(),
                "goal: " + cells.goal(), "status: " + cells.status(), "tree: " + cells.tree(), "sha: " + cells.sha(),
                "verify: " + cells.verify(), "next action: " + cells.nextAction(),
                "class: " + classText(view.entryClass())));
        serves(view.serves(), lines);
        lines.add("why: " + (view.why().isEmpty() ? "-" : view.why()));
        lines.add("modules: " + (view.modules().isEmpty() ? "-" : String.join(", ", view.modules())));
        blockedBy(view.blockedBy(), lines);
        findings(view.findings(), lines);
        entry(view.entry(), lines);
        return String.join("\n", lines);
    }

    private static void entry(EntryView.@Nullable EntryFile entry, List<String> lines) {
        if (entry == null) {
            return;
        }
        lines.add("entry: " + entry.cell() + (entry.exists() ? "" : " (missing: " + entry.path() + ")"));
        if (entry.exists()) {
            lines.add("entry body:");
            lines.add(entry.body().stripTrailing());
        }
    }

    private static String classText(EntryView.ClassView view) {
        EntryClass parsed = view.parsed();
        if (view.untagged()) {
            return UNTAGGED;
        }
        if (parsed == null) {
            return "malformed '" + view.cell() + "'";
        }
        if (parsed.kind() != EntryClass.Kind.FIXED_DATE) {
            return parsed.kind().token();
        }
        String fixed = "fixed-date due " + parsed.due() + " est " + parsed.estimateDays() + "d, ";
        return fixed + (view.latestStart() == null ? view.startUnknownReason() : "latest start " + view.latestStart());
    }

    private static void serves(EntryView.ServesView serves, List<String> lines) {
        if (serves.untagged() || serves.none()) {
            lines.add("serves: " + (serves.none() ? "none" : UNTAGGED));
            return;
        }
        lines.add("serves:" + (serves.registryEmpty() ? " (registry empty: the documents declare no ids)" : ""));
        serves.ids().forEach(serve -> lines.add(INDENT + serveText(serve)));
    }

    private static String serveText(EntryView.Serve serve) {
        if (!serve.resolved()) {
            return serve.id() + ": unresolved";
        }
        return serve.id() + ": " + serve.kind() + ", " + serve.status() + ", "
                + (serve.outcome() ? "outcome" : "not an outcome") + " - " + serve.title();
    }

    private static void blockedBy(EntryView.BlockedBy blockedBy, List<String> lines) {
        if (blockedBy.isEmpty()) {
            lines.add("blocked-by: -");
            return;
        }
        lines.add("blocked-by:");
        blockedBy.rows().forEach(row -> lines.add(INDENT + row.id() + ": "
                + (row.known() ? row.status() : "unknown row id")));
        optional("owner: ", blockedBy.owner(), lines);
        optional("until: ", blockedBy.until(), lines);
    }

    private static void optional(String label, @Nullable String value, List<String> lines) {
        if (value != null) {
            lines.add(INDENT + label + value);
        }
    }

    private static void findings(List<CoordPlanLint.Finding> findings, List<String> lines) {
        if (findings.isEmpty()) {
            lines.add("findings: none");
            return;
        }
        lines.add("findings:");
        findings.forEach(finding -> lines.add(INDENT + (finding.warning() ? "warning: " : "") + finding));
    }

    /** The {@code --json} document. */
    public static ObjectNode json(EntryView view) {
        EntryView.Cells cells = view.cells();
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", cells.id()).put("line", cells.line()).put("goal", cells.goal()).put("status", cells.status())
                .put("tree", cells.tree()).put("sha", cells.sha()).put("verify", cells.verify())
                .put("nextAction", cells.nextAction());
        classJson(view.entryClass(), node);
        node.set("serves", servesJson(view.serves()));
        node.put("servesNone", view.serves().none()).put("servesRegistryEmpty", view.serves().registryEmpty())
                .put("why", view.why());
        ArrayNode modules = node.putArray("modules");
        view.modules().forEach(modules::add);
        node.set("blockedBy", blockedByJson(view.blockedBy()));
        node.set("findings", findingsJson(view.findings()));
        EntryView.EntryFile entry = view.entry();
        if (entry != null) {
            node.putObject("entry").put("cell", entry.cell()).put("path", entry.path())
                    .put("exists", entry.exists()).put("body", entry.body());
        }
        return node;
    }

    private static void classJson(EntryView.ClassView view, ObjectNode parent) {
        EntryClass parsed = view.parsed();
        if (parsed == null) {
            parent.putNull("class");
            return;
        }
        ObjectNode node = parent.putObject("class");
        node.put("kind", parsed.kind().token());
        node.put("dueDate", text(parsed.due()));
        if (parsed.kind() == EntryClass.Kind.FIXED_DATE) {
            node.put("estimateDays", parsed.estimateDays());
        } else {
            node.putNull("estimateDays");
        }
        node.put("latestStart", text(view.latestStart()));
        node.put("startUnknownReason", view.startUnknownReason());
    }

    private static @Nullable String text(@Nullable Object value) {
        return value == null ? null : value.toString();
    }

    private static ArrayNode servesJson(EntryView.ServesView serves) {
        ArrayNode array = MAPPER.createArrayNode();
        for (EntryView.Serve serve : serves.ids()) {
            array.addObject().put("id", serve.id()).put("kind", serve.kind()).put("status", serve.status())
                    .put("title", serve.title()).put("outcome", serve.outcome()).put("resolved", serve.resolved());
        }
        return array;
    }

    private static ObjectNode blockedByJson(EntryView.BlockedBy blockedBy) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode rows = node.putArray("rows");
        blockedBy.rows().forEach(row -> rows.addObject().put("id", row.id()).put("status", row.status())
                .put("known", row.known()));
        node.put("owner", blockedBy.owner()).put("until", blockedBy.until());
        return node;
    }

    private static ArrayNode findingsJson(List<CoordPlanLint.Finding> findings) {
        ArrayNode array = MAPPER.createArrayNode();
        findings.forEach(finding -> array.addObject().put("line", finding.line()).put("code", finding.code())
                .put("detail", finding.detail()).put("warning", finding.warning()));
        return array;
    }
}
