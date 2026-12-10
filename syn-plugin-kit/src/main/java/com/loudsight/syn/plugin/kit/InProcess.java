package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.spi.CommandExit;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import picocli.CommandLine;

/**
 * Runs another syn command's Java code inside this process, as the head does: its arguments are parsed by picocli into a
 * fresh instance and it runs against the caller's context (same repo root, dry-run flag and output). The composite
 * commands ({@code coord-round-end}, {@code coord-land-row}) call the existing commands this way, so each keeps its own
 * refusals and no bash is involved.
 */
final class InProcess {

    private InProcess() {
    }

    /** Parses {@code args} into {@code command} and runs it; a parse error prints the message and exits as a usage error. */
    static int run(SynCommand command, Context context, String... args) throws Exception {
        try {
            new CommandLine(command).parseArgs(args);
        } catch (CommandLine.ParameterException e) {
            context.out().errorln(String.valueOf(e.getMessage()));
            return ExitCodes.USAGE;
        }
        try {
            return command.run(context);
        } catch (CommandExit e) {
            return e.code();
        }
    }
}
