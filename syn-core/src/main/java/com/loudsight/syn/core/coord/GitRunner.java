package com.loudsight.syn.core.coord;

import com.loudsight.scriptkit.Cmd;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Every git call {@code coord-close-row} makes goes through this seam, so a test can record them and prove the command
 * never pushes. The real runner is {@code git -C <dir> <args>} with stderr discarded and no exception on a non-zero exit.
 */
@FunctionalInterface
public interface GitRunner {

    /** The runner over the real {@code git}. */
    GitRunner REAL = (dir, stdin, args) -> {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(args);
        Cmd cmd = Cmd.of(command).discardErr();
        return (stdin == null ? cmd : cmd.stdin(stdin)).capture();
    };

    /** Runs {@code git -C dir args}, feeding {@code stdin} when it is not null. */
    Cmd.Result run(Path dir, @Nullable String stdin, List<String> args);

    default Cmd.Result run(Path dir, String... args) {
        return run(dir, null, List.of(args));
    }
}
