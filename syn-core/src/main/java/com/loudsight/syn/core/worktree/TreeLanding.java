package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Lands a parallel-work tree's commits on the main tree's branch ({@link WorktreeSettings#branch()}), the only way work
 * leaves a tree. The tree is rebased onto the branch; each submodule whose pointer the tree changed is rebased onto the
 * main tree's submodule branch (a fresh pointer commit records the rebased submodule commit); then submodules are
 * fast-forwarded first and the superproject last, so a pointer never names a commit the main tree's submodule lacks.
 * A sandbox not proven to be this repository's ({@link Worktrees#notOwnedReason}) is refused before anything is run in it.
 * Refuses, changing nothing in the main tree, when the tree is dirty, the main tree is not on the branch, or the main
 * tree has uncommitted changes in a file the landing touches (its other dirty files are left alone). A rebase that
 * conflicts is aborted and reported. Never pushes. Refused too while the main tree is being built or verified
 * ({@link MainTreeBusy}). A landed tree is recorded {@code landed} in the worktree registry.
 *
 * <p>In the {@link WorktreeLayout#REPOS} layout the libraries are sibling worktrees instead of submodules: each with new
 * commits is rebased and the manifest moved to it in the tree ({@link ReposLanding}), then the library clones are
 * fast-forwarded first and the application last. The tree's library checkouts that are behind the pins of its rebased HEAD
 * are then moved to them, landed or not.
 *
 * <p>Land gate: the caller passes the quoted {@code mvn -o verify} result line, which must pass
 * {@link #claimProblem}, or the reason there is nothing to verify. Either is appended to
 * {@code <worktree.root>/}{@value #CLAIMS_FILE} when the tree lands.
 */
public final class TreeLanding {

    public static final String CLAIMS_FILE = ".land-claims.tsv";
    private static final Pattern COUNT = Pattern.compile("\\b(Failures|Errors):\\s*(\\d+)");

    /** What the caller says was verified: exactly one of the two is to be given. */
    public record Claim(@Nullable String verifyLine, @Nullable String noVerifyReason) {
    }

    /** The places one landing works on. */
    private record Landing(Path main, Path root, Path sandbox, String branch, WorktreeSettings settings, Claim claim) {

        String treeName() {
            return settings.treeName();
        }

        Path tree() {
            return sandbox.resolve(treeName());
        }

        List<LibraryTree> libraries() {
            return LibraryTree.in(main, sandbox, treeName());
        }
    }

    private TreeLanding() {
    }

    /** Lands the tree that holds {@code path} (null: the tree syn runs in). */
    public static int land(Context context, @Nullable Path path, Claim claim) {
        return land(context, path, claim, MainTreeBusy::running);
    }

    /** As {@link #land(Context, Path, Claim)}, with the running Maven processes given by {@code running}. */
    public static int land(Context context, @Nullable Path path, Claim claim,
            Supplier<List<MainTreeBusy.MavenProcess>> running) {
        Path main = Worktrees.mainTree(context);
        WorktreeSettings settings = WorktreeSettings.load(main);
        Path root = Worktrees.root(main);
        Path given = path == null ? context.repoRoot() : path;
        Path sandbox = Worktrees.sandboxOf(given, root);
        if (sandbox == null) {
            context.out().errorln("worktree-land: " + given + " is not a tree under " + root);
            return ExitCodes.FAILURE;
        }
        String notOwned = Worktrees.notOwnedReason(main, sandbox, settings.treeName());
        if (notOwned != null) {
            return refuse(context, sandbox + " left alone: " + notOwned, List.of());
        }
        String claimProblem = claimProblem(claim.verifyLine(), claim.noVerifyReason());
        if (claimProblem != null) {
            return refuse(context, claimProblem, List.of());
        }
        Optional<String> busy = MainTreeBusy.reason(main, running);
        if (busy.isPresent()) {
            return refuse(context, busy.get(), List.of());
        }
        Landing landing = new Landing(main, root, sandbox, settings.branch(), settings, claim);
        return land(context, landing);
    }

    private static int land(Context context, Landing landing) {
        Path main = landing.main();
        Path tree = landing.tree();
        String branch = landing.branch();
        List<String> dirty = new ArrayList<>(Cmd.of("git", "-C", tree.toString(), "status", "--porcelain").capture().lines());
        landing.libraries().forEach(library -> dirty.addAll(library.changes()));
        if (!dirty.isEmpty()) {
            return refuse(context, "the tree has uncommitted changes (commit or discard them)", dirty);
        }
        if (!onBranch(main, branch)) {
            return refuse(context, "the main tree is not on " + branch, List.of());
        }
        if (context.dryRun()) {
            context.out().println("would rebase " + tree + " onto " + branch + " and fast-forward " + main);
            return ExitCodes.OK;
        }
        String conflict = rebaseOntoBranch(main, tree, branch);
        if (conflict != null) {
            return refuse(context, conflict, List.of());
        }
        if (landing.settings().layout() == WorktreeLayout.REPOS) {
            ReposLanding.Plan plan = ReposLanding.prepare(main, tree, landing.libraries(), branch, landing.settings().manifest());
            int exit = plan.problem() == null ? fastForward(context, landing, List.of(), plan.fastForward())
                    : refuse(context, plan.problem(), List.of());
            if (exit == ExitCodes.OK) {
                plan.notes().forEach(context.out()::println);
            }
            ReposLanding.checkOutPins(context, tree, landing.libraries(), landing.settings().manifest());
            return exit;
        }
        List<String> changedSubmodules = new ArrayList<>();
        for (String submodule : Worktrees.submodulePaths(tree)) {
            String pointer = Worktrees.git(tree, "rev-parse", "HEAD:" + submodule);
            if (!pointer.equals(Worktrees.git(main, "rev-parse", branch + ":" + submodule))) {
                String problem = rebaseSubmodule(main, tree, submodule, pointer, branch);
                if (problem != null) {
                    return refuse(context, problem, List.of());
                }
                changedSubmodules.add(submodule);
            }
        }
        return fastForward(context, landing, changedSubmodules, List.of());
    }

    /** Moves the main tree, submodules or library clones first, to the rebased tree. */
    private static int fastForward(Context context, Landing landing, List<String> changedSubmodules, List<LibraryTree> libraries) {
        Path main = landing.main();
        Path tree = landing.tree();
        String branch = landing.branch();
        String head = Worktrees.git(tree, "rev-parse", "HEAD");
        if (Cmd.of("git", "-C", main.toString(), "merge-base", "--is-ancestor", head, branch).capture().ok() && libraries.isEmpty()) {
            recordLanded(landing, head);
            context.out().println("worktree-land: nothing to land, " + tree + " is already on " + branch);
            return ExitCodes.OK;
        }
        Set<String> touched = Cmd.of("git", "-C", tree.toString(), "diff", "--name-only", branch, "HEAD").capture().lines().stream()
                .collect(Collectors.toSet());
        List<String> overlap = Cmd.of("git", "-C", main.toString(), "status", "--porcelain").capture().lines().stream()
                .filter(line -> overlaps(touched, line.substring(3))).toList();
        if (!overlap.isEmpty()) {
            return refuse(context, "the main tree has uncommitted changes in files this landing touches", overlap);
        }
        String unclean = uncleanSubmodule(main, changedSubmodules, branch);
        if (unclean != null) {
            return refuse(context, "the main tree's " + unclean + " is not a clean checkout of " + branch, List.of());
        }
        for (LibraryTree library : libraries) {
            if (!cleanOn(library.main(), branch)) {
                return refuse(context, library.main() + " is not a clean checkout of " + branch, List.of());
            }
        }
        for (LibraryTree library : libraries) {
            Worktrees.git(library.main(), "merge", "-q", "--ff-only", library.head());
        }
        for (String submodule : changedSubmodules) {
            Path mainSubmodule = main.resolve(submodule);
            Worktrees.git(mainSubmodule, "fetch", "-q", tree.resolve(submodule).toString(), "HEAD");
            Worktrees.git(mainSubmodule, "merge", "-q", "--ff-only", "FETCH_HEAD");
        }
        Worktrees.git(main, "merge", "-q", "--ff-only", head);
        if (landing.settings().layout() == WorktreeLayout.SUPERPROJECT) {
            checkOutPointers(main, tree);
        }
        recordLanded(landing, head);
        context.out().println("landed " + head.substring(0, 8) + " on " + branch + " of " + main
                + (changedSubmodules.isEmpty() ? "" : " (submodules: " + String.join(", ", changedSubmodules) + ")")
                + (libraries.isEmpty() ? "" : " (libraries: " + libraries.stream().map(LibraryTree::name).collect(Collectors.joining(", ")) + ")"));
        return ExitCodes.OK;
    }

    private static boolean onBranch(Path repo, String branch) {
        return ("refs/heads/" + branch).equals(Cmd.of("git", "-C", repo.toString(), "symbolic-ref", "-q", "HEAD").capture().stdout().strip());
    }

    /**
     * Rebases the tree onto the branch. Where both sides moved the same submodule pointer the rebase stops on that
     * pointer; the tree's submodule commits are then rebased onto the main tree's submodule branch and the new commit
     * recorded, so the rebase can go on. Any other conflict aborts the rebase. Null when it finished.
     */
    private static @Nullable String rebaseOntoBranch(Path main, Path tree, String branch) {
        Set<String> submodules = Set.copyOf(Worktrees.submodulePaths(tree));
        boolean started = false;
        for (int step = 0; step < 100; step++) {
            Cmd.Result result = Cmd.of("git", "-C", tree.toString(), "rebase", started ? "--continue" : branch)
                    .env("GIT_EDITOR", "true").mergeErr().capture();
            if (result.ok()) {
                return null;
            }
            started = true;
            List<String> unmerged = Cmd.of("git", "-C", tree.toString(), "diff", "--name-only", "--diff-filter=U").capture().lines();
            if (unmerged.isEmpty() || !submodules.containsAll(unmerged)) {
                Cmd.of("git", "-C", tree.toString(), "rebase", "--abort").capture();
                return "rebasing the tree onto " + branch + " conflicts (aborted; resolve it in the tree: git rebase " + branch + ")";
            }
            for (String submodule : unmerged) {
                Path inTree = tree.resolve(submodule);
                String tip = Worktrees.git(main.resolve(submodule), "rev-parse", branch);
                Worktrees.git(inTree, "fetch", "-q", main.resolve(submodule).toString(), branch);
                String ours = Worktrees.git(tree, "rev-parse", "HEAD:" + submodule);
                String applying = Worktrees.git(tree, "rev-parse", "REBASE_HEAD:" + submodule);
                String applyingBase = Worktrees.git(tree, "rev-parse", "REBASE_HEAD~1:" + submodule);
                String newBase = Cmd.of("git", "-C", inTree.toString(), "merge-base", "--is-ancestor", tip, ours).capture().ok() ? ours : tip;
                Worktrees.git(inTree, "checkout", "-q", "--detach", applying);
                if (!Cmd.of("git", "-C", inTree.toString(), "rebase", "--onto", newBase, applyingBase, applying).mergeErr().capture().ok()) {
                    Cmd.of("git", "-C", inTree.toString(), "rebase", "--abort").capture();
                    Cmd.of("git", "-C", tree.toString(), "rebase", "--abort").capture();
                    return submoduleConflict(submodule, branch);
                }
                Worktrees.git(tree, "add", submodule);
            }
        }
        Cmd.of("git", "-C", tree.toString(), "rebase", "--abort").capture();
        return "rebasing the tree onto " + branch + " did not finish (aborted)";
    }

    private static String submoduleConflict(String submodule, String branch) {
        return submodule + ": rebasing onto the main tree's " + branch + " conflicts (aborted; resolve it in the tree's " + submodule + ")";
    }

    /** Rebases the tree's submodule commit onto the main tree's submodule branch and records the result; null when fine. */
    private static @Nullable String rebaseSubmodule(Path main, Path tree, String submodule, String pointer, String branch) {
        Path inTree = tree.resolve(submodule);
        Path inMain = main.resolve(submodule);
        String tip = Worktrees.git(inMain, "rev-parse", branch);
        Worktrees.git(inTree, "fetch", "-q", inMain.toString(), branch);
        Worktrees.git(inTree, "checkout", "-q", "--detach", pointer);
        if (Cmd.of("git", "-C", inTree.toString(), "merge-base", "--is-ancestor", tip, pointer).capture().ok()) {
            return null;
        }
        if (Cmd.of("git", "-C", inTree.toString(), "merge-base", "--is-ancestor", pointer, tip).capture().ok()) {
            return submodule + ": the tree's pointer is behind the main tree's " + branch + "; update the tree's " + submodule + " first";
        }
        if (!Cmd.of("git", "-C", inTree.toString(), "rebase", tip).mergeErr().capture().ok()) {
            Cmd.of("git", "-C", inTree.toString(), "rebase", "--abort").capture();
            return submoduleConflict(submodule, branch);
        }
        Worktrees.git(tree, "add", submodule);
        Worktrees.git(tree, "commit", "-q", "-m", "Land: rebase " + submodule + " pointer onto " + branch);
        return null;
    }

    /** Best effort: puts each tree submodule on the commit the landed HEAD records, from the main tree's copy (no network). */
    private static void checkOutPointers(Path main, Path tree) {
        for (String submodule : Worktrees.submodulePaths(tree)) {
            Path inTree = tree.resolve(submodule);
            Cmd.of("git", "-C", inTree.toString(), "fetch", "-q", main.resolve(submodule).toString()).capture();
            Cmd.of("git", "-C", inTree.toString(), "checkout", "-q", "--detach", Worktrees.git(tree, "rev-parse", "HEAD:" + submodule)).capture();
        }
    }

    /** The first of {@code submodules} whose main-tree checkout is not clean and on {@code branch}, or null. */
    private static @Nullable String uncleanSubmodule(Path main, List<String> submodules, String branch) {
        for (String submodule : submodules) {
            if (!cleanOn(main.resolve(submodule), branch)) {
                return submodule;
            }
        }
        return null;
    }

    private static boolean cleanOn(Path repo, String branch) {
        return onBranch(repo, branch) && Cmd.of("git", "-C", repo.toString(), "status", "--porcelain").capture().lines().isEmpty();
    }

    /**
     * Why the land claim is not acceptable, or null. Exactly one of a verify line and a no-verify reason; the line must say
     * {@code BUILD SUCCESS}, contain neither {@code FAILURE} nor {@code ERROR}, and report no Failures/Errors count above 0.
     */
    public static @Nullable String claimProblem(@Nullable String line, @Nullable String reason) {
        if (line != null && reason != null) {
            return "give either --verify-line or --no-verify-claim, not both";
        }
        if (reason != null) {
            return reason.isBlank() ? "--no-verify-claim needs a reason" : null;
        }
        if (line == null || line.isBlank()) {
            return "no verify claim: pass the quoted `mvn -o verify` result line (--verify-line \"BUILD SUCCESS ...\"),"
                    + " or --no-verify-claim \"<reason>\" for work with no code";
        }
        return lineProblem(line);
    }

    /** Why a quoted verify line does not show a passing verify, or null. */
    private static @Nullable String lineProblem(String line) {
        if (line.contains("FAILURE") || line.contains("ERROR")) {
            return "the verify line reports a failure: " + line;
        }
        if (!line.contains("BUILD SUCCESS")) {
            return "the verify line does not say BUILD SUCCESS: " + line;
        }
        Matcher count = COUNT.matcher(line);
        while (count.find()) {
            if (Long.parseLong(count.group(2)) > 0) {
                return "the verify line reports " + count.group(1) + " above 0: " + line;
            }
        }
        return null;
    }

    /**
     * Marks the tree {@code landed} in the registry, which is what lets a sweep remove it once nothing more happens in it,
     * and appends the land's claim (verify line or no-verify reason) to {@value #CLAIMS_FILE}.
     */
    private static void recordLanded(Landing landing, String head) {
        String verifyLine = landing.claim().verifyLine();
        String kind = verifyLine != null ? "verify-line" : "no-verify-claim";
        String claim = (verifyLine != null ? verifyLine : String.valueOf(landing.claim().noVerifyReason())).replaceAll("[\\t\\r\\n]+", " ");
        String row = String.join("\t", ZonedDateTime.now(ZoneOffset.UTC).toInstant().toString(), String.valueOf(landing.sandbox().getFileName()),
                head, kind, claim) + "\n";
        try {
            Worktrees.locked(landing.root(), () -> {
                WorktreeRegistry.record(landing.root(), landing.sandbox(), landing.treeName(), "landed", head, 0);
                Files.writeString(landing.root().resolve(CLAIMS_FILE), row, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean overlaps(Set<String> touched, String dirtyPath) {
        String file = dirtyPath.contains(" -> ") ? dirtyPath.substring(dirtyPath.indexOf(" -> ") + 4) : dirtyPath;
        return touched.stream().anyMatch(name -> name.equals(file) || file.startsWith(name + "/") || name.startsWith(file + "/"));
    }

    private static int refuse(Context context, String reason, List<String> details) {
        context.out().errorln("worktree-land: REFUSED, " + reason);
        details.forEach(detail -> context.out().errorln("  " + detail));
        return ExitCodes.FAILURE;
    }
}
