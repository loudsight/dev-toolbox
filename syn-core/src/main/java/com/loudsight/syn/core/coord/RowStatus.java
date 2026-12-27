package com.loudsight.syn.core.coord;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Every status a plan or backlog row may have, the one list the commands read. Each names the {@link Work} it
 * stands for, and every decision about a status is a switch over that without a default, so a new one cannot be left
 * unhandled.
 */
public enum RowStatus {

    /** Not started. */
    READY("ready", Work.DISPATCH),
    /** A worker is on it, and holds a slot. */
    RUNNING("running", Work.RUNNING),
    /** Its code is landed and is being verified: in progress, with nothing to land or dispatch. */
    VERIFYING("verifying", Work.IN_PROGRESS),
    /** Finished in its tree, not landed. */
    DONE_UNLANDED("done-unlanded", Work.LAND),
    /** Landed and failing; someone is on it. */
    BROKEN("broken", Work.IN_PROGRESS),
    /** Waits on its blockers. */
    BLOCKED("blocked", Work.WAITING),
    /** Waits to be split. */
    NEEDS_SPLIT("needs-split", Work.WAITING),
    /** Closed. */
    LANDED("landed", Work.FINISHED),
    /** Closed without landing. */
    DROPPED("dropped", Work.FINISHED);

    /** What a status means for the coordinator. */
    public enum Work {
        /** Startable by a worker once its blockers are met. */
        DISPATCH,
        /** Startable by the coordinator: land it. */
        LAND,
        /** In progress in a worker slot. */
        RUNNING,
        /** In progress outside the worker slots. */
        IN_PROGRESS,
        /** Cannot start yet. */
        WAITING,
        /** Nothing left to do. */
        FINISHED
    }

    private final String word;
    private final Work work;

    RowStatus(String word, Work work) {
        this.word = word;
        this.work = work;
    }

    /** As written in the status cell. */
    public String word() {
        return word;
    }

    public Work work() {
        return work;
    }

    /** Started and not closed: it counts against the engine cap. */
    public boolean inFlight() {
        return switch (work) {
            case RUNNING, IN_PROGRESS, LAND -> true;
            case DISPATCH, WAITING, FINISHED -> false;
        };
    }

    /** Not started: it belongs in the backlog unless handed over or waiting on the owner. */
    public boolean queued() {
        return switch (work) {
            case DISPATCH, WAITING -> true;
            case LAND, RUNNING, IN_PROGRESS, FINISHED -> false;
        };
    }

    /** Every status word, as written in a status cell. */
    public static Set<String> words() {
        return Arrays.stream(values()).map(RowStatus::word).collect(Collectors.toUnmodifiableSet());
    }

    /** Whether {@code word} names this status. */
    public boolean is(String word) {
        return this.word.equals(word);
    }

    /** Whether {@code word} names a status of work started and not closed. */
    public static boolean inFlight(String word) {
        return of(word).filter(RowStatus::inFlight).isPresent();
    }

    /** Whether {@code word} names a closed status. */
    public static boolean finished(String word) {
        return of(word).filter(status -> status.work == Work.FINISHED).isPresent();
    }

    /** The status a cell's first word names; empty for a word that names none. */
    public static Optional<RowStatus> of(String word) {
        return Arrays.stream(values()).filter(status -> status.word.equals(word)).findFirst();
    }

    /** The allowed words, for a message. */
    public static String allowed() {
        return Arrays.stream(values()).map(RowStatus::word).collect(Collectors.joining(", "));
    }
}
