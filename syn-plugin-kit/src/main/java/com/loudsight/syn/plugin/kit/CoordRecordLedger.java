package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/**
 * Writes one thing to the instance's work ledger. Prints the new id, or {@code true} once done. Exits 1 when the
 * instance refuses, when a claim is held by someone else and when there is no claim to release; 2 for missing
 * arguments or an environment that names no instance. See {@link LedgerInstance} for the environment.
 */
@Command(name = "coord-record-ledger", mixinStandardHelpOptions = true,
        description = "write an instance's work ledger: tasks, claims, evidence, decisions, handovers "
                + "— use when coordinating through an instance")
public final class CoordRecordLedger implements SynCommand {

    private static final String NAME = "coord-record-ledger";

    /** What to do, and the arguments of the operation it calls. */
    enum Action {
        create("create"), describe("describe"), claim("claim"), release("release"), event("addEvent"), evidence("addEvidence"),
        decision("addDecision"), handover("writeHandover");

        private final String operation;

        Action(String operation) {
            this.operation = operation;
        }
    }

    @Parameters(index = "0", paramLabel = "ACTION", description = "One of: ${COMPLETION-CANDIDATES}")
    private @Nullable Action action;

    @Parameters(index = "1", arity = "0..1", paramLabel = "TASK", description = "The task id (all but create)")
    private @Nullable String task;

    @Option(names = "--text", description = "The title, detail, summary or handover")
    private @Nullable String text;

    @Option(names = "--text-file", paramLabel = "FILE", description = "The same, read from a file")
    private @Nullable Path textFile;

    @Option(names = "--kind", description = "What happened (event) or what sort of proof (evidence)")
    private @Nullable String kind;

    @Option(names = "--ref", description = "Where the evidence is")
    private @Nullable String ref;

    @Option(names = "--rationale", description = "Why (decision)")
    private @Nullable String rationale;

    @Option(names = "--class", description = "What sort of work it is (describe)")
    private @Nullable String taskClass;

    @Option(names = "--tags", description = "Its tags (describe)")
    private @Nullable String tags;

    @Option(names = "--deps", description = "What it waits on (describe)")
    private @Nullable String deps;

    @Option(names = "--status", description = "Where it stands (describe)")
    private @Nullable String status;

    private final Map<String, String> environment;

    public CoordRecordLedger() {
        this(System.getenv());
    }

    CoordRecordLedger(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Override
    public Tier tier() {
        return Tier.REMOTE_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "ledger", "task", "claim", "evidence", "decision", "handover", "instance",
                "coordinate");
    }

    /** A missing argument; the message names it. */
    private static final class Missing extends Exception {
        private static final long serialVersionUID = 1L;

        Missing(String message) {
            super(message);
        }

        Missing(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Override
    public int run(Context context) {
        Action chosen = action;
        if (chosen == null) {
            context.out().errorln(NAME + ": no action");
            return ExitCodes.USAGE;
        }
        try {
            Map<String, String> arguments = arguments(chosen);
            JsonNode value = LedgerInstance.from(environment, LedgerInstance.WRITE_SCOPE)
                    .call(chosen.operation, arguments);
            String answer = value.asString("");
            context.out().emit(Map.of("action", chosen.name(), "value", answer), answer);
            return value.isBoolean() && !value.booleanValue() ? ExitCodes.FAILURE : ExitCodes.OK;
        } catch (Missing e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return ExitCodes.USAGE;
        } catch (LedgerInstance.Failure e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return e.isConfiguration() ? ExitCodes.USAGE : ExitCodes.FAILURE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            context.out().errorln(NAME + ": interrupted");
            return ExitCodes.FAILURE;
        }
    }

    /** The operation's arguments by parameter name; every one is sent, blank meaning none. */
    private Map<String, String> arguments(Action chosen) throws Missing {
        Map<String, String> arguments = new LinkedHashMap<>();
        if (chosen == Action.create) {
            arguments.put("title", required(text(), "--text"));
            return arguments;
        }
        arguments.put("taskId", required(task, "TASK"));
        switch (chosen) {
            // Replaces all four: one that is not given is cleared.
            case describe -> {
                arguments.put("taskClass", orBlank(taskClass));
                arguments.put("tags", orBlank(tags));
                arguments.put("deps", orBlank(deps));
                arguments.put("status", required(status, "--status"));
            }
            case event -> {
                arguments.put("kind", required(kind, "--kind"));
                arguments.put("detail", text());
            }
            case evidence -> {
                arguments.put("kind", required(kind, "--kind"));
                arguments.put("ref", required(ref, "--ref"));
                arguments.put("summary", text());
            }
            case decision -> {
                arguments.put("summary", required(text(), "--text"));
                arguments.put("rationale", orBlank(rationale));
            }
            case handover -> arguments.put("text", required(text(), "--text or --text-file"));
            default -> {
                // claim and release name the task only
            }
        }
        return arguments;
    }

    private String text() throws Missing {
        if (textFile == null) {
            return text == null ? "" : text;
        }
        if (text != null) {
            throw new Missing("give --text or --text-file, not both");
        }
        try {
            return Files.readString(textFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new Missing("cannot read " + textFile + ": " + e.getClass().getSimpleName(), e);
        }
    }

    private static String orBlank(@Nullable String value) {
        return value == null ? "" : value;
    }

    private static String required(@Nullable String value, String option) throws Missing {
        if (value == null || value.isBlank()) {
            throw new Missing("missing " + option);
        }
        return value;
    }
}
