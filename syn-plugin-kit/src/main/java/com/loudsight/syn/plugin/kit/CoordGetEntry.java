package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordPlanLint;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.GitPlanEnvironment;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.TagEnvironment;
import com.loudsight.syn.core.coord.EntryView;
import com.loudsight.syn.core.coord.EntryViewFormat;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Shows one coordinator-plan entry with its tags resolved ({@link EntryView}): the class with its latest start, each
 * served objective id with its kind, status, title and outcome flag, each blocking row with its current status, and
 * the {@code coord-check-plan} findings that concern the row. Exits 1 for an unknown row id, 2 when the plan is
 * missing or has no {@code entry} column, or a {@code coord.*} setting is malformed. {@code --json} is syn's global flag. Read-only.
 */
@Command(name = "coord-get-entry", mixinStandardHelpOptions = true,
        description = "show one coordinator-plan entry with its tags resolved and lint findings — use when "
                + "checking an entry before dispatching it")
public final class CoordGetEntry implements SynCommand {

    private static final String NAME = "coord-get-entry";

    @Parameters(index = "0", paramLabel = "ID", description = "The entry id, e.g. T-FOO")
    private @Nullable String id;

    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD",
            description = "The day date rules are judged on (default: today, UTC)")
    private @Nullable LocalDate today;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "entry", "row", "serves", "class", "blocked-by", "objective", "coordinate");
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        CoordSettings settings;
        try {
            settings = CoordSettings.of(SynConfig.load(root)::get);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
        Path file = plan == null ? root.resolve(settings.plan()) : plan;
        if (!Files.isRegularFile(file)) {
            context.out().errorln(NAME + ": no plan file at " + file);
            return ExitCodes.USAGE;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            context.out().errorln(NAME + ": cannot read " + file + ": " + e.getMessage());
            return ExitCodes.USAGE;
        }
        return show(context, file, content, environment(root, settings));
    }

    private TagEnvironment environment(Path root, CoordSettings settings) {
        LocalDate day = today == null ? LocalDate.now(Clock.systemUTC()) : today;
        return new TagEnvironment(new GitPlanEnvironment(root, root), day, TagEnvironment.readRegistry(root, settings),
                settings, LedgerFile.landedIds(root, settings));
    }

    private int show(Context context, Path file, String content, TagEnvironment environment) {
        String rowId = id == null ? "" : id;
        CoordPlan parsed = CoordPlan.parse(content);
        try {
            CoordPlanLint.requireEntryColumn(parsed);
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return ExitCodes.USAGE;
        }
        Optional<EntryView> view = EntryView.find(parsed, rowId, environment,
                file.toAbsolutePath().getParent());
        if (view.isEmpty()) {
            context.out().errorln(NAME + ": no row " + rowId + " in " + file);
            return ExitCodes.FAILURE;
        }
        context.out().emit(EntryViewFormat.json(view.get()), EntryViewFormat.text(view.get()));
        return ExitCodes.OK;
    }
}
