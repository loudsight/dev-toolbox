package com.loudsight.syn.core.worktree;

import com.loudsight.syn.core.coord.RowStatus;
import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.EntryRow;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Whether the main tree is being built or verified, so that nothing may be landed on it. Decided from what is true at
 * the moment of asking: a plan row whose status is {@value #VERIFYING}, with nothing in its blocked-by cell and a module
 * that is a path inside the main tree (else it waits, or is verified elsewhere), or a live Maven process building the main tree
 * or one of its library clones. A Maven process is judged by its {@code -f} pom (else its working directory) and every
 * module that pom reaches, symlinks resolved, so an aggregator elsewhere that lists or links main-tree modules counts
 * and a build of a tree under the worktree root does not.
 *
 * <p>Not seen: the time between two builds of one verification (a {@value #VERIFYING} row as above covers it, one that
 * names only library clones does not), builds that
 * are not a Maven JVM (an IDE's compiler, mvnd), and processes of another user.
 */
public final class MainTreeBusy {

    /** The row status that says the main tree is being verified. */
    public static final String VERIFYING = RowStatus.VERIFYING.word();

    private static final Set<String> MAVEN_MAINS = Set.of("org.codehaus.plexus.classworlds.launcher.Launcher",
            "org.apache.maven.wrapper.MavenWrapperMain");
    private static final String FILE_EQUALS = "--file=";

    /**
     * A running Maven JVM: its command-line arguments and its working directory, null when that could not be read.
     */
    public record MavenProcess(long pid, List<String> args, @Nullable Path cwd) {

        public MavenProcess {
            args = List.copyOf(args);
        }
    }

    private MainTreeBusy() {
    }

    /** Why nothing may be landed on {@code main} now, in one line; empty when it is free. */
    public static Optional<String> reason(Path main, Supplier<List<MavenProcess>> running) {
        return verifyingRows(main).or(() -> build(main, running.get()));
    }

    /** The Maven JVMs this user is running. */
    public static List<MavenProcess> running() {
        return ProcessHandle.allProcesses().flatMap(process -> maven(process).stream()).toList();
    }

    private static Optional<MavenProcess> maven(ProcessHandle process) {
        List<String> args = process.info().arguments().map(Arrays::asList).orElse(List.of());
        if (args.stream().noneMatch(MAVEN_MAINS::contains)) {
            return Optional.empty();
        }
        Path cwd = cwd(process.pid());
        return process.isAlive() ? Optional.of(new MavenProcess(process.pid(), args, cwd)) : Optional.empty();
    }

    private static @Nullable Path cwd(long pid) {
        Path proc = Path.of("/proc", Long.toString(pid), "cwd");
        if (Files.isSymbolicLink(proc)) {
            try {
                return Files.readSymbolicLink(proc);
            } catch (IOException e) {
                return null;
            }
        }
        return Cmd.of("lsof", "-a", "-p", Long.toString(pid), "-d", "cwd", "-Fn").discardErr().capture().lines().stream()
                .filter(line -> line.startsWith("n")).map(line -> Path.of(line.substring(1))).findFirst().orElse(null);
    }

    private static Optional<String> verifyingRows(Path main) {
        Path file = main.resolve(CoordSettings.of(SynConfig.load(main)::get).plan());
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        CoordPlan plan;
        try {
            plan = CoordPlan.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> ids = plan.table().map(table -> table.rows().stream().map(row -> EntryRow.of(table, row))
                .filter(row -> VERIFYING.equals(row.status()) && row.blockedBy().isEmpty() && inTree(main, row.modules()))
                .map(EntryRow::id).toList()).orElse(List.of());
        return ids.isEmpty() ? Optional.empty()
                : Optional.of("the main tree is being verified: " + String.join(", ", ids) + " has status "
                        + VERIFYING + " (when its verification ends, set it with coord-set-cell or close the row)");
    }

    /** Whether a module of the comma-separated cell is a path in the main tree itself; a symlink out of it is not. */
    private static boolean inTree(Path main, String modules) {
        Path tree = real(main);
        return Arrays.stream(modules.replace("`", "").split(",")).map(String::strip).filter(module -> !module.isEmpty())
                .map(main::resolve).anyMatch(path -> Files.exists(path) && real(path).startsWith(tree));
    }

    private static Optional<String> build(Path main, List<MavenProcess> running) {
        if (running.isEmpty()) {
            return Optional.empty();
        }
        List<Path> roots = mainCheckouts(main);
        Path worktrees = real(Worktrees.root(main));
        for (MavenProcess process : running) {
            Optional<String> built = built(process, roots, worktrees);
            if (built.isPresent()) {
                return Optional.of("Maven is building the main tree (pid " + process.pid() + ", " + built.get()
                        + "); wait for it to end");
            }
        }
        return Optional.empty();
    }

    /** The main tree and, in the repos layout, the library clones beside it: everything a landing moves. */
    private static List<Path> mainCheckouts(Path main) {
        List<Path> roots = new ArrayList<>(List.of(real(main)));
        WorktreeSettings settings = WorktreeSettings.load(main);
        Path manifest = main.resolve(settings.manifest());
        if (settings.layout() == WorktreeLayout.REPOS && Files.isRegularFile(manifest)) {
            try {
                RepoManifest.parse(Files.readString(manifest, StandardCharsets.UTF_8)).keySet()
                        .forEach(name -> roots.add(real(main.resolveSibling(name))));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return roots;
    }

    /** What of the main tree the process builds, as text for the message; empty when nothing. */
    private static Optional<String> built(MavenProcess process, List<Path> roots, Path worktrees) {
        String file = pomArgument(process.args());
        Path cwd = process.cwd();
        if (file != null && Path.of(file).isAbsolute()) {
            return reaches(Path.of(file), roots, worktrees, new HashSet<>()) ? Optional.of(file) : Optional.empty();
        }
        if (cwd == null) {
            return Optional.of("its working directory cannot be read");
        }
        Path pom = cwd.resolve(file == null ? "pom.xml" : file);
        boolean main = (file == null && inMain(real(cwd), roots, worktrees))
                || reaches(pom, roots, worktrees, new HashSet<>());
        return main ? Optional.of(pom.normalize().toString()) : Optional.empty();
    }

    private static @Nullable String pomArgument(List<String> args) {
        int start = 0;
        while (start < args.size() && !MAVEN_MAINS.contains(args.get(start))) {
            start++;
        }
        for (int i = start + 1; i < args.size(); i++) {
            String arg = args.get(i);
            if (("-f".equals(arg) || "--file".equals(arg)) && i + 1 < args.size()) {
                return args.get(i + 1);
            }
            if (arg.startsWith(FILE_EQUALS)) {
                return arg.substring(FILE_EQUALS.length());
            }
        }
        return null;
    }

    /** Whether the pom (a file or its directory) or any module it reaches lies in a main checkout. */
    private static boolean reaches(Path given, List<Path> roots, Path worktrees, Set<Path> seen) {
        Path path = real(given);
        Path pom = Files.isDirectory(path) ? real(path.resolve("pom.xml")) : path;
        if (inMain(path, roots, worktrees) || inMain(pom, roots, worktrees)) {
            return true;
        }
        if (!seen.add(pom) || !Files.isRegularFile(pom)) {
            return false;
        }
        Path directory = Objects.requireNonNull(given.toAbsolutePath().getParent());
        Path base = Files.isDirectory(given) ? given : directory;
        return modules(pom).stream().anyMatch(module -> reaches(base.resolve(module), roots, worktrees, seen));
    }

    private static boolean inMain(Path path, List<Path> roots, Path worktrees) {
        return !path.startsWith(worktrees) && roots.stream().anyMatch(path::startsWith);
    }

    /** The {@code <module>} entries of a pom, profiles included; none when it cannot be parsed. */
    private static List<String> modules(Path pom) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            NodeList found = factory.newDocumentBuilder().parse(pom.toFile()).getElementsByTagName("module");
            List<String> modules = new ArrayList<>();
            for (int i = 0; i < found.getLength(); i++) {
                if (found.item(i).getParentNode() instanceof Element parent && "modules".equals(parent.getTagName())) {
                    modules.add(found.item(i).getTextContent().strip());
                }
            }
            return List.copyOf(modules);
        } catch (ParserConfigurationException | SAXException | IOException e) {
            return List.of();
        }
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }
}
