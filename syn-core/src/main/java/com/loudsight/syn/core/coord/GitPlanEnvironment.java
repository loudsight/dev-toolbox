package com.loudsight.syn.core.coord;

import com.loudsight.scriptkit.Cmd;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * {@link CoordPlanLint.Environment} over a real git repo (read-only git calls) and the file system. The pushed check
 * looks at {@code refs/remotes/origin/<branch>}, the branch work lands on ({@link CoordSettings#branch()}).
 */
public final class GitPlanEnvironment implements CoordPlanLint.Environment {

    private final Path repo;
    private final Path treeBase;
    private final String originBranch;
    private final boolean hasRepo;
    private final boolean hasOrigin;

    /** As below, for a repo whose work lands on {@code master}. */
    public GitPlanEnvironment(Path repo, Path treeBase) {
        this(repo, treeBase, "master");
    }

    /**
     * {@code repo} is where shas are looked up; relative tree paths resolve against {@code treeBase}; {@code branch}
     * is the branch whose {@code origin/} ref counts as pushed.
     */
    public GitPlanEnvironment(Path repo, Path treeBase, String branch) {
        this.repo = repo;
        this.treeBase = treeBase;
        this.originBranch = "refs/remotes/origin/" + branch;
        this.hasRepo = Files.isDirectory(repo) && git("rev-parse", "--git-dir").ok();
        this.hasOrigin = hasRepo && git("rev-parse", "--verify", "-q", originBranch).ok();
    }

    @Override
    public boolean hasRepo() {
        return hasRepo;
    }

    @Override
    public boolean hasOrigin() {
        return hasOrigin;
    }

    @Override
    public boolean onOrigin(String sha) {
        return git("merge-base", "--is-ancestor", sha, originBranch).ok();
    }

    @Override
    public boolean commitExists(String sha) {
        Cmd.Result result = git("cat-file", "-t", sha);
        return result.ok() && "commit".equals(result.stdout().strip());
    }

    @Override
    public boolean treeExists(String tree) {
        try {
            return Files.isDirectory(treeBase.resolve(tree));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private Cmd.Result git(String... args) {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = repo.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        return Cmd.of(command).discardErr().capture();
    }
}
