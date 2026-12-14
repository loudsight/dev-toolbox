package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.ContentHasher;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Makes an isolated tree for parallel work: a sandbox {@code <worktree.root>/<name>/} holding a detached git worktree, a
 * tree-local Maven repo ({@code m2/}, wired in through an untracked {@code .mvn/maven.config} that falls back to the
 * shared {@code ~/.m2/repository} as tail, so an install in one tree never changes what another resolves) and the
 * configured links ({@link WorktreeSettings#links()}, {@link WorktreeSettings#sandboxLinks()}), plus
 * {@code .syn-session} (id, owning repository, port offset and compose project for tests). Submodules are cloned from
 * the main tree's own, not from the network. A tracked {@code .mvn/maven.config} is never overwritten.
 *
 * <p>In the {@link WorktreeLayout#REPOS} layout the application tree is {@code <sandbox>/repos/<repo>} and each library of
 * the manifest (all, or those asked for) gets a detached git worktree of its clone beside it, at the pinned commit, sharing
 * the sandbox's Maven repo. The sandbox also gets the workspace root's links into the application ({@code AGENTS.md},
 * {@code .claude}, {@code scripts}), pointing at the tree's own copy, so that it works as a workspace root itself.
 */
public final class TreeCreation {

    /** The launcher's list of directories the cached syn is built from (the same one {@code SelfUpdate} hashes). */
    static final String SOURCES_PROPERTY = "syn.sources";

    private TreeCreation() {
    }

    /**
     * Creates the tree {@code name}, detached at {@code base} (null: the configured branch), or reuses it. Refuses a name
     * whose sandbox is not proven to be this repository's. Prints the tree's path, and nothing else, on stdout.
     */
    public static int create(Context context, String name, @Nullable String base) {
        return create(context, name, base, List.of());
    }

    /**
     * As {@link #create(Context, String, String)}, with only the named libraries ({@code repos} layout; empty: every one
     * the manifest pins). Refuses a name the manifest does not have, and any name in the superproject layout.
     */
    public static int create(Context context, String name, @Nullable String base, List<String> repos) {
        return create(context, name, base, repos, false);
    }

    /**
     * As {@link #create(Context, String, String, List)}, for a {@code WorktreeCreate} hook. Claude Code limits the agent's
     * writes to the printed directory, so in the {@code repos} layout this prints the sandbox, which holds the library
     * trees too, not the application tree.
     */
    public static int createForHook(Context context, String name, @Nullable String base, List<String> repos) {
        return create(context, name, base, repos, true);
    }

    private static int create(Context context, String name, @Nullable String base, List<String> repos, boolean fromHook) {
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "-").replaceFirst("^[.-]+", "x");
        Path main = Worktrees.mainTree(context);
        WorktreeSettings settings = WorktreeSettings.load(main);
        String start = base == null ? settings.branch() : base;
        Path sandbox = Worktrees.root(main).resolve(safe);
        Path tree = sandbox.resolve(settings.treeName());
        Path printed = fromHook && settings.layout() == WorktreeLayout.REPOS ? sandbox : tree;
        String notOwned = occupied(sandbox) ? Worktrees.notOwnedReason(main, sandbox, settings.treeName()) : null;
        if (notOwned != null) {
            context.out().errorln("worktree-create: REFUSED, " + sandbox + " left alone: " + notOwned + "; use another name");
            return ExitCodes.FAILURE;
        }
        if (Worktrees.exists(tree)) {
            context.out().errorln("worktree-create: " + tree + " already exists, reusing it");
            context.out().println(printed.toString());
            return ExitCodes.OK;
        }
        Map<String, String> pins = settings.layout() == WorktreeLayout.REPOS ? RepoManifest.at(main, start, settings.manifest()) : Map.of();
        String badRepos = reposProblem(settings, start, pins, repos);
        if (badRepos != null) {
            context.out().errorln("worktree-create: REFUSED, " + badRepos);
            return ExitCodes.FAILURE;
        }
        Map<String, String> selected = new LinkedHashMap<>(pins);
        if (!repos.isEmpty()) {
            selected.keySet().retainAll(repos);
        }
        if (context.dryRun()) {
            context.out().errorln("would create " + tree + " detached at " + start + " with " + sandbox.resolve("m2"));
            context.out().println(printed.toString());
            return ExitCodes.OK;
        }
        try {
            Worktrees.locked(Worktrees.parent(sandbox), () -> {
                Files.createDirectories(sandbox);
                // First, so that a sandbox left by a failed step below still names its owner.
                Files.writeString(sandbox.resolve(Worktrees.SESSION_FILE), Worktrees.sessionText(safe, sandbox, main), StandardCharsets.UTF_8);
                Files.createDirectories(Worktrees.parent(tree));
                Worktrees.git(main, "worktree", "add", "--detach", tree.toString(), start);
                if (settings.layout() == WorktreeLayout.REPOS) {
                    addLibraries(context, main, sandbox, tree, selected);
                } else {
                    addSubmodules(main, tree, context);
                }
                linkIntoSandbox(main, sandbox, settings.sandboxLinks());
                linkIntoTree(context, main, sandbox, tree, settings.links());
                if (settings.layout() == WorktreeLayout.REPOS) {
                    // After the tree's links, which may already have put their targets in the sandbox.
                    mirrorWorkspaceRoot(main, sandbox, settings.links());
                }
                writeMavenConfig(context, sandbox, tree);
                seedSynCache(main, tree);
                exclude(main, settings.links());
                WorktreeRegistry.put(Worktrees.parent(sandbox), WorktreeRegistry.Entry.fresh(safe, tree, Worktrees.git(tree, "rev-parse", "HEAD")));
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        context.out().println(printed.toString());
        return ExitCodes.OK;
    }

    private static @Nullable String reposProblem(WorktreeSettings settings, String start, Map<String, String> pins, List<String> repos) {
        if (settings.layout() != WorktreeLayout.REPOS) {
            return repos.isEmpty() ? null : "--repos needs " + WorktreeLayout.KEY + "=repos";
        }
        if (pins.isEmpty()) {
            return start + " has no library rows in " + settings.manifest();
        }
        List<String> unknown = RepoManifest.unknown(pins, repos);
        return unknown.isEmpty() ? null : "not in " + settings.manifest() + ": " + String.join(", ", unknown);
    }

    /** A detached worktree of each library's clone at its pinned commit, beside the application tree. */
    private static void addLibraries(Context context, Path main, Path sandbox, Path tree, Map<String, String> pins) throws IOException {
        for (Map.Entry<String, String> pin : pins.entrySet()) {
            LibraryTree library = LibraryTree.of(main, pin.getKey(), tree.resolveSibling(pin.getKey()));
            if (!Files.exists(library.main().resolve(".git"))) {
                context.out().errorln("worktree-create: " + library.name() + " is not cloned beside the main tree, left out");
                continue;
            }
            Cmd.Result added = Cmd.of("git", "-C", library.main().toString(), "worktree", "add", "--detach", library.tree().toString(),
                    pin.getValue()).mergeErr().capture();
            if (!added.ok()) {
                throw new IllegalStateException(library.name() + " would not check out at " + pin.getValue() + " (is that commit in "
                        + library.main() + "?): " + added.stdout().strip());
            }
            writeMavenConfig(context, sandbox, library.tree());
            exclude(library.main(), List.of());
        }
    }

    /** Whether something other than an empty directory is already at {@code sandbox}. */
    private static boolean occupied(Path sandbox) {
        if (!Files.isDirectory(sandbox)) {
            return Worktrees.exists(sandbox);
        }
        try (Stream<Path> children = Files.list(sandbox)) {
            return children.findAny().isPresent();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Clones each submodule from the main tree's copy (no network), then points its remote back at the real URL. */
    private static void addSubmodules(Path main, Path tree, Context context) {
        Worktrees.git(tree, "submodule", "init");
        for (String line : Cmd.of("git", "-C", main.toString(), "config", "--file", ".gitmodules", "--get-regexp", "^submodule\\..*\\.path$")
                .capture().lines()) {
            String key = line.substring(0, line.indexOf(' '));
            String submodule = key.substring("submodule.".length(), key.length() - ".path".length());
            String path = line.substring(line.indexOf(' ') + 1).strip();
            if (!Files.exists(main.resolve(path).resolve(".git"))) {
                context.out().errorln("worktree-create: " + path + " is not initialised in the main tree, left empty");
                continue;
            }
            String url = Worktrees.git(tree, "config", "submodule." + submodule + ".url");
            Worktrees.git(tree, "config", "submodule." + submodule + ".url", main.resolve(path).toString());
            Cmd.Result cloned = Cmd.of("git", "-C", tree.toString(), "-c", "protocol.file.allow=always", "submodule", "update", "--init", "--", path).capture();
            Worktrees.git(tree, "config", "submodule." + submodule + ".url", url);
            if (!cloned.ok()) {
                throw new IllegalStateException("submodule " + path + " would not check out (is its pointer commit in the main tree's copy?)");
            }
            Worktrees.git(tree.resolve(path), "remote", "set-url", "origin", url);
        }
    }

    private static void linkIntoSandbox(Path main, Path sandbox, Map<String, String> links) throws IOException {
        for (Map.Entry<String, String> link : links.entrySet()) {
            Path target = main.resolve(link.getValue()).normalize();
            Path at = sandbox.resolve(link.getKey());
            if (Files.isDirectory(target) && !Worktrees.exists(at)) {
                Files.createSymbolicLink(at, target);
            }
        }
    }

    /**
     * Repeats in the sandbox each relative link of the workspace root that leads into the main tree. The sandbox mirrors the
     * root's layout, so the same target there is the new tree's copy, never the main tree's. A configured link that the root
     * holds ({@code kb}) is linked too: without it, a write to that path from the sandbox would make a stray directory that
     * goes when the tree does.
     */
    private static void mirrorWorkspaceRoot(Path main, Path sandbox, List<String> configured) throws IOException {
        Path workspace = Worktrees.parent(Worktrees.parent(main));
        List<Path> links;
        try (Stream<Path> children = Files.list(workspace)) {
            links = children.filter(Files::isSymbolicLink).toList();
        }
        for (Path link : links) {
            Path target = Files.readSymbolicLink(link);
            Path name = link.getFileName();
            if (name == null || target.isAbsolute() || !workspace.resolve(target).normalize().startsWith(main)) {
                continue;
            }
            Path at = sandbox.resolve(name.toString());
            if (!Worktrees.exists(at)) {
                Files.createSymbolicLink(at, target);
            }
        }
        for (String link : configured) {
            Path source = workspace.resolve(link);
            Path at = sandbox.resolve(link);
            if (Files.isDirectory(source) && !Worktrees.exists(at)) {
                Files.createDirectories(Worktrees.parent(at));
                Files.createSymbolicLink(at, source.toRealPath());
            }
        }
    }

    private static void linkIntoTree(Context context, Path main, Path sandbox, Path tree, List<String> links) throws IOException {
        for (String link : links) {
            Path source = main.resolve(link);
            if (!Files.isDirectory(source)) {
                continue;
            }
            Path at = tree.resolve(link);
            if (!Worktrees.exists(at)) {
                Files.createDirectories(Worktrees.parent(at));
                Files.createSymbolicLink(at, source.toRealPath());
            } else if (Files.isSymbolicLink(at) && !Files.exists(at)) {
                completeLink(context, sandbox, tree, link, source);
            }
        }
    }

    /**
     * Gives a committed relative link that dangles in the tree ({@code kb -> ../kb}) its target, when that lies directly in
     * the sandbox. Nothing is written anywhere else.
     */
    private static void completeLink(Context context, Path sandbox, Path tree, String link, Path source) throws IOException {
        Path at = tree.resolve(link);
        Path target = Worktrees.parent(at).resolve(Files.readSymbolicLink(at)).normalize();
        if (sandbox.equals(target.getParent()) && !Worktrees.exists(target)) {
            Files.createSymbolicLink(target, source.toRealPath());
        } else {
            context.out().errorln("worktree-create: " + link + " dangles in the tree (points to " + target + "), left as it is");
        }
    }

    /**
     * Gives the tree the main tree's built syn ({@code .syn-cache/lib} and {@code plugins}, and the {@code stamp} only when it
     * holds for the tree's sources, see {@link #stampWhenSourcesMatch}). The launcher alone builds only the head, and the
     * hooks run with {@code SYN_NO_SELF_UPDATE=1}, so a fresh tree would know only {@code catalog}. Without the stamp the
     * first ordinary {@code syn} run rebuilds from the tree's own sources. Nothing is done unless the main tree has both parts.
     */
    private static void seedSynCache(Path main, Path tree) throws IOException {
        Path source = main.resolve(".syn-cache");
        Path target = tree.resolve(".syn-cache");
        if (!Files.isDirectory(source.resolve("lib")) || !Files.isDirectory(source.resolve("plugins")) || Worktrees.exists(target)) {
            return;
        }
        for (String part : List.of("lib", "plugins")) {
            try (Stream<Path> files = Files.walk(source.resolve(part))) {
                for (Path file : files.toList()) {
                    Path to = target.resolve(source.relativize(file).toString());
                    if (Files.isDirectory(file)) {
                        Files.createDirectories(to);
                    } else {
                        Files.copy(file, to, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            }
        }
        stampWhenSourcesMatch(source.resolve("stamp"), target.resolve("stamp"), tree);
    }

    /**
     * Copies the main tree's stamp only when it vouches for the tree's own sources. The stamp is the {@link ContentHasher}
     * hash of the launcher's source directories (relative paths and bytes, no absolute paths or mtimes), so it holds in any
     * tree whose sources hash to it. When the launcher's source list is unknown, or the tree differs, no stamp is written
     * and the first ordinary run rebuilds from the tree's sources.
     */
    private static void stampWhenSourcesMatch(Path mainStamp, Path treeStamp, Path tree) throws IOException {
        String sources = System.getProperty(SOURCES_PROPERTY);
        if (sources == null || !Files.isRegularFile(mainStamp)) {
            return;
        }
        List<String> directories = Stream.of(sources.split(",", -1)).map(String::trim).filter(directory -> !directory.isEmpty()).toList();
        String recorded = Files.readString(mainStamp, StandardCharsets.UTF_8).strip();
        if (directories.isEmpty() || !new ContentHasher(tree).hashModules(directories).filter(recorded::equals).isPresent()) {
            return;
        }
        Files.writeString(treeStamp, recorded + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    /** Skips a tracked {@code .mvn/maven.config}: overwriting it would leave the new tree dirty. */
    private static void writeMavenConfig(Context context, Path sandbox, Path tree) throws IOException {
        Path config = tree.resolve(".mvn").resolve("maven.config");
        if (Worktrees.exists(config)) {
            context.out().errorln("worktree-create: .mvn/maven.config is tracked, left as it is; this tree has no Maven repo of its own");
            return;
        }
        Files.createDirectories(sandbox.resolve("m2"));
        Files.createDirectories(Worktrees.parent(config));
        Files.writeString(config, "-Dmaven.repo.local=" + sandbox.resolve("m2").resolve("repository") + "\n"
                + "-Dmaven.repo.local.tail=" + Path.of(System.getProperty("user.home"), ".m2", "repository") + "\n", StandardCharsets.UTF_8);
    }

    /** Keeps what create adds to a tree out of its status. The exclude file is shared by every worktree of the repo. */
    private static void exclude(Path main, List<String> links) throws IOException {
        Path exclude = Path.of(Worktrees.git(main, "rev-parse", "--path-format=absolute", "--git-path", "info/exclude"));
        Files.createDirectories(Worktrees.parent(exclude));
        StringBuilder lines = new StringBuilder(Files.exists(exclude) ? Files.readString(exclude, StandardCharsets.UTF_8) : "");
        String before = lines.toString();
        List<String> patterns = new ArrayList<>(List.of(".mvn/maven.config"));
        links.forEach(link -> patterns.add("/" + link));
        for (String pattern : patterns) {
            if (lines.toString().lines().noneMatch(pattern::equals)) {
                lines.append(lines.isEmpty() || lines.charAt(lines.length() - 1) == '\n' ? "" : "\n").append(pattern).append('\n');
            }
        }
        if (!before.contentEquals(lines)) {
            Files.writeString(exclude, lines, StandardCharsets.UTF_8);
        }
    }
}
