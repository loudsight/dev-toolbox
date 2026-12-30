package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.Backlog;
import com.loudsight.syn.core.coord.BacklogDue;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordPlanLint;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.DispatchOrder;
import com.loudsight.syn.core.coord.DispatchOrderFormat;
import com.loudsight.syn.core.coord.EngineGate;
import com.loudsight.syn.core.coord.EngineLimit;
import com.loudsight.syn.core.coord.FloorStatus;
import com.loudsight.syn.core.coord.Gate;
import com.loudsight.syn.core.coord.LandedLedger;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.ObjectiveRegistry;
import com.loudsight.syn.core.coord.PriorityObjective;
import com.loudsight.syn.core.coord.TagEnvironment;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.node.ObjectNode;

/**
 * The dispatch order for this coordinator round ({@link DispatchOrder}): first the plan's {@link PriorityObjective}
 * when it states one, then ranked ready rows with a one-line reason each, then the rows that wait (and why), the rows blocked on the owner, the rows that cannot be ranked, and the
 * progress floor measured from the landed ledger ({@link FloorStatus}; below it, outcome-serving entries go first).
 * Reached time gates are released ({@link Gate}), the engine work limit is applied ({@link EngineGate}) and the engine
 * share follows the floor ({@link EngineLimit}; an unset limit holds nothing).
 * When a {@link Backlog} lies beside the plan, its due lines ({@link BacklogDue}) and its size follow.
 * Recommends only: never dispatches, never writes.
 * Exits 4 when a setting a ready row's lane or the width needs is unset (naming the keys), 2 when the plan is
 * missing or a {@code coord.*} setting is malformed. {@code --json} is syn's global flag.
 */
@Command(name = "coord-next", mixinStandardHelpOptions = true,
        description = "rank ready coordinator-plan rows into a dispatch order and list due backlog items — use "
                + "when choosing what to dispatch next")
public final class CoordNext implements SynCommand {

    private static final String NAME = "coord-next";

    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD",
            description = "The day fixed-date starts are judged on (default: today, UTC)")
    private @Nullable LocalDate today;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "dispatch", "next", "rank", "priority", "lane", "cap", "backlog",
                "due", "engine", "coordinate");
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        Path file = plan != null ? plan : root.resolve(CoordSettings.defaults().plan());
        try {
            SynConfig config = SynConfig.load(root);
            CoordSettings settings = CoordSettings.of(config::get);
            EngineLimit engine = EngineLimit.of(config::get);
            file = plan != null ? plan : root.resolve(settings.plan());
            String text = Files.readString(file, StandardCharsets.UTF_8);
            CoordPlan parsed = CoordPlan.parse(text);
            CoordPlanLint.requireEntryColumn(parsed);
            return recommend(context, file, parsed, settings, engine);
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln(NAME + ": " + e.getMessage());
        } catch (CoordSettings.Malformed | EngineLimit.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
        } catch (IOException e) {
            context.out().errorln(NAME + ": no readable plan at " + file + " (" + e.getMessage() + ")");
        }
        return ExitCodes.USAGE;
    }

    private int recommend(Context context, Path file, CoordPlan parsed, CoordSettings settings, EngineLimit engine) {
        Path root = context.repoRoot();
        LocalDate day = today != null ? today : LocalDate.now(Clock.systemUTC());
        // With --today, time gates are judged at the start of that day in New York.
        Instant at = today == null ? Clock.systemUTC().instant() : today.atStartOfDay(Gate.EASTERN).toInstant();
        ObjectiveRegistry registry = TagEnvironment.readRegistry(root, settings);
        Set<String> landed = LedgerFile.landedIds(root, settings);
        FloorStatus floor = floor(root, settings, registry, day);
        Optional<EngineLimit.Share> share = share(root, settings, engine, registry, day);
        DispatchOrder.Result result = new EngineGate(engine, share, registry)
                .apply(Gate.release(parsed, at), current -> DispatchOrder.of(current, day, registry, settings, floor, landed));
        ObjectNode json = DispatchOrderFormat.json(result);
        List<String> text = new ArrayList<>(List.of(DispatchOrderFormat.text(result)));
        // A repository with no engine limit set has nothing to report about it.
        if (engine.percent().isPresent() || engine.windowDays().isPresent() || engine.cap().isPresent()) {
            String engineLine = share.map(engine::line)
                    .orElse("engine (" + EngineLimit.OBJECTIVE + "): share not measured (" + EngineLimit.WINDOW_DAYS
                            + " unset, or no readable ledger)");
            json.put("engine", engineLine);
            text.add(engineLine);
        }
        addBacklog(file, parsed, settings, day, landed, json, text);
        PriorityObjective.of(parsed).ifPresent(priority -> {
            json.put("priority", priority);
            text.addAll(0, List.of(priority, "This objective outranks the ranking below."));
        });
        context.out().emit(json, String.join("\n", text));
        if (!result.refused()) {
            return ExitCodes.OK;
        }
        context.out().errorln(NAME + ": refused: set " + String.join(", ", result.missingKeys())
                + " in .syn/config.properties (no defaults for policy numbers)");
        return ExitCodes.REFUSED;
    }

    private static void addBacklog(Path file, CoordPlan parsed, CoordSettings settings, LocalDate day,
            Set<String> landed, ObjectNode json, List<String> text) {
        Path backlog = Backlog.beside(file);
        if (!Files.exists(backlog)) {
            return;
        }
        try {
            BacklogDue.Report due = BacklogDue.of(
                    CoordPlan.parse(Files.readString(backlog, StandardCharsets.UTF_8)), parsed, landed, day,
                    settings.fixedDateBufferDays());
            json.set("backlog", DispatchOrderFormat.backlogJson(due, backlog));
            text.add(DispatchOrderFormat.backlogText(due, backlog));
        } catch (IOException e) {
            String unreadable = "backlog: unreadable " + backlog + " (" + e.getMessage() + "); due items unknown";
            json.putObject("backlog").put("file", backlog.toString()).put("unreadable", unreadable);
            text.add(unreadable);
        }
    }

    /** The progress floor from the landed ledger; an unreadable ledger is reported, never fatal (recommends only). */
    private static FloorStatus floor(Path root, CoordSettings settings, ObjectiveRegistry registry, LocalDate day) {
        Path ledger = LedgerFile.path(root, settings);
        try {
            return FloorStatus.of(settings, LedgerFile.read(ledger), registry, day);
        } catch (LandedLedger.Malformed e) {
            return new FloorStatus.NotMeasured("ledger " + ledger + " unreadable: " + e.getMessage());
        }
    }

    /** The engine share over its window; empty (nothing held on share) when unset, missing or unreadable. */
    private static Optional<EngineLimit.Share> share(Path root, CoordSettings settings, EngineLimit engine,
            ObjectiveRegistry registry, LocalDate day) {
        if (engine.windowDays().isEmpty()) {
            return Optional.empty();
        }
        try {
            LedgerFile ledger = LedgerFile.read(LedgerFile.path(root, settings));
            return ledger.exists()
                    ? Optional.of(EngineLimit.share(ledger.ledger(), registry, day, engine.windowDays()))
                    : Optional.empty();
        } catch (LandedLedger.Malformed e) {
            return Optional.empty();
        }
    }
}
