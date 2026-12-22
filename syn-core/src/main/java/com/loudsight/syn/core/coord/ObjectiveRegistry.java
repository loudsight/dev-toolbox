package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The objective ids a plan entry's {@code serves} cell may name. They are declared in the objectives and roadmap
 * documents by an HTML comment line directly under a heading or numbered item:
 * {@code <!-- objective: <id> kind=<kind> status=<status> [parent=<id>] -->}. An {@code obj-*} id is an
 * objective, a {@code step-*} id a step of one ({@code parent=obj-*} required). A step may omit {@code kind=}: it
 * then has its parent objective's kind. Reading also reports what is wrong
 * with the declarations (duplicates, unresolved parents, ids dropped since the previous commit, objectives with no
 * id) as findings with line 0 whose detail starts with {@code path:line}. Pure: the caller supplies the text.
 */
public final class ObjectiveRegistry {

    public static final Set<String> KINDS = Set.of(
            "revenue", "career", "audience", "infra", "product", "owner-utility");
    public static final Set<String> STATUSES = Set.of("active", "done", "parked", "retired");
    private static final Set<String> OUTCOME_KINDS = Set.of("revenue", "audience", "career", "product");

    private static final Pattern DECLARATION = Pattern.compile("^\\s*<!--\\s*objective:\\s*(\\S+)(.*?)-->\\s*$");
    private static final Pattern ATTRIBUTE = Pattern.compile("(\\w+)=(\\S+)");
    private static final Pattern TITLED = Pattern.compile("^\\s*(?:#{1,6}\\s+|\\d+\\.\\s+)(.*)$");
    private static final int WITHIN_LINES = 2;

    /** Which document a source is; the untagged-objective rule differs. */
    public enum Role {
        OBJECTIVES("objectives-missing"), ROADMAP("roadmap-missing");

        private final String missingCode;

        Role(String missingCode) {
            this.missingCode = missingCode;
        }
    }

    /** One document: its repo-relative path, its text (null = not found) and its text at HEAD (null = unknown). */
    public record Source(Role role, String path, @Nullable String content, @Nullable String previous) {
    }

    /** One declared id; {@code title} is the heading or item text above the comment. */
    public record Objective(String id, String kind, String status, @Nullable String parent, String title, String path,
            int line) {

        public String where() {
            return path + ":" + line;
        }
    }

    /** No documents configured or read: tag checks are skipped. */
    public static final ObjectiveRegistry NONE = new ObjectiveRegistry(Map.of(), List.of(), false);

    private final Map<String, Objective> objectives;
    private final List<CoordPlanLint.Finding> findings;
    private final boolean found;

    private ObjectiveRegistry(Map<String, Objective> objectives, List<CoordPlanLint.Finding> findings, boolean found) {
        this.objectives = Map.copyOf(objectives);
        this.findings = List.copyOf(findings);
        this.found = found;
    }

    /** Reads every declaration in {@code sources}, in order. */
    public static ObjectiveRegistry read(List<Source> sources) {
        Map<String, Objective> declared = new LinkedHashMap<>();
        List<CoordPlanLint.Finding> found = new ArrayList<>();
        List<CoordPlanLint.Finding> untagged = new ArrayList<>();
        boolean any = false;
        for (Source source : sources) {
            String content = source.content();
            if (content == null) {
                found.add(new CoordPlanLint.Finding(0, source.role().missingCode, source.path() + " not found"));
            } else {
                any = true;
                declare(source, content, declared, found);
                untagged.addAll(untagged(source, content));
            }
        }
        if (!declared.isEmpty()) {
            declared.replaceAll((id, objective) -> inheritKind(objective, declared));
            found.addAll(untagged);
            found.addAll(removed(sources, declared.keySet()));
            declared.values().forEach(objective -> parent(objective, declared, found));
        }
        return new ObjectiveRegistry(declared, found, any);
    }

    /** Whether at least one document was found; when none was, the tag checks are skipped. */
    public boolean found() {
        return found;
    }

    /** Whether the documents declare no ids at all (before the document edits land). */
    public boolean isEmpty() {
        return objectives.isEmpty();
    }

    /** The declared ids, sorted: what {@code --serves} may name. */
    public List<String> ids() {
        return objectives.keySet().stream().sorted().toList();
    }

    public Optional<Objective> get(String id) {
        return Optional.ofNullable(objectives.get(id));
    }

    /** Whether {@code text} is an objective id: {@code obj-} or {@code step-}, then dash-separated [a-z0-9]+ words. */
    public static boolean isId(String text) {
        String rest;
        if (text.startsWith("obj-")) {
            rest = text.substring(4);
        } else if (text.startsWith("step-")) {
            rest = text.substring(5);
        } else {
            return false;
        }
        for (String word : rest.split("-", -1)) {
            if (word.isEmpty() || !word.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code id} is an outcome objective: kind revenue, audience, career or product. A step that states no
     * kind has its parent's, so it is an outcome when its parent is.
     */
    public boolean isOutcome(String id) {
        Objective objective = objectives.get(id);
        return objective != null && OUTCOME_KINDS.contains(objective.kind());
    }

    /** A step declared without a kind takes its declared {@code obj-*} parent's kind; anything else as is. */
    private static Objective inheritKind(Objective objective, Map<String, Objective> declared) {
        String parentId = objective.parent();
        Objective parent = parentId == null || !parentId.startsWith("obj-") ? null : declared.get(parentId);
        if (!objective.kind().isEmpty() || parent == null) {
            return objective;
        }
        return new Objective(objective.id(), parent.kind(), objective.status(), parentId, objective.title(),
                objective.path(), objective.line());
    }

    /** What is wrong with the declarations, plus one warning per document not found. */
    public List<CoordPlanLint.Finding> findings() {
        return List.copyOf(findings);
    }

    private static void declare(Source source, String content, Map<String, Objective> declared,
            List<CoordPlanLint.Finding> found) {
        List<String> lines = CoordPlan.parse(content).lines();
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = DECLARATION.matcher(lines.get(i));
            if (matcher.matches()) {
                String where = source.path() + ":" + (i + 1);
                Optional<Objective> objective = objective(matcher, title(lines, i), source.path(), i + 1);
                if (objective.isEmpty()) {
                    found.add(new CoordPlanLint.Finding(0, "objective-id-bad", where + " '" + lines.get(i).strip()
                            + "': expected <!-- objective: obj-|step-<id> kind=<" + String.join("|", KINDS.stream().sorted().toList())
                            + "> status=<active|done|parked|retired> [parent=<id>] --> (a step-* may omit kind=: "
                            + "it inherits its parent's)"));
                } else {
                    add(objective.get(), declared, found);
                }
            }
        }
    }

    private static void add(Objective objective, Map<String, Objective> declared, List<CoordPlanLint.Finding> found) {
        Objective earlier = declared.putIfAbsent(objective.id(), objective);
        if (earlier != null) {
            found.add(new CoordPlanLint.Finding(0, "objective-id-dup", objective.where() + " " + objective.id()
                    + " is already declared at " + earlier.where() + "; give one of them a new id"));
        }
    }

    private static Optional<Objective> objective(Matcher declaration, String title, String path, int line) {
        String id = declaration.group(1);
        Map<String, String> attributes = new HashMap<>();
        Matcher attribute = ATTRIBUTE.matcher(declaration.group(2));
        while (attribute.find()) {
            attributes.put(attribute.group(1), attribute.group(2));
        }
        String kind = attributes.getOrDefault("kind", "");
        String status = attributes.getOrDefault("status", "");
        if (!isId(id) || !validKind(id, attributes.get("kind")) || !STATUSES.contains(status)) {
            return Optional.empty();
        }
        return Optional.of(new Objective(id, kind, status, attributes.get("parent"), title, path, line));
    }

    /** A stated kind must be one of {@link #KINDS}; only a {@code step-*} may leave it out. */
    private static boolean validKind(String id, @Nullable String kind) {
        return kind == null ? id.startsWith("step-") : KINDS.contains(kind);
    }

    /** The heading or numbered-item text within two lines above {@code index}, or empty. */
    private static String title(List<String> lines, int index) {
        for (int i = index - 1; i >= Math.max(0, index - WITHIN_LINES); i--) {
            Matcher matcher = TITLED.matcher(lines.get(i));
            if (matcher.matches()) {
                return matcher.group(1).strip();
            }
        }
        return "";
    }

    private static void parent(Objective objective, Map<String, Objective> declared, List<CoordPlanLint.Finding> found) {
        String parent = objective.parent();
        boolean step = objective.id().startsWith("step-");
        if (parent == null && !step) {
            return;
        }
        if (parent == null || !parent.startsWith("obj-") || !declared.containsKey(parent)) {
            found.add(new CoordPlanLint.Finding(0, "parent-unresolved", objective.where() + " " + objective.id()
                    + " parent=" + (parent == null ? "(none)" : parent) + ": a parent must be a declared obj-* id"));
        }
    }

    /** Ids declared in a source's previous commit that no document declares now. */
    private static List<CoordPlanLint.Finding> removed(List<Source> sources, Set<String> current) {
        List<CoordPlanLint.Finding> found = new ArrayList<>();
        for (Source source : sources) {
            String previous = source.previous();
            if (previous != null && source.content() != null) {
                for (String id : ids(previous)) {
                    if (!current.contains(id)) {
                        found.add(new CoordPlanLint.Finding(0, "objective-id-removed", source.path() + " " + id
                                + " was declared at HEAD and is gone; keep its line with status=retired"));
                    }
                }
            }
        }
        return found;
    }

    private static Set<String> ids(String content) {
        Set<String> ids = new LinkedHashSet<>();
        for (String line : CoordPlan.parse(content).lines()) {
            Matcher matcher = DECLARATION.matcher(line);
            if (matcher.matches()) {
                ids.add(matcher.group(1));
            }
        }
        return ids;
    }

    /** The objectives (or roadmap NEXT steps) that carry no id comment within two lines below them. */
    private static List<CoordPlanLint.Finding> untagged(Source source, String content) {
        List<String> lines = CoordPlan.parse(content).lines();
        List<CoordPlanLint.Finding> found = new ArrayList<>();
        boolean inSection = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            inSection = Sections.inSection(source.role(), line, inSection);
            if (inSection && Sections.isEntry(source.role(), line) && !declaredBelow(lines, i)) {
                found.add(new CoordPlanLint.Finding(0, "objective-untagged", source.path() + ":" + (i + 1) + " '"
                        + line.strip() + "' has no <!-- objective: <id> kind=… status=… --> line under it"));
            }
        }
        return found;
    }

    private static boolean declaredBelow(List<String> lines, int index) {
        for (int i = index + 1; i <= Math.min(lines.size() - 1, index + WITHIN_LINES); i++) {
            if (DECLARATION.matcher(lines.get(i)).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Where each document lists the entries that need an id. */
    private static final class Sections {

        private static final Pattern H2 = Pattern.compile("^##\\s.*");
        private static final Pattern PRIMARY = Pattern.compile("^##\\s+Primary Objectives\\b.*");
        private static final Pattern H3 = Pattern.compile("^###\\s.*");
        private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s.*");
        private static final Pattern NEXT = Pattern.compile("^###\\s+NEXT\\b.*");
        private static final Pattern NUMBERED = Pattern.compile("^\\d+\\.\\s.*");

        /** Objectives: from '## Primary Objectives' to the next '## '. Roadmap: from '### NEXT' to the next heading. */
        static boolean inSection(Role role, String line, boolean inSection) {
            if (role == Role.OBJECTIVES) {
                return H2.matcher(line).matches() ? PRIMARY.matcher(line).matches() : inSection;
            }
            return HEADING.matcher(line).matches() ? NEXT.matcher(line).matches() : inSection;
        }

        static boolean isEntry(Role role, String line) {
            return (role == Role.OBJECTIVES ? H3 : NUMBERED).matcher(line).matches();
        }
    }
}
