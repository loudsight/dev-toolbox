package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.DecisionLog;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Records a decision the coordinator took itself instead of asking the owner ("I chose X because Y; flag if you
 * wanted Z") in the {@code coord.decisions} file (default {@code kb/reports/coordinator-decisions.tsv}), and lists the
 * rows the owner has not yet been shown ({@code --show-new}, with {@code --mark} to mark them reported). Only the
 * closed reversible categories are accepted: a category named in {@code coord.decision.ask}
 * ({@link CoordSettings#decisionAsk()}) exits 4 "ask the owner", and an unknown category exits 4 too, so a doubtful
 * "reversible" is asked, not logged. Malformed arguments exit 2; a malformed {@code coord.*} setting exits 2.
 */
@Command(name = "coord-log-decision", mixinStandardHelpOptions = true,
        description = "log a reversible default the coordinator took, or list unreported ones; outward-facing refused "
                + "— use when deferring, not asking")
public final class CoordLogDecision implements SynCommand {

    @Option(names = "--id", paramLabel = "ID", description = "The plan entry or topic id")
    private @Nullable String id;

    @Option(names = "--chose", paramLabel = "X", description = "What was chosen")
    private @Nullable String chose;

    @Option(names = "--because", paramLabel = "Y", description = "The evidence-based reason (never a story)")
    private @Nullable String because;

    @Option(names = "--flag-if", paramLabel = "Z", description = "What the owner would have wanted instead")
    private @Nullable String flagIf;

    @Option(names = "--touches", paramLabel = "CATEGORY",
            description = "One of code, test, refactor, naming, tooling, docs, plan (reversible); any other, and any category in coord.decision.ask, is refused")
    private @Nullable String touches;

    @Option(names = "--show-new", description = "List the rows not yet reported to the owner")
    private boolean showNew;

    @Option(names = "--mark", description = "With --show-new: mark the listed rows reported")
    private boolean mark;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "decision", "default", "defer", "owner", "ask", "log", "reversible");
    }

    @Override
    public int run(Context context) {
        CoordSettings settings;
        try {
            settings = CoordSettings.of(SynConfig.load(context.repoRoot())::get);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln("coord-log-decision: malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
        Path file = context.repoRoot().resolve(settings.decisions());
        try {
            return showNew ? show(context, file) : record(context, file, settings);
        } catch (IOException e) {
            context.out().errorln("coord-log-decision: " + e.getMessage());
            return ExitCodes.FAILURE;
        }
    }

    private int show(Context context, Path file) throws IOException {
        List<String> lines = Files.isRegularFile(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
        DecisionLog.unreported(lines).forEach(line -> context.out().println(line));
        if (mark && !context.dryRun()) {
            Files.write(file, DecisionLog.markReported(lines), StandardCharsets.UTF_8);
        }
        return ExitCodes.OK;
    }

    private int record(Context context, Path file, CoordSettings settings) throws IOException {
        String category = touches == null ? "" : touches;
        switch (DecisionLog.verdict(category, settings.decisionAsk())) {
            case ASK -> {
                context.out().errorln("ASK THE OWNER: '" + category + "' is outward-facing or hard to reverse; "
                        + "a default is never logged for it");
                return ExitCodes.REFUSED;
            }
            case UNKNOWN -> {
                context.out().errorln("ASK THE OWNER: unknown category '" + category + "' (not provably reversible; "
                        + "allowed: " + DecisionLog.REVERSIBLE + ")");
                return ExitCodes.REFUSED;
            }
            default -> { }
        }
        String date = LocalDate.now(Clock.systemUTC()).toString();
        Optional<String> row = DecisionLog.row(date, orBlank(id), orBlank(chose), orBlank(because), orBlank(flagIf), category);
        if (row.isEmpty()) {
            context.out().errorln("coord-log-decision: --id --chose --because --flag-if are required, one line, no tabs");
            return ExitCodes.USAGE;
        }
        if (!context.dryRun()) {
            Path directory = file.getParent();
            if (directory != null) {
                Files.createDirectories(directory);
            }
            Files.writeString(file, row.get() + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        context.out().println("logged " + id + " (" + category + ")");
        return ExitCodes.OK;
    }

    private static String orBlank(@Nullable String value) {
        return value == null ? "" : value;
    }
}
