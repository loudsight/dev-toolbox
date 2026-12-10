package com.loudsight.syn.core.coord;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Why a ready row's tags do not let {@link DispatchOrder} rank it: no class or no serves (untagged), a class or
 * serves cell that does not parse, a serves id no document declares, an enabler row serving no outcome objective, or
 * no modules (its conflicts cannot be checked). Nothing is guessed: such a row is listed as unranked. Pure.
 */
final class DispatchTags {

    private static final String NONE = "none";

    private DispatchTags() {
    }

    /** The first reason {@code row} cannot be ranked, or empty when its tags all resolve. */
    static Optional<String> problem(EntryRow row, ObjectiveRegistry registry) {
        return untagged(row)
                .or(() -> malformed(row))
                .or(() -> unresolved(row, registry))
                .or(() -> notServingAnOutcome(row, registry))
                .or(() -> noModules(row));
    }

    /** The served ids as written, split on commas (empty entries kept, so {@code a,,b} is malformed). */
    static List<String> ids(String cell) {
        String text = cell.replace("`", "").strip();
        return Arrays.stream(text.split(",", -1)).map(String::strip).toList();
    }

    private static Optional<String> untagged(EntryRow row) {
        if (row.entryClass().isEmpty()) {
            return Optional.of("untagged: no class");
        }
        return row.serves().isEmpty() ? Optional.of("untagged: no serves") : Optional.empty();
    }

    private static Optional<String> malformed(EntryRow row) {
        if (EntryClass.parse(row.entryClass()).isEmpty()) {
            return Optional.of("malformed class '" + row.entryClass() + "'; expected " + EntryClass.GRAMMAR);
        }
        List<String> ids = ids(row.serves());
        boolean valid = List.of(NONE).equals(ids) || ids.stream().allMatch(ObjectiveRegistry::isId);
        return valid ? Optional.empty()
                : Optional.of("malformed serves '" + row.serves() + "'; expected obj-…/step-… ids or none");
    }

    private static Optional<String> unresolved(EntryRow row, ObjectiveRegistry registry) {
        return ids(row.serves()).stream()
                .filter(id -> !NONE.equals(id) && registry.get(id).isEmpty())
                .findFirst()
                .map(id -> "serves " + id + " unresolved: no objectives/roadmap id line declares it");
    }

    private static Optional<String> notServingAnOutcome(EntryRow row, ObjectiveRegistry registry) {
        boolean enabler = EntryClass.parse(row.entryClass()).map(c -> c.kind() == EntryClass.Kind.ENABLER).orElse(false);
        if (!enabler || ids(row.serves()).stream().anyMatch(registry::isOutcome)) {
            return Optional.empty();
        }
        return Optional.of("enabler row serves no outcome objective (nor a step of one)");
    }

    private static Optional<String> noModules(EntryRow row) {
        return ModuleConflicts.parse(row.modules()).isEmpty()
                ? Optional.of("no modules: conflicts cannot be checked")
                : Optional.empty();
    }
}
