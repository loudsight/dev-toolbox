package com.loudsight.syn.core.session;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One command's words, quotes removed, with its redirections taken out and summarised: the files read by {@code <},
 * whether it takes a here-document or here-string, and whether its output goes into a file. It knows quotes,
 * backslashes and redirections, which is enough to tell a pattern from a path; it expands nothing.
 */
record ShellWords(List<String> words, List<String> inputs, boolean heredoc, boolean hereString, boolean writes) {

    private static final Pattern REDIRECT = Pattern.compile("^(\\d*|&)(>>?|<<<|<<-?|<)(.*)$");
    private static final String ESCAPABLE_IN_QUOTES = "\"\\$`";

    /** A word and whether any of it was quoted: a quoted {@code >} is text, not a redirection. */
    private record Token(String text, boolean quoted) {
    }

    /** A redirection: its descriptor, operator and what it names. */
    private record Redirect(String descriptor, String operator, String target) {

        boolean writesAFile() {
            return operator.startsWith(">") && !"2".equals(descriptor) && !target.startsWith("&") && !"/dev/null".equals(target);
        }
    }

    static ShellWords of(String command) {
        List<String> words = new ArrayList<>();
        List<Redirect> redirects = new ArrayList<>();
        Iterator<Token> tokens = new Tokenizer(command).tokens().iterator();
        while (tokens.hasNext()) {
            Token token = tokens.next();
            Matcher redirect = REDIRECT.matcher(token.text());
            if (!token.quoted() && redirect.matches()) {
                String target = redirect.group(3).isEmpty() && tokens.hasNext() ? tokens.next().text() : redirect.group(3);
                redirects.add(new Redirect(redirect.group(1), redirect.group(2), target));
            } else if (!"$".equals(token.text())) {
                // a lone dollar is what is left of a command substitution
                words.add(token.text());
            }
        }
        return new ShellWords(words,
                redirects.stream().filter(redirect -> "<".equals(redirect.operator())).map(Redirect::target).toList(),
                redirects.stream().anyMatch(redirect -> redirect.operator().startsWith("<<") && !"<<<".equals(redirect.operator())),
                redirects.stream().anyMatch(redirect -> "<<<".equals(redirect.operator())),
                redirects.stream().anyMatch(Redirect::writesAFile));
    }

    /** Splits a command at unquoted white space, removing quotes and escapes. */
    private static final class Tokenizer {
        private final String command;
        private final List<Token> found = new ArrayList<>();
        private boolean quoted;
        private char quote;
        private int next;

        Tokenizer(String command) {
            this.command = command;
        }

        List<Token> tokens() {
            StringBuilder word = new StringBuilder();
            while (next < command.length()) {
                char c = take();
                if (quote == 0) {
                    unquoted(c, word);
                } else {
                    inQuotes(c, word);
                }
            }
            end(word);
            return found;
        }

        private char take() {
            char c = command.charAt(next);
            next++;
            return c;
        }

        private void unquoted(char c, StringBuilder word) {
            if (c == '\'' || c == '"') {
                quote = c;
                quoted = true;
            } else if (c == '\\' && next < command.length()) {
                char escaped = take();
                if (escaped != '\n') {
                    word.append(escaped);
                }
            } else if (Character.isWhitespace(c)) {
                end(word);
            } else {
                word.append(c);
            }
        }

        private void inQuotes(char c, StringBuilder word) {
            if (c == quote) {
                quote = 0;
            } else if (c == '\\' && quote == '"' && next < command.length()
                    && ESCAPABLE_IN_QUOTES.indexOf(command.charAt(next)) >= 0) {
                word.append(take());
            } else {
                word.append(c);
            }
        }

        private void end(StringBuilder word) {
            if (!word.isEmpty() || quoted) {
                found.add(new Token(word.toString(), quoted));
            }
            word.setLength(0);
            quoted = false;
        }
    }
}
