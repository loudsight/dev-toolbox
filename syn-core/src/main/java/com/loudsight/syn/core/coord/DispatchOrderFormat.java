package com.loudsight.syn.core.coord;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * How {@code coord-next} prints a {@link DispatchOrder.Result}: {@code rank N  <id>  [class]  <reason>} lines, then
 * the waiting, owner and unranked sections and the floor line; or one JSON document.
 */
public final class DispatchOrderFormat {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String REASON = "reason";

    private DispatchOrderFormat() {
    }

    /** The human text. */
    public static String text(DispatchOrder.Result result) {
        List<String> lines = new ArrayList<>();
        if (result.refused()) {
            lines.add("refused: " + String.join(", ", result.missingKeys())
                    + " not set in .syn/config.properties; nothing ranked from the lanes that need them");
        }
        if (result.dispatch().isEmpty()) {
            lines.add("rank: none");
        }
        result.dispatch().forEach(row -> lines.add("rank " + row.rank() + "  " + row.id() + "  [" + row.entryClass()
                + "]  " + row.reason()));
        section("waiting", result.waiting(), lines);
        section("owner", result.owner(), lines);
        section("unranked", result.unranked(), lines);
        lines.add(result.floor().text());
        return String.join("\n", lines);
    }

    /** The backlog section after the plan's: the due lines, then what the backlog at {@code file} holds. */
    public static String backlogText(BacklogDue.Report report, Path file) {
        List<String> lines = new ArrayList<>();
        lines.add(report.due().isEmpty() ? "backlog due: none" : "backlog due:");
        report.due().forEach(item -> lines.add("  " + (item.id().isEmpty() ? "line " + item.line() : item.id())
                + ": " + item.reason() + " | " + item.text()));
        lines.add("backlog: " + report.due().size() + " due, holding " + report.openItems() + " open items and "
                + report.rows() + " rows (" + file + "); read the rest only when the ranked rows are not enough; "
                + "bring one back with coord-backlog-move <id or line> --back");
        return String.join("\n", lines);
    }

    /** The {@code backlog} node of the {@code --json} document. */
    public static ObjectNode backlogJson(BacklogDue.Report report, Path file) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("file", file.toString()).put("openItems", report.openItems()).put("rows", report.rows());
        ArrayNode due = node.putArray("due");
        report.due().forEach(item -> due.addObject().put("id", item.id()).put("line", item.line())
                .put(REASON, item.reason()).put("text", item.text()));
        return node;
    }

    private static void section(String name, List<DispatchOrder.Note> notes, List<String> lines) {
        if (notes.isEmpty()) {
            lines.add(name + ": none");
            return;
        }
        lines.add(name + ":");
        notes.forEach(note -> lines.add("  " + note.id() + ": " + note.text()));
    }

    /** The {@code --json} document. */
    public static ObjectNode json(DispatchOrder.Result result) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("today", result.today().toString());
        node.set("settings", settings(result.settings()));
        ArrayNode dispatch = node.putArray("dispatch");
        result.dispatch().forEach(row -> ranked(row, dispatch.addObject()));
        node.set("waiting", notes(result.waiting(), REASON));
        node.set("owner", notes(result.owner(), "action"));
        node.set("unranked", notes(result.unranked(), REASON));
        if (result.refused()) {
            ArrayNode keys = node.putObject("refused").putArray("missingKeys");
            result.missingKeys().forEach(keys::add);
        } else {
            node.putNull("refused");
        }
        node.putObject("floor").put("status", result.floor().status()).put("text", result.floor().text());
        return node;
    }

    private static void ranked(DispatchOrder.Ranked row, ObjectNode node) {
        node.put("rank", row.rank()).put("id", row.id()).put("class", row.entryClass());
        ArrayNode serves = node.putArray("serves");
        row.serves().forEach(serves::add);
        ArrayNode modules = node.putArray("modules");
        row.modules().forEach(modules::add);
        node.put(REASON, row.reason());
    }

    private static ArrayNode notes(List<DispatchOrder.Note> notes, String field) {
        ArrayNode array = MAPPER.createArrayNode();
        notes.forEach(note -> array.addObject().put("id", note.id()).put(field, note.text()));
        return array;
    }

    /** The policy settings the ranking reads, null when unset. */
    private static ObjectNode settings(CoordSettings settings) {
        ObjectNode node = MAPPER.createObjectNode();
        count(node, CoordSettings.DISPATCH_MAX, settings.dispatchMax());
        node.put(CoordSettings.EXPEDITE_CAP, settings.expediteCap());
        count(node, CoordSettings.FIXED_DATE_BUFFER_DAYS, settings.fixedDateBufferDays());
        fraction(node, CoordSettings.OPS_SHARE, settings.opsShare());
        count(node, CoordSettings.OWNER_UTILITY_CAP, settings.ownerUtilityCap());
        count(node, CoordSettings.TOOLING_CAP, settings.toolingCap());
        return node;
    }

    private static void count(ObjectNode node, String key, OptionalInt value) {
        if (value.isPresent()) {
            node.put(key, value.getAsInt());
        } else {
            node.putNull(key);
        }
    }

    private static void fraction(ObjectNode node, String key, OptionalDouble value) {
        if (value.isPresent()) {
            node.put(key, value.getAsDouble());
        } else {
            node.putNull(key);
        }
    }
}
