package com.loudsight.syn.plugin.kit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Claude Code's per-session temp folders and what says whose they are. Two layouts sit under the temp root
 * ({@code /private/tmp/claude-<uid>}): {@code <project>/<session id>/}, named for its owner, and
 * {@code s/<number>/}, whose number says nothing. The owner of the latter is read from the environment record a
 * transcript keeps of its own scratchpad directory; text that only <em>mentions</em> a folder (a command, a tool
 * result) is not ownership. Nothing here follows a symlink.
 */
final class SessionScratch {

    /** Written into {@code s/<number>} by a real run, so the owner is still known once its transcript is deleted. */
    static final String OWNERS_FILE = ".session-owners";

    private static final Pattern UUID_NAME = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern NUMBER_NAME = Pattern.compile("\\d+");
    private static final String NUMBERED = "s";
    private static final String SCRATCHPAD_FIELD = "scratchpadDirectory";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private SessionScratch() {
    }

    /** One session temp folder; {@code numbered} ones carry no owner in their name, so {@code owners} may be empty. */
    record Folder(Path dir, boolean numbered, Set<String> owners) {
    }

    /** Bytes held by a folder and the newest modification below it (the folder itself and the owners file aside). */
    record Weight(long bytes, Instant newest) {
    }

    /**
     * Every transcript of this machine: the sessions that still have one, when each was last written, and which
     * numbered scratchpad directories each session says are its own.
     */
    record Transcripts(Map<String, Instant> written, Map<String, Set<String>> scratchpadOwners) {
    }

    static Transcripts transcripts(List<Path> projectRoots) throws IOException {
        Map<String, Instant> written = new HashMap<>();
        Map<String, Set<String>> owners = new HashMap<>();
        for (Path root : projectRoots) {
            for (Path project : children(root)) {
                for (Path entry : children(project)) {
                    String name = String.valueOf(entry.getFileName());
                    String id = name.endsWith(".jsonl") ? name.substring(0, name.length() - ".jsonl".length()) : name;
                    if (!UUID_NAME.matcher(id).matches()) {
                        continue;
                    }
                    for (Path file : jsonlUnder(entry)) {
                        read(file, id, owners);
                        written.merge(id, Files.getLastModifiedTime(file).toInstant(), (a, b) -> a.isAfter(b) ? a : b);
                    }
                    // a session folder without any transcript file is still a session that was not deleted
                    written.putIfAbsent(id, Instant.EPOCH);
                }
            }
        }
        return new Transcripts(written, owners);
    }

    private static List<Path> jsonlUnder(Path entry) throws IOException {
        try (Stream<Path> files = Files.walk(entry)) {
            return files.filter(f -> f.toString().endsWith(".jsonl") && Files.isRegularFile(f)).toList();
        } catch (UncheckedIOException e) {
            throw new IOException("cannot list " + entry, e);
        }
    }

    private static void read(Path file, String id, Map<String, Set<String>> owners) throws IOException {
        // decoded leniently: a truncated character in one transcript must not stop the whole run
        try (var reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.contains(SCRATCHPAD_FIELD)) {
                    String scratchpad = ownScratchpad(line);
                    if (scratchpad != null) {
                        owners.computeIfAbsent(scratchpad, ignored -> new HashSet<>()).add(id);
                    }
                }
            }
        }
    }

    private static @Nullable String ownScratchpad(String line) {
        try {
            JsonNode attachment = MAPPER.readTree(line).path("attachment");
            if (!"environment".equals(attachment.path("type").asString(""))) {
                return null;
            }
            String dir = attachment.path("snapshot").path(SCRATCHPAD_FIELD).asString("");
            return dir.isEmpty() ? null : dir;
        } catch (JacksonException e) {
            return null;
        }
    }

    /** The session folders under {@code tempRoot}; anything of another shape, and any symlink, is not one. */
    static List<Folder> folders(Path tempRoot, Transcripts transcripts) throws IOException {
        Map<Path, Set<String>> claimed = new HashMap<>();
        for (var claim : transcripts.scratchpadOwners().entrySet()) {
            Path parent = Path.of(claim.getKey()).getParent();
            if (parent != null && Files.isDirectory(parent)) {
                claimed.computeIfAbsent(parent.toRealPath(), ignored -> new HashSet<>()).addAll(claim.getValue());
            }
        }
        List<Folder> folders = new ArrayList<>();
        for (Path top : children(tempRoot)) {
            boolean numbered = NUMBERED.equals(String.valueOf(top.getFileName()));
            for (Path dir : children(top)) {
                String name = String.valueOf(dir.getFileName());
                if (!(numbered ? NUMBER_NAME : UUID_NAME).matcher(name).matches()) {
                    continue;
                }
                // a resumed or forked session may work in another's folder: every claimant must be over
                Set<String> owners = new HashSet<>(claimed.getOrDefault(dir.toRealPath(), Set.of()));
                if (numbered) {
                    owners.addAll(recordedOwners(dir));
                } else {
                    owners.add(name);
                }
                folders.add(new Folder(dir, numbered, owners));
            }
        }
        return folders;
    }

    /** The real (not linked) directories and {@code .jsonl} files directly inside {@code dir}. */
    private static List<Path> children(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(e -> Files.isDirectory(e, LinkOption.NOFOLLOW_LINKS)
                    || (e.toString().endsWith(".jsonl") && Files.isRegularFile(e, LinkOption.NOFOLLOW_LINKS))).sorted().toList();
        }
    }

    private static Set<String> recordedOwners(Path folder) throws IOException {
        Path file = folder.resolve(OWNERS_FILE);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new HashSet<>();
        }
        return new HashSet<>(Files.readAllLines(file).stream().filter(l -> UUID_NAME.matcher(l).matches()).toList());
    }

    /** Records {@code folder}'s owners beside its scratchpad; a link planted under that name is left alone. */
    static void recordOwners(Folder folder) throws IOException {
        Path file = folder.dir().resolve(OWNERS_FILE);
        if (!folder.numbered() || folder.owners().isEmpty() || Files.isSymbolicLink(file) || folder.owners().equals(recordedOwners(folder.dir()))) {
            return;
        }
        Files.write(file, folder.owners().stream().sorted().toList(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    static Weight weigh(Path folder) throws IOException {
        long[] bytes = {0};
        Instant[] newest = {Instant.EPOCH};
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(folder)) {
                    note(attrs);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!file.equals(folder.resolve(OWNERS_FILE))) {
                    bytes[0] += attrs.size();
                    note(attrs);
                }
                return FileVisitResult.CONTINUE;
            }

            private void note(BasicFileAttributes attrs) {
                Instant at = attrs.lastModifiedTime().toInstant();
                if (at.isAfter(newest[0])) {
                    newest[0] = at;
                }
            }
        });
        return new Weight(bytes[0], newest[0]);
    }

    /** Deletes the folder and everything in it; a symlink is removed, never entered. */
    static void delete(Path folder) throws IOException {
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, @Nullable IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
