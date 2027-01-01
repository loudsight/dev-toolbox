package com.loudsight.syn.core.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/** Where the transcripts of a Claude Code session are and how large their text is. */
public final class TranscriptFiles {

    private TranscriptFiles() {
    }

    /** The subagent (worker) transcripts of {@code sessionDir} last modified on or after {@code from} (UTC), sorted. */
    public static List<Path> workers(Path sessionDir, LocalDate from) {
        try (Stream<Path> list = Files.list(sessionDir.resolve("subagents"))) {
            return list.filter(path -> {
                String name = String.valueOf(path.getFileName());
                return name.startsWith("agent-") && name.endsWith(".jsonl") && !modifiedBefore(path, from);
            }).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * One list per worker of {@code sessions}: its transcript segments, oldest first (a resumed session starts another
     * one), a file reached through two paths once. Sorted by the newest segment's path. Two files of one agent name are
     * one worker only when the later one repeats a record of the earlier one or follows on from it, so that unrelated
     * transcripts never lend each other a verification.
     */
    public static List<List<Path>> workerSegments(List<Path> sessions) {
        Map<String, Map<Path, Path>> byAgent = new HashMap<>();
        for (Path session : sessions) {
            for (Path file : workers(session, LocalDate.MIN)) {
                byAgent.computeIfAbsent(String.valueOf(file.getFileName()), ignored -> new LinkedHashMap<>())
                        .putIfAbsent(realPath(file), file);
            }
        }
        return byAgent.values().stream()
                .flatMap(files -> chains(List.copyOf(files.values())).stream())
                .sorted(Comparator.comparing((List<Path> segments) -> segments.get(segments.size() - 1)))
                .toList();
    }

    /** The files of one agent name split into linked chains; a file alone is not read. */
    private static List<List<Path>> chains(List<Path> files) {
        if (files.size() == 1) {
            return List.of(files);
        }
        List<List<Path>> chains = new ArrayList<>();
        List<Set<String>> records = new ArrayList<>();
        for (Segment segment : files.stream().map(TranscriptFiles::segment).sorted(Comparator.comparing(Segment::endedAt)).toList()) {
            int at = 0;
            while (at < records.size() && Collections.disjoint(records.get(at), segment.links())) {
                at++;
            }
            if (at == records.size()) {
                chains.add(new ArrayList<>());
                records.add(new HashSet<>());
            }
            chains.get(at).add(segment.file());
            records.get(at).addAll(segment.uuids());
        }
        return List.copyOf(chains);
    }

    /** The session a worker transcript belongs to: the name of the directory above its {@code subagents} one. */
    static String session(Path file) {
        Path subagents = file.toAbsolutePath().getParent();
        Path session = subagents == null ? null : subagents.getParent();
        return session == null ? "" : String.valueOf(session.getFileName());
    }

    private static Path realPath(Path file) {
        try {
            return file.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * One transcript file: its record uuids, those plus the parent uuids it names, and its latest timestamp (the
     * earliest possible one when it has none). The last and not the first: a segment that repeats the records of an
     * earlier one starts where that one does.
     */
    private record Segment(Path file, Instant endedAt, Set<String> uuids, Set<String> links) {
    }

    private static Segment segment(Path file) {
        Instant last = Instant.MIN;
        Set<String> uuids = new HashSet<>();
        Set<String> links = new HashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                JsonNode node = line.isBlank() ? null : SessionLedger.parse(line);
                if (node == null) {
                    continue;
                }
                Instant at = SessionLedger.timestamp(node);
                if (at != null && at.isAfter(last)) {
                    last = at;
                }
                String uuid = node.path("uuid").asString("");
                if (!uuid.isEmpty()) {
                    uuids.add(uuid);
                    links.add(uuid);
                }
                String parent = node.path("parentUuid").asString("");
                if (!parent.isEmpty()) {
                    links.add(parent);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Segment(file, last, uuids, links);
    }

    /** True when {@code file} was last modified before {@code from} (UTC). */
    public static boolean modifiedBefore(Path file, LocalDate from) {
        try {
            return Files.getLastModifiedTime(file).toInstant().atOffset(ZoneOffset.UTC).toLocalDate().isBefore(from);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The characters of a tool result's {@code content}: the string itself, or the sum of its blocks' {@code text}. */
    public static long textChars(JsonNode content) {
        if (content.isString()) {
            return content.asString().length();
        }
        long chars = 0;
        for (JsonNode block : content) {
            chars += block.path("text").asString("").length();
        }
        return chars;
    }
}
