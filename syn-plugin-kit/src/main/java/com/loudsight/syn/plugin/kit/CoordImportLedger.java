package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;

/**
 * Copies the coordinator's plan, backlog, entry files, landed ledger and handover into an instance's work ledger.
 * A task is found by the row id that starts its title (see {@link LedgerImportSource}), so running it again adds only
 * what is new. What the instance already holds is not replaced unless {@code --update} is given. Open items are not
 * rows and are not copied.
 *
 * <p>{@code --from-export} copies what {@code coord-export-ledger} wrote instead: titles, details, evidence,
 * decisions and handovers. Who did each and when, the holders and the events stay in the export. Exits 1 when something could not be copied, 2 when the environment does not name an
 * instance or a setting is malformed. See {@link LedgerInstance} for the environment.
 */
@Command(name = "coord-import-ledger", mixinStandardHelpOptions = true,
        description = "import the coordinator plan, entries, landed ledger and handover into an instance "
                + "— use when moving coordination onto an instance")
public final class CoordImportLedger implements SynCommand {

    private static final String NAME = "coord-import-ledger";
    /** The instance leaves tasks out of a reply past 150,000 bytes; stop well before it could have. */
    private static final int LISTING_BYTES = 140_000;
    private static final int ROW_BYTES = 200;

    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Option(names = "--ledger", paramLabel = "FILE",
            description = "The landed ledger (default: coord.ledger, kb/plans/landed-ledger.tsv)")
    private @Nullable Path ledger;

    @Option(names = "--handover", paramLabel = "FILE",
            description = "The handover (default: coordinator-handover.md beside the plan)")
    private @Nullable Path handover;

    @Option(names = "--from-export", paramLabel = "DIR",
            description = "Import what coord-export-ledger wrote, instead of the coordinator's files")
    private @Nullable Path export;

    @Option(names = "--update", description = "Also replace a detail or handover that differs from the files")
    private boolean update;

    /** syn's global {@code --dry-run}: read the files and the instance, write nothing. */
    private boolean dryRun;

    private final Map<String, String> environment;

    public CoordImportLedger() {
        this(System.getenv());
    }

    CoordImportLedger(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Override
    public Tier tier() {
        return Tier.REMOTE_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "ledger", "import", "migrate", "cutover", "instance", "plan", "handover",
                "coordinate");
    }

    /** What a run wrote, or would write. */
    private static final class Counts {
        private int tasks;
        private int details;
        private int evidence;
        private int handovers;
        private int decisions;
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        dryRun = context.dryRun();
        if (export != null && (plan != null || ledger != null || handover != null)) {
            context.out().errorln(NAME + ": --from-export takes no --plan, --ledger or --handover");
            return ExitCodes.USAGE;
        }
        try {
            LedgerImportSource.Sources sources = sources(root);
            LedgerInstance instance = LedgerInstance.from(environment,
                    dryRun ? LedgerInstance.READ_SCOPE : LedgerInstance.WRITE_SCOPE);
            return copy(context, instance, sources);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        } catch (LedgerInstance.Failure e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return e.isConfiguration() ? ExitCodes.USAGE : ExitCodes.FAILURE;
        } catch (IOException | IllegalArgumentException e) {
            context.out().errorln(NAME + ": cannot read the files: " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            context.out().errorln(NAME + ": interrupted");
            return ExitCodes.FAILURE;
        }
    }

    private LedgerImportSource.Sources sources(Path root) throws IOException, CoordSettings.Malformed {
        if (export != null) {
            return LedgerImportSource.readExport(export);
        }
        CoordSettings settings = CoordSettings.of(SynConfig.load(root)::get);
        Path planFile = plan == null ? root.resolve(settings.plan()) : plan;
        return LedgerImportSource.read(planFile, ledger == null ? root.resolve(settings.ledger()) : ledger,
                handover == null ? planFile.resolveSibling("coordinator-handover.md") : handover);
    }

    private int copy(Context context, LedgerInstance instance, LedgerImportSource.Sources sources)
            throws LedgerInstance.Failure, InterruptedException {
        List<String> problems = new ArrayList<>(sources.problems());
        Map<String, List<String>> known = known(instance);
        Counts counts = new Counts();
        for (LedgerImportSource.Item item : sources.items()) {
            List<String> tasks = known.getOrDefault(item.id(), List.of());
            if (tasks.size() > 1) {
                problems.add(item.id() + ": " + tasks.size() + " tasks carry this id, left alone");
                continue;
            }
            String task = tasks.isEmpty() ? null : tasks.get(0);
            if (task == null) {
                counts.tasks++;
                if (!dryRun) {
                    task = write(instance, "create", Map.of("title", item.title()));
                }
            }
            detail(instance, task, item, counts);
            evidence(instance, task, item, counts, problems);
            decisions(instance, task, item, counts, problems);
            handover(instance, task, item, counts);
        }
        problems.forEach(problem -> context.out().errorln(NAME + ": " + problem));
        context.out().emit(Map.of("dryRun", dryRun, "tasks", counts.tasks, "details", counts.details,
                        "evidence", counts.evidence, "decisions", counts.decisions, "handovers", counts.handovers,
                        "entriesWithoutRow", sources.entriesWithoutRow(), "problems", problems),
                (dryRun ? "would write " : "wrote ") + counts.tasks + " task(s), " + counts.details
                        + " detail(s), " + counts.evidence + " evidence, " + counts.handovers + " handover(s)"
                        + (export == null ? "; " + sources.entriesWithoutRow() + " entry file(s) have no row"
                                : ", " + counts.decisions + " decision(s)"));
        return problems.isEmpty() ? ExitCodes.OK : ExitCodes.FAILURE;
    }

    /** The instance's task ids by row id. */
    private static Map<String, List<String>> known(LedgerInstance instance)
            throws LedgerInstance.Failure, InterruptedException {
        Map<String, List<String>> known = new LinkedHashMap<>();
        int bytes = 0;
        for (JsonNode task : instance.call("status", Map.of())) {
            String title = task.path("title").asString("");
            known.computeIfAbsent(LedgerImportSource.rowId(title), ignoredId -> new ArrayList<>())
                    .add(task.path("id").asString(""));
            bytes += ROW_BYTES + title.getBytes(StandardCharsets.UTF_8).length;
        }
        if (bytes > LISTING_BYTES) {
            throw LedgerInstance.Failure.of("the instance holds more tasks than it can list, so an import could "
                    + "make one twice");
        }
        return known;
    }

    private void detail(LedgerInstance instance, @Nullable String task, LedgerImportSource.Item item, Counts counts)
            throws LedgerInstance.Failure, InterruptedException {
        LedgerImportSource.Detail wanted = item.detail();
        if (wanted == null) {
            return;
        }
        if (task != null) {
            JsonNode held = instance.call("detail", Map.of("taskId", task));
            if (!held.isNull() && (!update || wanted.equals(new LedgerImportSource.Detail(
                    held.path("taskClass").asString(""), held.path("tags").asString(""),
                    held.path("deps").asString(""), held.path("status").asString(""))))) {
                return;
            }
        }
        counts.details++;
        if (!dryRun) {
            write(instance, "describe", Map.of("taskId", Objects.requireNonNull(task), "taskClass",
                    wanted.taskClass(), "tags", wanted.tags(), "deps", wanted.deps(), "status", wanted.status()));
        }
    }

    private void evidence(LedgerInstance instance, @Nullable String task, LedgerImportSource.Item item,
            Counts counts, List<String> problems) throws LedgerInstance.Failure, InterruptedException {
        if (item.evidence().isEmpty()) {
            return;
        }
        Set<LedgerImportSource.Proof> held = new HashSet<>();
        int bytes = 0;
        if (task != null) {
            for (JsonNode row : instance.call("evidence", Map.of("taskId", task))) {
                LedgerImportSource.Proof proof = new LedgerImportSource.Proof(row.path("kind").asString(""),
                        row.path("ref").asString(""), row.path("summary").asString(""));
                held.add(proof);
                bytes += ROW_BYTES + (proof.kind() + proof.ref() + proof.summary())
                        .getBytes(StandardCharsets.UTF_8).length;
            }
        }
        if (bytes > LISTING_BYTES) {
            problems.add(item.id() + ": more evidence than the instance can list, none added");
            return;
        }
        for (LedgerImportSource.Proof proof : item.evidence()) {
            if (!held.add(proof)) {
                continue;
            }
            counts.evidence++;
            if (!dryRun) {
                write(instance, "addEvidence", Map.of("taskId", Objects.requireNonNull(task), "kind", proof.kind(),
                        "ref", proof.ref(), "summary", proof.summary()));
            }
        }
    }

    private void decisions(LedgerInstance instance, @Nullable String task, LedgerImportSource.Item item,
            Counts counts, List<String> problems) throws LedgerInstance.Failure, InterruptedException {
        if (item.decisions().isEmpty()) {
            return;
        }
        Set<LedgerImportSource.Decision> held = new HashSet<>();
        int bytes = 0;
        if (task != null) {
            for (JsonNode row : instance.call("decisions", Map.of("taskId", task))) {
                LedgerImportSource.Decision decision = new LedgerImportSource.Decision(
                        row.path("summary").asString(""), row.path("rationale").asString(""));
                held.add(decision);
                bytes += ROW_BYTES + (decision.summary() + decision.rationale())
                        .getBytes(StandardCharsets.UTF_8).length;
            }
        }
        if (bytes > LISTING_BYTES) {
            problems.add(item.id() + ": more decisions than the instance can list, none added");
            return;
        }
        for (LedgerImportSource.Decision decision : item.decisions()) {
            if (!held.add(decision)) {
                continue;
            }
            counts.decisions++;
            if (!dryRun) {
                write(instance, "addDecision", Map.of("taskId", Objects.requireNonNull(task),
                        "summary", decision.summary(), "rationale", decision.rationale()));
            }
        }
    }

    private void handover(LedgerInstance instance, @Nullable String task, LedgerImportSource.Item item,
            Counts counts) throws LedgerInstance.Failure, InterruptedException {
        String text = item.handover();
        if (text == null) {
            return;
        }
        if (task != null) {
            JsonNode held = instance.call("handover", Map.of("taskId", task));
            if (!held.isNull() && (!update || text.equals(held.path("text").asString("")))) {
                return;
            }
        }
        counts.handovers++;
        if (!dryRun) {
            write(instance, "writeHandover", Map.of("taskId", Objects.requireNonNull(task), "text", text));
        }
    }

    private static String write(LedgerInstance instance, String operation, Map<String, String> arguments)
            throws LedgerInstance.Failure, InterruptedException {
        return instance.call(operation, arguments).asString("");
    }
}
