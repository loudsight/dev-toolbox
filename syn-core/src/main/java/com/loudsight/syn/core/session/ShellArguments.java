package com.loudsight.syn.core.session;

import com.loudsight.syn.core.session.SearchShape.Op;
import com.loudsight.syn.core.session.SearchShape.Query;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Reads one command of a Bash line as a lookup: what grep, find, ls, git, a file reader or a jar tool was asked to
 * search or show. It knows the flags of these programs that take a value. Paths are returned as written.
 */
final class ShellArguments {

    private static final Pattern NUMBER = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern REVISION = Pattern.compile("^(origin/|upstream/|refs/|HEAD)[^:]*$");
    private static final Pattern EXTENSION = Pattern.compile("\\.[A-Za-z]{1,8}$");
    private static final Pattern CONTENT_SEARCH = Pattern.compile("^(-S|-G|-L|--grep|--follow)");
    private static final Pattern JAR_LISTING = Pattern.compile("-?[a-z]*t[a-z]*");
    private static final Pattern UNZIP_LISTING = Pattern.compile("-[a-zA-Z]*[lpZ][a-zA-Z]*");
    private static final Set<String> GREP_PROGRAMS = Set.of("grep", "egrep", "fgrep");
    private static final Set<String> READERS = Set.of("cat", "head", "tail", "sed", "awk");
    private static final String GREP_VALUE_FLAGS = "efABCmdD";
    private static final String RG_VALUE_FLAGS = "efABCmgtTMjE";
    private static final Set<String> GREP_LONG_VALUE = Set.of("--include", "--glob", "--type", "--regexp", "--exclude",
            "--exclude-dir", "--max-count", "--context", "--after-context", "--before-context", "--file", "--type-not",
            "--max-depth", "--max-columns", "--sort");
    private static final Set<String> FIND_NAME = Set.of("-name", "-iname", "-path", "-ipath", "-regex");
    private static final Set<String> FIND_LEADING = Set.of("-L", "-H", "-P");
    private static final Set<String> EXEC_ENDINGS = Set.of("{}", "+", ";");
    private static final Set<String> GIT_VALUE_FLAGS = Set.of("-C", "-c", "--git-dir", "--work-tree");

    /** Options and operands of a grep, as it reads them. */
    private static final class Grep {
        final List<String> operands = new ArrayList<>();
        final List<String> patterns = new ArrayList<>();
        final List<String> globs = new ArrayList<>();
        boolean recursive;
    }

    private ShellArguments() {
    }

    /**
     * What {@code program} was asked to look up, or null when this is not a lookup: another program, a write, or a filter
     * of its standard input.
     */
    static @Nullable Query query(String program, List<String> args, ShellWords words) {
        if (GREP_PROGRAMS.contains(program)) {
            return grep(args, false, words);
        }
        if (READERS.contains(program)) {
            return reader(program, args, words);
        }
        return switch (program) {
            case "rg" -> grep(args, true, words);
            case "git" -> git(args, words);
            case "find" -> find(args);
            case "ls", "tree" -> new Query(Op.LIST, "", nonFlags(args), List.of());
            default -> archive(program, args);
        };
    }

    private static @Nullable Query reader(String program, List<String> args, ShellWords words) {
        return switch (program) {
            case "cat" -> words.writes() ? null : read(operands(args, Set.of()), words);
            case "sed" -> sed(args, words);
            case "awk" -> awk(args, words);
            default -> read(operands(args, Set.of("-n", "-c")), words);
        };
    }

    /** A listing of what a jar or class holds. */
    private static @Nullable Query archive(String program, List<String> args) {
        return switch (program) {
            case "javap", "zipinfo" -> jar(args);
            case "jar" -> listsEntries(args) ? jar(args.subList(1, args.size())) : null;
            case "unzip" -> args.stream().anyMatch(arg -> UNZIP_LISTING.matcher(arg).matches()) ? jar(args) : null;
            default -> null;
        };
    }

    private static boolean listsEntries(List<String> args) {
        return !args.isEmpty() && (JAR_LISTING.matcher(args.getFirst()).matches() || args.contains("--list"));
    }

    private static Query jar(List<String> args) {
        return new Query(Op.JAR, "", nonFlags(args), List.of());
    }

    private static List<String> nonFlags(List<String> args) {
        return args.stream().filter(arg -> !arg.startsWith("-")).toList();
    }

    /** The operands, skipping flags, the values of {@code valueFlags} and bare numbers. */
    private static List<String> operands(List<String> args, Set<String> valueFlags) {
        List<String> found = new ArrayList<>();
        Iterator<String> rest = args.iterator();
        while (rest.hasNext()) {
            String arg = rest.next();
            if (valueFlags.contains(arg) && rest.hasNext()) {
                rest.next();
            } else if (!arg.startsWith("-") && !NUMBER.matcher(arg).matches()) {
                found.add(arg);
            }
        }
        return found;
    }

    private static @Nullable Query read(List<String> files, ShellWords words) {
        List<String> paths = new ArrayList<>(files);
        paths.addAll(words.inputs());
        return paths.isEmpty() || words.heredoc() || words.hereString() ? null : new Query(Op.READ, "", paths, List.of());
    }

    private static @Nullable Query sed(List<String> args, ShellWords words) {
        if (args.stream().anyMatch(arg -> arg.startsWith("-i") || arg.startsWith("--in-place"))) {
            return null;
        }
        List<String> operands = operands(args, Set.of("-e", "-f"));
        boolean scriptFlag = args.contains("-e") || args.contains("-f");
        return read(scriptFlag || operands.isEmpty() ? operands : operands.subList(1, operands.size()), words);
    }

    private static @Nullable Query awk(List<String> args, ShellWords words) {
        List<String> operands = operands(args, Set.of("-F", "-v", "-f"));
        return read(args.contains("-f") || operands.isEmpty() ? operands : operands.subList(1, operands.size()), words);
    }

    /** A grep or, when {@code rg}, a ripgrep, which is always recursive. */
    private static @Nullable Query grep(List<String> args, boolean rg, ShellWords words) {
        Grep grep = options(args, rg ? RG_VALUE_FLAGS : GREP_VALUE_FLAGS);
        if (grep.patterns.isEmpty() && !grep.operands.isEmpty()) {
            grep.patterns.add(grep.operands.removeFirst());
        }
        grep.operands.addAll(words.inputs());
        boolean searchesTheTree = (rg || grep.recursive) && !words.hereString() && !words.heredoc();
        if (grep.patterns.isEmpty() || (grep.operands.isEmpty() && !searchesTheTree)) {
            return null;
        }
        return new Query(Op.GREP, String.join("|", grep.patterns), grep.operands, grep.globs);
    }

    private static Grep options(List<String> args, String valueFlags) {
        Grep grep = new Grep();
        Iterator<String> rest = args.iterator();
        boolean flags = true;
        while (rest.hasNext()) {
            String arg = rest.next();
            if (flags && "--".equals(arg)) {
                flags = false;
            } else if (flags && arg.startsWith("--")) {
                longFlag(grep, arg, rest);
            } else if (flags && arg.length() > 1 && arg.startsWith("-")) {
                shortFlags(grep, arg, valueFlags, rest);
            } else {
                grep.operands.add(arg);
            }
        }
        return grep;
    }

    private static void longFlag(Grep grep, String arg, Iterator<String> rest) {
        int equals = arg.indexOf('=');
        if (equals >= 0) {
            longOption(grep, arg.substring(0, equals), arg.substring(equals + 1));
        } else {
            longOption(grep, arg, GREP_LONG_VALUE.contains(arg) ? next(rest) : "");
        }
    }

    private static void longOption(Grep grep, String name, String value) {
        switch (name) {
            case "--include", "--glob" -> grep.globs.add(value);
            case "--type" -> grep.globs.add("*." + value);
            case "--regexp" -> grep.patterns.add(value);
            case "--recursive", "--dereference-recursive" -> {
                grep.recursive = true;
            }
            default -> {
                // every other long option only changes how results are shown
            }
        }
    }

    private static void shortFlags(Grep grep, String arg, String valueFlags, Iterator<String> rest) {
        for (int i = 1; i < arg.length(); i++) {
            char flag = arg.charAt(i);
            if (valueFlags.indexOf(flag) >= 0) {
                valueFlag(grep, flag, i + 1 < arg.length() ? arg.substring(i + 1) : next(rest));
                return;
            }
            grep.recursive |= flag == 'r' || flag == 'R';
        }
    }

    private static void valueFlag(Grep grep, char flag, String value) {
        switch (flag) {
            case 'e' -> grep.patterns.add(value);
            case 'g' -> grep.globs.add(value);
            case 't' -> grep.globs.add("*." + value);
            default -> {
                // a count or a file of patterns
            }
        }
    }

    private static String next(Iterator<String> rest) {
        return rest.hasNext() ? rest.next() : "";
    }

    private static @Nullable Query find(List<String> args) {
        if (args.contains("-delete")) {
            return null;
        }
        // the starting points come before the first expression
        List<String> paths = args.stream().filter(arg -> !FIND_LEADING.contains(arg))
                .takeWhile(arg -> !arg.startsWith("-") && !arg.startsWith("!") && !"(".equals(arg)).toList();
        List<String> names = new ArrayList<>();
        for (int i = 0; i + 1 < args.size(); i++) {
            if (FIND_NAME.contains(args.get(i))) {
                names.add(args.get(i + 1));
            } else if (args.get(i).startsWith("-exec") && GREP_PROGRAMS.contains(args.get(i + 1))) {
                return findGrep(args.subList(i + 2, args.size()), paths, names);
            }
        }
        return new Query(Op.LOCATE, "", paths, names);
    }

    /** {@code find ... -exec grep}: a search of the files found. */
    private static Query findGrep(List<String> args, List<String> paths, List<String> names) {
        Grep grep = options(args.stream().filter(arg -> !EXEC_ENDINGS.contains(arg)).toList(), GREP_VALUE_FLAGS);
        List<String> patterns = grep.patterns.isEmpty() ? grep.operands.stream().limit(1).toList() : grep.patterns;
        return new Query(Op.GREP, String.join("|", patterns), paths, names);
    }

    private static @Nullable Query git(List<String> args, ShellWords words) {
        int at = 0;
        String directory = "";
        while (at < args.size() && args.get(at).startsWith("-")) {
            boolean valued = GIT_VALUE_FLAGS.contains(args.get(at)) && at + 1 < args.size();
            if (valued && "-C".equals(args.get(at))) {
                directory = args.get(at + 1);
            }
            at += valued ? 2 : 1;
        }
        if (at >= args.size()) {
            return null;
        }
        Query found = gitCommand(args.get(at), args.subList(at + 1, args.size()), words);
        return found == null || directory.isEmpty() ? found : within(directory, found);
    }

    private static @Nullable Query gitCommand(String command, List<String> rest, ShellWords words) {
        return switch (command) {
            case "grep" -> grep(rest, true, words);
            case "ls-files" -> new Query(Op.LOCATE, "", nonFlags(rest), List.of());
            case "blame" -> new Query(Op.HISTORY, "", nonFlags(rest), List.of());
            case "log", "show" -> history(rest);
            default -> null;
        };
    }

    /** {@code query} of a {@code git -C directory} command: its paths are under that directory. */
    private static Query within(String directory, Query query) {
        List<String> paths = query.paths().isEmpty() ? List.of(directory)
                : query.paths().stream().map(path -> path.startsWith("/") ? path : directory + "/" + path).toList();
        return new Query(query.op(), query.pattern(), paths, query.globs());
    }

    /** {@code git log} or {@code show} counts only when it asks about a path or searches content. */
    private static @Nullable Query history(List<String> args) {
        int separator = args.indexOf("--");
        List<String> options = separator < 0 ? args : args.subList(0, separator);
        List<String> paths = new ArrayList<>(separator < 0 ? List.of() : args.subList(separator + 1, args.size()));
        options.stream().map(ShellArguments::historyPath).filter(path -> !path.isEmpty()).forEach(paths::add);
        boolean searches = options.stream().anyMatch(arg -> CONTENT_SEARCH.matcher(arg).find());
        return searches || !paths.isEmpty() ? new Query(Op.HISTORY, "", paths, List.of()) : null;
    }

    /** The path a {@code git log} or {@code show} argument names ({@code rev:path} too), or empty for anything else. */
    private static String historyPath(String arg) {
        if (arg.startsWith("-") || arg.contains("..") || arg.contains(" ") || arg.contains("%") || REVISION.matcher(arg).matches()) {
            return "";
        }
        int colon = arg.indexOf(':');
        if (colon > 0) {
            return arg.substring(colon + 1);
        }
        return arg.contains("/") || EXTENSION.matcher(arg).find() ? arg : "";
    }
}
