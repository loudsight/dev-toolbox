package com.loudsight.syn.core.worktree;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.ConsoleOutput;
import com.loudsight.syn.core.SynContext;
import com.loudsight.syn.spi.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/** Temp git repos on branch {@code main} sharing one worktree root, and a way to run an operation over them. */
final class WorktreeFixture {

    /** What an operation returned and printed. */
    record Result(int exit, String stdout, String stderr) {
    }

    final Path temp;
    final Path root;

    WorktreeFixture(Path temp) throws IOException {
        this.temp = temp.toRealPath();
        this.root = this.temp.resolve("code/wt");
    }

    static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t",
                "-c", "protocol.file.allow=always"));
        command.addAll(List.of(args));
        return Cmd.of(command).capture().orThrow();
    }

    static void identity(Path repo) {
        git(repo, "config", "user.name", "t");
        git(repo, "config", "user.email", "t@t");
    }

    static void commitFile(Path repo, String file, String content) throws IOException {
        Path target = repo.resolve(file);
        Files.createDirectories(Worktrees.parent(target));
        Files.writeString(target, content);
        git(repo, "add", "-f", file);
        git(repo, "commit", "-q", "-m", "add " + file);
    }

    /** A repository {@code code/<name>} whose settings point at the shared root. */
    Path repository(String name) throws IOException {
        Path repo = Files.createDirectories(temp.resolve("code/" + name));
        Files.createDirectories(repo.resolve(".syn"));
        Files.writeString(repo.resolve(".syn/config.properties"), "worktree.branch=main\nworktree.archive=" + temp.resolve("archive")
                + "\nworktree.sweep.transcripts=" + temp.resolve("projects") + "\nworktree.sweep.idle-hours=1\n");
        git(repo, "init", "-q", "-b", "main");
        identity(repo);
        git(repo, "add", ".");
        git(repo, "commit", "-q", "-m", name);
        return repo;
    }

    /** Adds a submodule {@code lib}, on branch {@code main}, to {@code repo}. */
    void addSubmodule(Path repo) throws IOException {
        Path library = Files.createDirectories(temp.resolve("library"));
        git(library, "init", "-q", "-b", "main");
        commitFile(library, "lib.txt", "lib");
        git(repo, "submodule", "add", "-q", library.toString(), "lib");
        git(repo, "commit", "-q", "-m", "add lib");
        identity(repo.resolve("lib"));
    }

    static Result run(Path repo, ToIntFunction<Context> operation) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream stdout = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream stderr = new PrintStream(err, true, StandardCharsets.UTF_8);
        int exit = operation.applyAsInt(new SynContext(repo, false, false, new ConsoleOutput(false, stdout, stderr)));
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** Creates the tree {@code name} of {@code repo}, with identities where operations will commit. */
    Path newTree(Path repo, String name) {
        Result created = run(repo, context -> TreeCreation.create(context, name, null));
        assertEquals(0, created.exit(), created.stderr());
        Path tree = root.resolve(name).resolve(String.valueOf(repo.getFileName()));
        if (Files.exists(tree.resolve("lib/.git"))) {
            identity(tree.resolve("lib"));
        }
        return tree;
    }
}
