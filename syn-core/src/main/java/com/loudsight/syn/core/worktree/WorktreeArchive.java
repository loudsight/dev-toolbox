package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Archives a tree's work before it is removed, so nothing is dropped: for the repository and each submodule or library
 * checkout that is
 * dirty or holds commits the main tree's branch lacks, a git bundle of the commits past that branch
 * (ref {@code refs/worktree/syn-archive/head}) plus, when dirty, a snapshot commit of the working state taken through a
 * throwaway index (ref {@code refs/worktree/syn-archive/snapshot}; the tree's own index is untouched), each bundle
 * checked with {@code git bundle verify}, and a {@code git diff --binary} patch from the branch to the tip. Each archive
 * is a directory {@code <archive>/<name>-<time>/} with a {@code RECOVER.txt}, and gets a line in
 * {@code <archive>/index.tsv}. Any failure throws, and the caller then keeps the tree.
 */
public final class WorktreeArchive {

    public static final String INDEX = "index.tsv";
    public static final String HEAD_REF = "refs/worktree/syn-archive/head";
    public static final String SNAPSHOT_REF = "refs/worktree/syn-archive/snapshot";
    private static final String INDEX_HEADER = "# archived-at\tname\trow\tstate\thead\tdirty\tdir";

    private WorktreeArchive() {
    }

    /** What the index records about the tree being archived. */
    public record Subject(String name, String row, String state, String head, int dirty) {
    }

    /** Archives the tree in {@code sandbox} under the settings' archive root; returns the archive directory. */
    public static Path archive(Path main, Path sandbox, Subject subject, WorktreeSettings settings) throws IOException {
        Path tree = sandbox.resolve(settings.treeName());
        String branch = settings.branch();
        Path dir = settings.archiveRoot().resolve(subject.name() + "-" + now().replace(':', '-'));
        Files.createDirectories(dir);
        List<String> recover = new ArrayList<>();
        if (Files.isDirectory(tree) && hasWork(main, tree, branch)) {
            recover.add(archiveRepo(tree, tipOf(main, branch), dir, "tree"));
        }
        for (String submodule : Worktrees.submodulePaths(tree)) {
            Path inTree = tree.resolve(submodule);
            if (Files.exists(inTree.resolve(".git")) && hasWork(main.resolve(submodule), inTree, branch)) {
                recover.add(archiveRepo(inTree, tipOf(main.resolve(submodule), branch), dir, submodule.replace('/', '_')));
            }
        }
        Map<String, String> pins = RepoManifest.at(main, branch, settings.manifest());
        for (LibraryTree library : LibraryTree.in(main, sandbox, settings.treeName())) {
            if (!library.landed(branch, pins) || !status(library.tree()).isEmpty()) {
                recover.add(archiveRepo(library.tree(), tipOf(library.main(), branch), dir, library.name()));
            }
        }
        if (recover.isEmpty()) {
            throw new IOException("nothing to archive in " + tree + " although work was expected");
        }
        Files.write(dir.resolve("RECOVER.txt"), recoverText(subject, recover), StandardCharsets.UTF_8);
        appendIndex(settings.archiveRoot(), subject, dir);
        return dir;
    }

    /** Whether {@code repo} is dirty or on a commit that {@code mainRepo}'s {@code branch} does not contain. */
    public static boolean hasWork(Path mainRepo, Path repo, String branch) {
        String head = Cmd.of("git", "-C", repo.toString(), "rev-parse", "HEAD").discardErr().capture().stdout().strip();
        boolean landed = !head.isEmpty()
                && Cmd.of("git", "-C", mainRepo.toString(), "merge-base", "--is-ancestor", head, branch).discardErr().capture().ok();
        return !landed || !status(repo).isEmpty();
    }

    private static @Nullable String tipOf(Path repo, String branch) {
        String sha = Cmd.of("git", "-C", repo.toString(), "rev-parse", "--verify", "-q", branch).discardErr().capture().stdout().strip();
        return sha.isEmpty() ? null : sha;
    }

    /** The {@code git status --porcelain} lines of {@code repo}, untracked files included. */
    public static List<String> status(Path repo) {
        return Cmd.of("git", "--no-optional-locks", "-C", repo.toString(), "status", "--porcelain", "--untracked-files=all").capture().lines();
    }

    /** Bundles, verifies and diffs one repo; returns the RECOVER.txt line for it. */
    private static String archiveRepo(Path repo, @Nullable String upstream, Path dir, String label) throws IOException {
        String head = Worktrees.git(repo, "rev-parse", "HEAD");
        boolean dirty = !status(repo).isEmpty();
        String tip = dirty ? snapshot(repo, head) : head;
        String base = base(repo, head, upstream);
        List<String> bundle = new ArrayList<>(List.of("git", "-C", repo.toString(), "bundle", "create", "-q", dir.resolve(label + ".bundle").toString(), HEAD_REF));
        Worktrees.git(repo, "update-ref", HEAD_REF, head);
        if (dirty) {
            Worktrees.git(repo, "update-ref", SNAPSHOT_REF, tip);
            bundle.add(SNAPSHOT_REF);
        }
        if (base != null) {
            bundle.add("^" + base);
        }
        try {
            Cmd.of(bundle).mergeErr().capture().orThrow();
            Cmd.of("git", "-C", repo.toString(), "bundle", "verify", "-q", dir.resolve(label + ".bundle").toString()).mergeErr().capture().orThrow();
            int diffExit = Cmd.of("git", "-C", repo.toString(), "diff", "--binary", base == null ? head : base, tip).toFile(dir.resolve(label + ".patch"));
            if (diffExit != 0) {
                throw new IOException("git diff exited " + diffExit + " in " + repo);
            }
        } finally {
            Cmd.of("git", "-C", repo.toString(), "update-ref", "-d", HEAD_REF).discardErr().capture();
            Cmd.of("git", "-C", repo.toString(), "update-ref", "-d", SNAPSHOT_REF).discardErr().capture();
        }
        return label + ": head " + head + (dirty ? ", snapshot " + tip : "") + (base == null ? ", full history" : ", past " + base);
    }

    /** Where the bundle starts: the merge base with the main tree's branch, when this repo has that commit. */
    private static @Nullable String base(Path repo, String head, @Nullable String upstream) {
        if (upstream == null || !Cmd.of("git", "-C", repo.toString(), "cat-file", "-e", upstream + "^{commit}").discardErr().capture().ok()) {
            return null;
        }
        String base = Cmd.of("git", "-C", repo.toString(), "merge-base", head, upstream).discardErr().capture().stdout().strip();
        return base.isEmpty() ? null : base;
    }

    /** A commit of the working state (tracked changes and untracked, unignored files) on top of HEAD, via a throwaway index. */
    private static String snapshot(Path repo, String head) throws IOException {
        Path index = Files.createTempFile("syn-archive", ".index");
        Files.delete(index);
        try {
            withIndex(repo, index, "read-tree", head);
            withIndex(repo, index, "add", "-A");
            String tree = withIndex(repo, index, "write-tree");
            return Cmd.of("git", "-C", repo.toString(), "commit-tree", tree, "-p", head, "-m", "syn worktree-sweep: snapshot of uncommitted work")
                    .env("GIT_AUTHOR_NAME", "syn worktree-sweep").env("GIT_AUTHOR_EMAIL", "syn@localhost")
                    .env("GIT_COMMITTER_NAME", "syn worktree-sweep").env("GIT_COMMITTER_EMAIL", "syn@localhost")
                    .capture().orThrow();
        } finally {
            Files.deleteIfExists(index);
        }
    }

    private static String withIndex(Path repo, Path index, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        return Cmd.of(command).env("GIT_INDEX_FILE", index.toString()).capture().orThrow();
    }

    private static List<String> recoverText(Subject subject, List<String> repos) {
        List<String> lines = new ArrayList<>();
        lines.add("Archive of " + subject.name() + " (row " + subject.row() + ", state " + subject.state() + ", head " + subject.head() + ")");
        repos.forEach(repo -> lines.add("  " + repo));
        lines.add("Recover into the main tree (or the submodule or library clone, for <name>.bundle):");
        lines.add("  git fetch <this dir>/tree.bundle 'refs/worktree/syn-archive/*:refs/syn-archive/" + subject.name() + "/*'");
        lines.add("  then: git log refs/syn-archive/" + subject.name() + "/head; the snapshot ref holds uncommitted work. The .patch files are the same as diffs.");
        return lines;
    }

    private static void appendIndex(Path archiveRoot, Subject subject, Path dir) throws IOException {
        Path index = archiveRoot.resolve(INDEX);
        StringBuilder text = new StringBuilder(Files.exists(index) ? "" : INDEX_HEADER + "\n");
        text.append(String.join("\t", now(), subject.name(), subject.row(), subject.state(), subject.head(),
                Integer.toString(subject.dirty()), dir.toString())).append('\n');
        Files.writeString(index, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String now() {
        return ZonedDateTime.now(ZoneOffset.UTC).toInstant().toString();
    }
}
