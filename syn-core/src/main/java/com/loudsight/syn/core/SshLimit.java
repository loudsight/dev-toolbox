package com.loudsight.syn.core;

import com.loudsight.scriptkit.Cmd;
import java.time.Duration;

/**
 * How long one ssh or docker call may take, by what it does. Ssh's own options end a dead connection, not a remote
 * command that is alive and stuck. Killing the local side does not stop what runs on the host, and the failure says so.
 */
public enum SshLimit {

    /** Reading: ps, inspect, stat, a query, a window of logs. */
    READ(Duration.ofMinutes(2)),

    /** Changing: restart, start or stop, delete, grant. */
    CHANGE(Duration.ofMinutes(10)),

    /** Copying, backing up, restoring, migrating: a false kill is worse than a slow failure. */
    TRANSFER(Duration.ofMinutes(15));

    private static final String ADVICE = "it may still be running on the host; check before re-running";

    private final Duration limit;

    SshLimit(Duration limit) {
        this.limit = limit;
    }

    public Duration limit() {
        return limit;
    }

    /** {@code command}, failing once this class's time has passed. */
    public Cmd on(Cmd command) {
        return command.timeout(limit, ADVICE);
    }
}
