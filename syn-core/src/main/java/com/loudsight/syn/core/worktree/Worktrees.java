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
 * {@code <root>/<name>/<tree-name>} (the tree name is {@code repos/<repo>} in the {@link WorktreeLayout#REPOS} layout); its sandbox {@code <root>/<name>} records its owner in {@code .syn-session}.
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

    /**
     * {@code worktree.root} of {@code .syn/config.properties}, default {@code wt} beside the main tree (beside its
     * {@code repos/} directory in the repos layout).
     */
    public static Path root(Path main) {
        SynConfig config = SynConfig.load(main);
        String up = WorktreeLayout.of(config) == WorktreeLayout.REPOS ? "../.." : "..";
        return config.path(ROOT_KEY).orElseGet(() -> main.resolve(up).resolve("wt").normalize());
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

    /** The output of {@code git -C dir args}; throws, naming the command and what it printed, when git fails. */
    public static String git(Path dir, String... args) {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Cmd.Result result = Cmd.of(command).capture();
        if (!result.ok()) {
            throw new IllegalStateException(String.join(" ", command) + " exited " + result.exitCode() + ": " + result.stdout().strip());
        }
        return result.stdout().strip();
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
     * Why {@code sandbox} is not this repository's to touch, or null when it is proven to be. A session naming another
     * repository ({@code repo=}) or a checkout of another repository anywhere directly in the sandbox (or, in the repos
     * layout, a {@code repos/<library>} checkout that is not of that library's clone) rules it out, as does a tree of
     * the other layout, whose libraries this layout would not see.
     * Otherwise the proof is the git directory of the checkout {@code treeName}, or, when that checkout is gone, the
     * recorded {@code repo=} or the main tree's worktree list (sessions made before the owner was recorded).
     */
    public static @Nullable String notOwnedReason(Path main, Path sandbox, String treeName) {
        Optional<String> repo = sessionValue(sandbox, "repo");
        if (repo.isPresent() && !samePath(Path.of(repo.get()), main)) {
            return "belongs to another repository (" + repo.get() + ")";
        }
        Path ownGitDir = commonGitDir(main).orElseThrow(() -> new IllegalStateException(main + " is not a git repository"));
        String foreign = foreignCheckout(main, sandbox, treeName, ownGitDir);
        if (foreign != null) {
            return foreign;
        }
        Path tree = sandbox.resolve(treeName);
        boolean proven = exists(tree) ? exists(tree.resolve(".git")) : repo.isPresent() || listsWorktree(main, sandbox, treeName);
        return proven ? null : "ownership cannot be proven (no checkout of this repository and no record of it)";
    }

    /** Why some checkout in the sandbox rules it out, or null. */
    private static @Nullable String foreignCheckout(Path main, Path sandbox, String treeName, Path ownGitDir) {
        String app = String.valueOf(main.getFileName());
        boolean repos = Path.of(treeName).getNameCount() > 1;
        Path otherLayout = repos ? sandbox.resolve(app) : sandbox.resolve(WorktreeLayout.REPOS_DIR).resolve(app);
        if (exists(otherLayout.resolve(".git")) && commonGitDir(otherLayout).filter(dir -> samePath(dir, ownGitDir)).isPresent()) {
            return "holds a tree of the other layout (" + otherLayout + "); set " + WorktreeLayout.KEY + " to match";
        }
        for (Path child : directories(sandbox)) {
            String reason = foreign(child, ownGitDir);
            if (reason != null) {
                return reason;
            }
        }
        for (LibraryTree library : LibraryTree.in(main, sandbox, treeName)) {
            String reason = foreign(library.tree(), commonGitDir(library.main()).orElse(ownGitDir));
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    /** Why {@code child}, when it is a checkout, is not one of the repository whose git directory is {@code expected}. */
    private static @Nullable String foreign(Path child, Path expected) {
        if (!exists(child.resolve(".git"))) {
            return null;
        }
        Optional<Path> gitDir = commonGitDir(child);
        if (gitDir.isEmpty()) {
            return "ownership cannot be proven (git cannot read " + child + ")";
        }
        return samePath(gitDir.get(), expected) ? null : "belongs to another repository (" + child + " uses " + gitDir.get() + ")";
    }

    /** The real directories (links not followed) directly in {@code dir}; none when it is not a directory. */
    private static List<Path> directories(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> children = Files.list(dir)) {
            return children.filter(child -> Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Optional<Path> commonGitDir(Path checkout) {
        Cmd.Result result = Cmd.of("git", "-C", checkout.toString(), "rev-parse", "--path-format=absolute", "--git-common-dir").discardErr().capture();
        return result.ok() ? Optional.of(Path.of(result.stdout().strip())) : Optional.empty();
    }

    /** Whether the main tree still records a worktree at the sandbox's checkout {@code treeName}. */
    public static boolean listsWorktree(Path main, Path sandbox, String treeName) {
        if (!Files.isDirectory(sandbox)) {
            return false;
        }
        try {
            String wanted = "worktree " + sandbox.toRealPath().resolve(treeName);
            return git(main, "worktree", "list", "--porcelain").lines().anyMatch(wanted::equals);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean samePath(Path first, Path second) {
        try {
            return Files.isSameFile(first, second);
        } catch (IOException e) {
            return first.toAbsolutePath().normalize().equals(second.toAbsolutePath().normalize());
        }
    }

    /**
     * Whatever looks like a sandbox under {@code root}, whoever owns it: directories holding a checkout called
     * {@code treeName} or a {@code .syn-session} (a checkout that is gone, or another repository's).
     */
    public static List<Path> candidates(Path root, String treeName) {
        try (Stream<Path> children = Files.list(root)) {
            return children.filter(child -> Files.isDirectory(child.resolve(treeName)) || Files.isRegularFile(child.resolve(SESSION_FILE)))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** This repository's sandboxes under {@code root}: the candidates proven to be its own ({@link #notOwnedReason}). */
    public static List<Path> sandboxes(Path root, Path main, String treeName) {
        return candidates(root, treeName).stream().filter(child -> notOwnedReason(main, child, treeName) == null).toList();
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
