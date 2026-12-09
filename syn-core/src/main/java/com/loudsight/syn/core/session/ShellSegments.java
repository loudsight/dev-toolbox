package com.loudsight.syn.core.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a Bash command line into the commands it runs, so a guard can ask "is this command a {@code git add -A}"
 * rather than "does this text mention one": a commit message, a heredoc body or an {@code echo} argument holds the words
 * without running them. Not a shell parser: it knows quotes, backslashes, heredocs and the separators
 * {@code ; & | ( ) `} and newline, which is enough to tell a command from prose.
 */
final class ShellSegments {

    private static final Pattern HEREDOC = Pattern.compile("<<-?\\s*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\\1");
    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=(?:\"[^\"]*\"|'[^']*'|\\S*)\\s+");
    private static final Pattern WRAPPER = Pattern.compile("^(?:sudo|time|exec|command|nohup|env)\\s+");

    /** One command: {@code raw} as written, {@code code} with the inside of every quoted string removed. */
    record Segment(String raw, String code) {
    }

    private ShellSegments() {
    }

    static List<Segment> of(String command) {
        List<Segment> segments = new ArrayList<>();
        split(command, (segment, ignoredPiped) -> segments.add(segment));
        return segments;
    }

    /** The same commands grouped into pipelines: each list is a first stage and the commands its output is piped into. */
    static List<List<Segment>> pipelines(String command) {
        List<List<Segment>> pipelines = new ArrayList<>();
        split(command, (segment, piped) -> {
            if (!piped || pipelines.isEmpty()) {
                pipelines.add(new ArrayList<>());
            }
            pipelines.getLast().add(segment);
        });
        return pipelines;
    }

    /** Hands every command to {@code sink}, with whether its input is piped from the command before. */
    private static void split(String command, BiConsumer<Segment, Boolean> sink) {
        StringBuilder raw = new StringBuilder();
        StringBuilder code = new StringBuilder();
        String text = withoutHeredocBodies(command);
        char quote = 0;
        boolean piped = false;
        int i = 0;
        while (i < text.length()) {
            // a backslash is not a separator, so an escaped character never splits
            if (quote == 0 && separates(text, i)) {
                piped = pipedAfter(text, i, flush(sink, raw, code, piped), piped);
                i += or(text, i) ? 2 : 1;
            } else {
                int taken = escapes(text, i, quote) ? 2 : 1;
                quote = keep(text.substring(i, i + taken), quote, raw, code);
                i += taken;
            }
        }
        flush(sink, raw, code, piped);
    }

    /**
     * Adds one character, or a backslash and the character it escapes, to the command being read, and returns the quote
     * open after it.
     */
    private static char keep(String taken, char open, StringBuilder raw, StringBuilder code) {
        char c = taken.charAt(0);
        boolean escaped = taken.length() > 1;
        raw.append(taken);
        // inside quotes only the closing quote is code
        if (open == 0 || (!escaped && c == open)) {
            code.append(taken);
        }
        return escaped ? open : quoteAfter(open, c);
    }

    /** Whether a backslash here escapes the next character: anywhere but inside single quotes. */
    private static boolean escapes(String text, int i, char quote) {
        return text.charAt(i) == '\\' && i + 1 < text.length() && quote != '\'';
    }

    /** The quote that is open after the unescaped {@code c}, or 0 for none. */
    private static char quoteAfter(char open, char c) {
        if (open == 0) {
            return c == '\'' || c == '"' ? c : 0;
        }
        return c == open ? 0 : open;
    }

    /** Whether {@code ||} starts here. */
    private static boolean or(String text, int i) {
        return text.startsWith("||", i);
    }

    /**
     * Whether the command after the separator at {@code i} reads the pipe: after a single {@code |}, and while only
     * brackets and newlines with no command between them follow it.
     */
    private static boolean pipedAfter(String text, int i, boolean flushed, boolean piped) {
        char c = text.charAt(i);
        if (c == '|') {
            return !or(text, i);
        }
        boolean ends = flushed || c == ';' || (c == '&' && text.charAt(Math.max(i - 1, 0)) != '|');
        return piped && !ends;
    }

    /** An unquoted {@code &} that is part of {@code 2>&1}, {@code &>} or {@code >&} joins; every other separator splits. */
    private static boolean separates(String text, int i) {
        char c = text.charAt(i);
        if (c == '&') {
            boolean redirect = (i > 0 && (text.charAt(i - 1) == '>' || text.charAt(i - 1) == '<'))
                    || (i + 1 < text.length() && text.charAt(i + 1) == '>');
            return !redirect;
        }
        return c == ';' || c == '|' || c == '\n' || c == '(' || c == ')' || c == '`';
    }

    private static boolean flush(BiConsumer<Segment, Boolean> sink, StringBuilder raw, StringBuilder code, boolean piped) {
        String rawText = withoutLeading(raw.toString().strip());
        String codeText = withoutLeading(code.toString().strip());
        if (!rawText.isEmpty()) {
            sink.accept(new Segment(rawText, codeText), piped);
        }
        raw.setLength(0);
        code.setLength(0);
        return !rawText.isEmpty();
    }

    /** {@code text} without the {@code VAR=value} assignments and {@code sudo}-like words that come before the command. */
    private static String withoutLeading(String text) {
        String rest = text;
        while (true) {
            Matcher assignment = ASSIGNMENT.matcher(rest);
            Matcher wrapper = WRAPPER.matcher(rest);
            if (assignment.find()) {
                rest = rest.substring(assignment.end());
            } else if (wrapper.find()) {
                rest = rest.substring(wrapper.end());
            } else {
                return rest;
            }
        }
    }

    private static String withoutHeredocBodies(String command) {
        StringBuilder kept = new StringBuilder();
        String delimiter = "";
        for (String line : command.split("\n", -1)) {
            if (!delimiter.isEmpty()) {
                if (line.strip().equals(delimiter)) {
                    delimiter = "";
                }
                continue;
            }
            kept.append(line).append('\n');
            Matcher heredoc = HEREDOC.matcher(line);
            if (heredoc.find()) {
                delimiter = heredoc.group(2);
            }
        }
        return kept.toString();
    }
}
