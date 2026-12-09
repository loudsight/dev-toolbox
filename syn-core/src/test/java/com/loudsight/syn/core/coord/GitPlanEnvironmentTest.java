package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The pushed check follows the branch the settings name, not a fixed {@code master}. */
class GitPlanEnvironmentTest {

    private static String git(Path repo, String... args) {
        String[] command = new String[args.length + 7];
        command[0] = "git";
        command[1] = "-C";
        command[2] = repo.toString();
        command[3] = "-c";
        command[4] = "user.name=test";
        command[5] = "-c";
        command[6] = "user.email=test@example.invalid";
        System.arraycopy(args, 0, command, 7, args.length);
        Cmd.Result result = Cmd.of(command).discardErr().capture();
        assertTrue(result.ok(), String.join(" ", args));
        return result.stdout().strip();
    }

    @Test
    void aRepoLandingOnMainCountsOriginMainAsPushedAndOriginMasterAsNothing(@TempDir Path root) throws IOException {
        Path repo = Files.createDirectory(root.resolve("repo"));
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("a.txt"), "a");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "one");
        String pushed = git(repo, "rev-parse", "HEAD");
        git(repo, "update-ref", "refs/remotes/origin/main", pushed);
        Files.writeString(repo.resolve("b.txt"), "b");
        git(repo, "add", "b.txt");
        git(repo, "commit", "-q", "-m", "two");
        String local = git(repo, "rev-parse", "HEAD");

        GitPlanEnvironment onMain = new GitPlanEnvironment(repo, root, "main");
        assertTrue(onMain.hasRepo());
        assertTrue(onMain.hasOrigin());
        assertTrue(onMain.onOrigin(pushed));
        assertFalse(onMain.onOrigin(local));
        assertTrue(onMain.commitExists(local));
        assertTrue(onMain.treeExists("repo"));

        GitPlanEnvironment defaultBranch = new GitPlanEnvironment(repo, root);
        assertFalse(defaultBranch.hasOrigin(), "origin/master does not exist in this repo");
        assertEquals(CoordSettings.defaults().branch(), "master");
    }
}
