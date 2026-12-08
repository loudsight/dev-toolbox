package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.spi.Context;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where the parallel-work trees live and which of them belong to this repository. A tree is
 * {@code <root>/<name>/<tree-name>}; its sandbox {@code <root>/<name>} records its owner in {@code .syn-session}.
 * Several repositories may share one root, so a sandbox of another repository is never this repository's to touch.
 */
public final class Worktrees {

    public static final String SESSION_FILE = ".syn-session";
    public static final String ROOT_KEY = "worktree.root";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private Worktrees() {
    }

    /** The main checkout, even when syn runs from inside a linked worktree. */
    public static Path mainTree(Context context) {
        Path gitDir = Path.of(git(context.repoRoot(), "rev-parse", "--path-format=absolute", "--git-common-dir"));
        Path parent = gitDir.getParent();
        return ".git".equals(String.valueOf(gitDir.getFileName())) && parent != null ? parent : gitDir;
    }

    /** {@code worktree.root} of {@code .syn/config.properties}, default {@code wt} beside the main tree. */
    public static Path root(Path main) {
        return SynConfig.load(main).path(ROOT_KEY).orElseGet(() -> main.resolve("..").resolve("wt").normalize());
    }

    /** A hook's JSON payload from {@code stdin}, reduced to one string field. */
    public static String hookField(InputStream stdin, String field) {
        try {
            String value = MAPPER.readTree(new String(stdin.readAllBytes(), StandardCharsets.UTF_8)).path(field).asString("");
            if (value.isBlank()) {
                throw new IllegalArgumentException("hook payload has no " + field);
            }
            return value;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The output of {@code git -C dir args}; throws when git fails. */
    public static String git(Path dir, String... args) {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        return Cmd.of(command).capture().orThrow();
    }

    /** The parent of a path that is known to have one. */
    public static Path parent(Path path) {
        return Objects.requireNonNull(path.getParent(), () -> path + " has no parent");
    }

    /** The sandbox {@code path} (a tree, its sandbox, or anything inside the tree) belongs to, if it is directly under {@code root}. */
    public static @Nullable Path sandboxOf(Path path, Path root) {
        Path current = path.toAbsolutePath().normalize();
        while (current != null && !root.equals(current.getParent())) {
            current = current.getParent();
        }
        return current;
    }

    /** One {@code key=value} line of the sandbox's {@code .syn-session}. */
    public static Optional<String> sessionValue(Path sandbox, String key) {
        try {
            return Files.readAllLines(sandbox.resolve(SESSION_FILE), StandardCharsets.UTF_8).stream()
                    .filter(line -> line.startsWith(key + "=")).map(line -> line.substring(key.length() + 1).strip()).findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether {@code sandbox} belongs to the repository at {@code main}: its session names it ({@code repo=}), or, for a
     * session that names none, it holds a checkout called {@code treeName}.
     */
    public static boolean ownedBy(Path sandbox, Path main, String treeName) {
        Optional<String> repo = sessionValue(sandbox, "repo");
        return repo.isPresent() ? sameRepo(Path.of(repo.get()), main) : Files.isDirectory(sandbox.resolve(treeName));
    }

    private static boolean sameRepo(Path recorded, Path main) {
        try {
            return Files.isSameFile(recorded, main);
        } catch (IOException e) {
            return recorded.toAbsolutePath().normalize().equals(main.toAbsolutePath().normalize());
        }
    }

    /** This repository's sandboxes under {@code root}: those holding its checkout or its {@code .syn-session}. */
    public static List<Path> sandboxes(Path root, Path main, String treeName) {
        try (Stream<Path> children = Files.list(root)) {
            return children.filter(child -> Files.isDirectory(child.resolve(treeName)) || Files.isRegularFile(child.resolve(SESSION_FILE)))
                    .filter(child -> ownedBy(child, main, treeName))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The {@code .syn-session} text of a new sandbox: name, id, owning repository, creation time, the lowest port offset
     * no sibling sandbox holds, and a compose project that carries the repository's name.
     */
    public static String sessionText(String name, Path sandbox, Path main) throws IOException {
        Path repo = main.toAbsolutePath().normalize();
        Set<Integer> taken = new HashSet<>();
        try (Stream<Path> siblings = Files.list(parent(sandbox))) {
            for (Path sibling : siblings.toList()) {
                sessionValue(sibling, "port-offset").ifPresent(offset -> taken.add(Integer.parseInt(offset) / 100));
            }
        }
        int slot = 1;
        while (taken.contains(slot)) {
            slot++;
        }
        return "name=" + name + "\nid=" + UUID.randomUUID() + "\nrepo=" + repo + "\ncreated=" + ZonedDateTime.now(ZoneOffset.UTC)
                + "\nport-offset=" + slot * 100 + "\ncompose-project=" + composeProject(repo, name) + "\n";
    }

    private static String composeProject(Path repo, String name) {
        String repoName = String.valueOf(repo.getFileName()).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        return "syn-" + repoName + "-" + name.toLowerCase(Locale.ROOT);
    }

    /** The submodule paths of {@code tree} ({@code .gitmodules}). */
    public static List<String> submodulePaths(Path tree) {
        return Cmd.of("git", "-C", tree.toString(), "config", "--file", ".gitmodules", "--get-regexp", "^submodule\\..*\\.path$")
                .capture().lines().stream().map(line -> line.substring(line.indexOf(' ') + 1).strip()).toList();
    }

    /** Whether a live Claude Code session (its registry entry names a running pid) has its working directory inside {@code tree}. */
    public static boolean hasOpenSession(Path tree) {
        Path registry = Path.of(System.getProperty("user.home"), ".claude", "sessions");
        if (!Files.isDirectory(registry)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(registry)) {
            for (Path entry : entries.filter(file -> file.toString().endsWith(".json")).toList()) {
                JsonNode session = MAPPER.readTree(Files.readString(entry, StandardCharsets.UTF_8));
                String cwd = session.path("cwd").asString("");
                if (!cwd.isEmpty() && Path.of(cwd).normalize().startsWith(tree) && ProcessHandle.of(session.path("pid").asLong(-1)).isPresent()) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return false;
    }

    /** Work that needs the lock; may throw IOException. */
    @FunctionalInterface
    public interface Locked {
        void run() throws IOException;
    }

    /**
     * Runs {@code action} holding an exclusive cross-process lock on {@code <root>/.lock}. Creating and removing trees
     * edits the shared {@code .git/config} and worktree registry, and git fails ("could not lock config file") when
     * several trees are made at once.
     */
    public static void locked(Path root, Locked action) throws IOException {
        Files.createDirectories(root);
        try (FileChannel channel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            Objects.requireNonNull(lock);
            action.run();
        }
    }

    /** Whether something, a dangling link included, is at {@code path}. */
    public static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }
}
