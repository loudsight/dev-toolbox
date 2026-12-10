package com.loudsight.syn.core.session;

import com.loudsight.syn.core.session.SearchShape.Op;
import com.loudsight.syn.core.session.SearchShape.Query;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The lookups one Bash call makes, one per pipeline, judged by the pipeline's first program (a filter further down only
 * narrows what was read). {@code cd} and simple variable assignments are followed, so a path is judged where it points;
 * housekeeping such as {@code echo} is left out. A command run over ssh, curl or gh is not a lookup here.
 */
final class ShellLookups {

    /** A raw search or read, a syn lookup, a read of the agent's own output, or a command that looks nothing up. */
    enum Kind {
        SEARCH, SYN, OWN_OUTPUT, OTHER
    }

    /** One pipeline: {@code shape} is set for a search, {@code syn} names the lookup command for a syn lookup. */
    record Step(Kind kind, @Nullable SearchShape shape, String syn) {

        static Step of(Kind kind) {
            return new Step(kind, null, "");
        }
    }

    private static final Pattern COMMENT = Pattern.compile("(?m)^\\s*#.*$");
    private static final Pattern ASSIGNMENT = Pattern.compile("^([A-Za-z_]\\w*)=(.*)$");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{?([A-Za-z_]\\w*)\\}?");
    private static final Pattern TRAILING = Pattern.compile("(/\\.?)+$");
    private static final Set<String> KEYWORDS = Set.of("if", "then", "else", "elif", "do", "while", "until", "!", "{");
    private static final Set<String> NOISE = Set.of("echo", "printf", "true", "false", ":", "set", "source", ".", "done", "fi", "for",
            "sleep", "wait", "local", "unset", "shift", "exit", "return", "break", "continue", "read", "}", "esac", "pwd", "[", "[[",
            "test");
    private static final Set<String> XARGS_VALUE = Set.of("-n", "-I", "-P", "-L", "-s", "-E", "-d");

    private final Map<String, String> variables = new HashMap<>();
    private String directory;

    private ShellLookups(String directory) {
        this.directory = directory;
    }

    /** The pipelines of {@code command}, run from {@code directory}, in order. */
    static List<Step> of(String command, String directory) {
        ShellLookups shell = new ShellLookups(directory);
        List<Step> steps = new ArrayList<>();
        for (List<ShellSegments.Segment> pipeline : ShellSegments.pipelines(COMMENT.matcher(command).replaceAll(""))) {
            Step step = shell.step(pipeline);
            if (step != null) {
                steps.add(step);
            }
        }
        return steps;
    }

    private @Nullable Step step(List<ShellSegments.Segment> pipeline) {
        ShellWords words = ShellWords.of(pipeline.getFirst().raw());
        List<String> all = words.words().stream().dropWhile(KEYWORDS::contains).toList();
        if (all.isEmpty() || housekeeping(all)) {
            return null;
        }
        String program = programName(all.getFirst());
        List<String> args = all.subList(1, all.size());
        if ("syn".equals(program)) {
            return syn(args);
        }
        Query query = ShellArguments.query(program, args, words);
        return query == null ? Step.of(Kind.OTHER) : judge(narrowed(program, query, pipeline));
    }

    /** Whether a command only changes the shell's state or says nothing: an assignment, {@code cd}, {@code echo}. */
    private boolean housekeeping(List<String> command) {
        String first = command.getFirst();
        if ("export".equals(first)) {
            command.subList(1, command.size()).forEach(this::assign);
            return true;
        }
        if (assign(first)) {
            return true;
        }
        String program = programName(first);
        if ("cd".equals(program) && command.size() > 1) {
            directory = resolve(command.getLast());
        }
        return "cd".equals(program) || NOISE.contains(program);
    }

    private static Step syn(List<String> args) {
        String name = args.stream().filter(arg -> !arg.startsWith("-")).findFirst().orElse("");
        return SearchShape.LOOKUPS.contains(name) ? new Step(Kind.SYN, null, name) : Step.of(Kind.OTHER);
    }

    /** A search of {@code query}, unless every path it reads is the agent's own output. */
    private Step judge(Query query) {
        List<String> paths = query.paths().isEmpty() ? List.of(directory) : query.paths().stream().map(this::resolve).toList();
        return classify(new Query(query.op(), query.pattern(), paths, query.globs()));
    }

    /** {@code query}, whose paths are already resolved, as a step. */
    static Step classify(Query query) {
        return !query.paths().isEmpty() && query.paths().stream().allMatch(SearchShape::ownOutput) ? Step.of(Kind.OWN_OUTPUT)
                : new Step(Kind.SEARCH, SearchShape.of(query), "");
    }

    /** {@code cat f | grep x} and {@code find d | xargs grep x} search; {@code find d | grep x} looks for a name. */
    private static Query narrowed(String program, Query query, List<ShellSegments.Segment> pipeline) {
        boolean listing = query.op() == Op.LOCATE || query.op() == Op.LIST;
        for (ShellSegments.Segment stage : pipeline.subList(1, pipeline.size())) {
            ShellWords words = ShellWords.of(stage.raw());
            boolean viaXargs = !words.words().isEmpty() && "xargs".equals(programName(words.words().getFirst()));
            Query grep = laterGrep(words, viaXargs ? commandAfterXargs(words.words()) : 0);
            if (grep == null) {
                continue;
            }
            if (viaXargs ? listing : "cat".equals(program)) {
                return new Query(Op.GREP, grep.pattern(), query.paths(), query.globs());
            }
            if (listing) {
                return new Query(Op.LOCATE, grep.pattern(), query.paths(), query.globs());
            }
        }
        return query;
    }

    /** The grep that starts at word {@code start} of a later pipeline stage, or null when that is something else. */
    private static @Nullable Query laterGrep(ShellWords words, int start) {
        List<String> all = words.words();
        if (start >= all.size()) {
            return null;
        }
        // a placeholder file makes a grep of its input parse as a grep
        List<String> args = new ArrayList<>(all.subList(start + 1, all.size()));
        args.add("-");
        Query found = ShellArguments.query(programName(all.get(start)), args, words);
        return found != null && found.op() == Op.GREP ? found : null;
    }

    private static int commandAfterXargs(List<String> words) {
        int i = 1;
        while (i < words.size() && words.get(i).startsWith("-")) {
            i += XARGS_VALUE.contains(words.get(i)) ? 2 : 1;
        }
        return i;
    }

    private static String programName(String word) {
        return word.substring(word.lastIndexOf('/', word.length() - 2) + 1);
    }

    private boolean assign(String word) {
        Matcher assignment = ASSIGNMENT.matcher(word);
        if (!assignment.matches()) {
            return false;
        }
        variables.put(assignment.group(1), expand(assignment.group(2)));
        return true;
    }

    private String expand(String text) {
        return VARIABLE.matcher(text)
                .replaceAll(found -> Matcher.quoteReplacement(variables.getOrDefault(found.group(1), found.group())));
    }

    /** {@code path} with known variables filled in, under the current directory unless it is absolute or unknown. */
    private String resolve(String path) {
        String expanded = expand(path);
        String joined = expanded.startsWith("/") || expanded.startsWith("~") || expanded.startsWith("$") || directory.isEmpty()
                ? expanded : ".".equals(expanded) ? directory : directory + "/" + expanded;
        String trimmed = TRAILING.matcher(joined).replaceAll("");
        return trimmed.isEmpty() ? joined : trimmed;
    }
}
