package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * The plan and registry rules a new entry ({@link EntryAdd}) must pass before its row is written: a fixed-date due
 * date not in the past, every served id declared (a warning instead while the registry declares none), a checkable
 * {@code why} for enabler and expedite (the {@code why-missing} rule of {@link CoordTagLint}), and every module an
 * existing repo path or a pseudo-module ({@code kb}, {@code host:<env>}). Each refusal names the fix. Pure.
 */
final class EntryChecks {

    private EntryChecks() {
    }

    static void check(CoordPlan plan, CoordPlan.Table table, EntryAdd.Request request, EntryAdd.Checks checks,
            List<String> warnings) {
        EntryClass entryClass = EntryClass.parse(String.valueOf(request.entryClass())).orElse(null);
        dueDate(request, checks);
        serves(String.valueOf(request.serves()), checks.registry(), warnings);
        if (entryClass != null && entryClass.needsWhy()
                && !CoordTagLint.whyCheckable(plan, table, request.id(), String.valueOf(request.why()))) {
            throw new CoordRowClose.Refusal(request.id() + " is " + entryClass.kind().token() + "; give --why citing "
                    + "a repo path, a commit sha, an entry id, a backticked Open-item quote or 'owner YYYY-MM-DD'");
        }
        modules(request.modules(), checks);
    }

    private static void dueDate(EntryAdd.Request request, EntryAdd.Checks checks) {
        LocalDate due = request.due();
        if (due != null && due.isBefore(checks.today())) {
            throw new CoordRowClose.Refusal("--due " + due + " is before today (" + checks.today()
                    + "); give a date to come or another class");
        }
    }

    private static void serves(String serves, ObjectiveRegistry registry, List<String> warnings) {
        if ("none".equals(serves.strip())) {
            return;
        }
        if (registry.isEmpty()) {
            warnings.add("the objectives and roadmap documents declare no ids yet; serves '" + serves.strip()
                    + "' not resolved");
            return;
        }
        for (String id : serves.strip().split("\\s*,\\s*", -1)) {
            Optional<ObjectiveRegistry.Objective> objective = registry.get(id);
            if (objective.isEmpty()) {
                throw new CoordRowClose.Refusal("serves " + id + ", which no objectives/roadmap id line declares; "
                        + "fix the id or declare it first");
            }
            if (!"active".equals(objective.get().status())) {
                warnings.add("serves " + id + " (" + objective.get().status() + " at " + objective.get().where() + ")");
            }
        }
    }

    private static void modules(String cell, EntryAdd.Checks checks) {
        List<String> missing = ModuleConflicts.parse(cell).stream()
                .filter(module -> !"kb".equals(module) && !module.startsWith("host:"))
                .filter(module -> !checks.moduleExists().test(module))
                .toList();
        if (!missing.isEmpty()) {
            throw new CoordRowClose.Refusal("no such module path in the repo: " + String.join(", ", missing)
                    + "; give repo-relative paths (kb, host:<env> and - are also fine)");
        }
    }
}
