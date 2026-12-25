package com.loudsight.syn.core.worktree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTreeBusyTest {

    private static final String LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher";

    @TempDir
    Path temp;

    private Path main;
    private Path library;
    private Path tree;
    private Path scratch;

    @BeforeEach
    void checkouts() throws IOException {
        temp = temp.toRealPath();
        main = temp.resolve("repos/app");
        library = temp.resolve("repos/lib");
        tree = temp.resolve("wt/one/repos/app");
        scratch = temp.resolve("scratch");
        for (Path directory : List.of(main.resolve(".syn"), main.resolve("module"), library, tree.resolve("module"), scratch)) {
            Files.createDirectories(directory);
        }
        Files.writeString(main.resolve(".syn/config.properties"),
                "worktree.root=" + temp.resolve("wt") + "\nworktree.layout=repos\ncoord.plan=plan.md\n");
        Files.writeString(main.resolve(".syn/repos.tsv"), "lib\turl\tabc\n");
        for (Path directory : List.of(main, main.resolve("module"), library, tree, tree.resolve("module"))) {
            pom(directory);
        }
    }

    private static void pom(Path directory, String... modules) throws IOException {
        String listed = Stream.of(modules).map(module -> "<module>" + module + "</module>").collect(Collectors.joining());
        Files.writeString(directory.resolve("pom.xml"), "<project><modules>" + listed + "</modules></project>");
    }

    private Optional<String> reason(@Nullable Path cwd, String... mavenArgs) {
        List<String> args = new ArrayList<>(List.of("-classpath", "x", LAUNCHER));
        args.addAll(List.of(mavenArgs));
        return MainTreeBusy.reason(main, () -> List.of(new MainTreeBusy.MavenProcess(7, args, cwd)));
    }

    @Test
    void aBuildOfTheMainTreeByDirectoryOrPomCounts() {
        assertTrue(reason(main, "verify").orElse("").contains("pid 7"));
        assertTrue(reason(main.resolve("module"), "verify").isPresent());
        assertTrue(reason(scratch, "verify", "-f", main.resolve("pom.xml").toString()).isPresent());
        assertTrue(reason(scratch, "--file=" + main.resolve("module"), "verify").isPresent());
        assertTrue(reason(main, "-f", "module/pom.xml", "verify").isPresent());
        assertTrue(reason(library, "verify").isPresent(), "a library clone is moved by a landing too");
    }

    @Test
    void anAggregatorElsewhereThatLinksOrListsMainModulesCounts() throws IOException {
        Files.createSymbolicLink(scratch.resolve("app"), main);
        pom(scratch, "app/module");
        assertTrue(reason(main, "verify", "-f", scratch.resolve("pom.xml").toString()).isPresent());
        pom(scratch, "../repos/lib");
        assertTrue(reason(scratch, "verify").isPresent());
    }

    @Test
    void aWorkerTreeBuildOrOneElsewhereDoesNotCount() throws IOException {
        assertEquals(Optional.empty(), reason(tree, "verify"));
        assertEquals(Optional.empty(), reason(main, "verify", "-f", tree.resolve("pom.xml").toString()),
                "started from the main tree, building a worker tree");
        Files.createSymbolicLink(scratch.resolve("app"), tree);
        pom(scratch, "app", "app/module");
        assertEquals(Optional.empty(), reason(scratch, "verify"));
        assertEquals(Optional.empty(), reason(temp, "-fae", "verify"));
        assertEquals(Optional.empty(), MainTreeBusy.reason(main, List::of));
    }

    @Test
    void aLiveProcessWhoseDirectoryIsUnknownCounts() {
        assertTrue(reason(null, "verify").isPresent());
    }

    private Optional<String> planned(String... rows) throws IOException {
        Files.writeString(main.resolve("plan.md"),
                "| id | status | modules | blocked-by |\n|---|---|---|---|\n" + String.join("\n", rows) + "\n");
        return MainTreeBusy.reason(main, List::of);
    }

    @Test
    void aVerifyingRowOfTheMainTreeCounts() throws IOException {
        String why = planned("| T-A | done-unlanded | module | - |", "| T-B | verifying | `module`,build | - |")
                .orElse("");
        assertTrue(why.contains("T-B") && !why.contains("T-A"), why);
    }

    @Test
    void aVerifyingRowThatWaitsOrIsVerifiedElsewhereDoesNotCount() throws IOException {
        Files.createSymbolicLink(main.resolve("kb"), scratch);
        assertEquals(Optional.empty(), planned("| T-WAIT | verifying | module | after T-LIB |",
                "| T-LIB | verifying | ../lib | - |", "| T-KB | verifying | ../lib,kb | - |",
                "| T-NONE | verifying | - | - |"));
    }

    @Test
    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "runs this JVM's own java on a file the test wrote")
    void findsARealProcessWithItsArgumentsAndDirectory() throws Exception {
        Path source = scratch.resolve("Sleep.java");
        Files.writeString(source, "class Sleep { public static void main(String[] a) throws Exception {"
                + " System.out.println(\"up\"); Thread.sleep(60000); } }");
        Process process = new ProcessBuilder()
                .command(List.of(ProcessHandle.current().info().command().orElse("java"), source.toString(), LAUNCHER,
                        "-f", "pom.xml"))
                .directory(main.toFile()).start();
        try {
            assertEquals('u', process.getInputStream().read());
            MainTreeBusy.MavenProcess found = MainTreeBusy.running().stream()
                    .filter(candidate -> candidate.pid() == process.pid()).findFirst().orElseThrow();
            assertEquals(main, found.cwd());
            assertTrue(found.args().contains("pom.xml"), found.args().toString());
            assertTrue(MainTreeBusy.reason(main, () -> List.of(found)).isPresent());
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }
}
