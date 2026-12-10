package com.loudsight.syn.core.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Finds hand-rolled workflows that recur across Claude Code sessions, so a repeated one becomes a command. An agent
 * cannot apply "the second time, write a script": it does not remember the first time. Across transcripts the
 * repetition is visible, for example {@code mvn -o verify} then grepping its output, or pushing submodules then the
 * superproject.
 *
 * <p>Each Bash call of the main conversation is reduced to its <em>shape</em>: the programs of its pipeline in order
 * ({@code mvn|grep}; Maven goals vary within one workflow, so {@code mvn} stays one word, while {@code git push} keeps its
 * subcommand), or {@code ssh> docker logs|grep} for a command run on a configured remote host. Single programs, inline
 * Python, calls of syn itself, and shapes made only of read/search programs ({@code sed|grep}: exploration, not a
 * workflow) are left out. A shape seen in a minimum number of sessions since the last review is a candidate, unless the
 * ledger already has a decision for it.
 *
 * <p>The ledger file holds {@code reviewed<TAB>YYYY-MM-DD} and one {@code shape<TAB>decision<TAB>date<TAB>note} line per
 * decided shape, where the decision is {@code built:<command>}, {@code covered:<command>} or {@code ignore}. It is what
 * keeps a weekly review from showing the same noise every week.
 */
public final class SessionWorkflows {

    /** Days after a review before the next one is due. */
    public static final int REVIEW_DAYS = 7;
    private static final String REVIEWED = "reviewed";
    private static final int MAX_PROGRAMS = 4;
    private static final int EXAMPLE = 140;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern SEGMENT = Pattern.compile("\\|\\||&&|[|;\\n]");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern TAB = Pattern.compile("\t");
    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_]+=");
    private static final Pattern PROGRAM = Pattern.compile("^[a-z][a-z0-9_.-]*$");
    private static final Pattern SUBCOMMAND = Pattern.compile("^[a-z][a-z-]+$");
    /** A here-document: its body is data (Java source, a config file), not programs. */
    private static final Pattern HEREDOC = Pattern.compile("<<-?\\s*['\"]?(\\w+)['\"]?[^\\n]*\\n.*?\\n\\s*\\1(?=\\s|$)", Pattern.DOTALL);
    /** A quoted argument: a grep pattern like {@code "ERROR|BUILD"} holds pipes that are not pipelines. */
    private static final Pattern QUOTED = Pattern.compile("'[^']*'|\"(?:[^\"\\\\]|\\\\.)*\"");
    private static final Pattern INLINE_PYTHON = Pattern.compile("python3?\\s+(-I\\s+)?(-c|-\\s*<<|<<)");
    private static final Pattern DECISION = Pattern.compile("^(built:[a-z][a-z0-9-]*|covered:[a-z][a-z0-9-]*|ignore)$");
    private static final Set<String> NOISE = Set.of("cd", "source", ".", "echo", "printf", "sleep", "true", "export", "set", "wait", "tr",
            "cut", "head", "tail", "wc", "sort", "uniq", "do", "done", "then", "fi", "else", "for", "while", "until", "if");
    private static final Set<String> FLAG_WITH_VALUE = Set.of("-C", "-c", "-H", "--context", "--host");
    private static final Set<String> TWO_WORD = Set.of("docker", "git", "gh", "systemctl");
    private static final Set<String> READ_ONLY = Set.of("cat", "sed", "grep", "ls", "find", "rg", "awk", "less", "diff", "file", "stat",
            "jq", "xargs", "basename", "dirname", "realpath", "nl", "column", "comm", "perl", "git log", "git show", "git diff",
            "git status", "git grep", "git ls-files");

    private SessionWorkflows() {
    }

    /** A recurring shape: sessions and calls in the window, one example command, and any earlier decision. */
    public record Candidate(String shape, int sessions, int calls, String example, String decided) {
    }

    /** The decided shapes, the last review date, and the ledger file's lines as read. */
    public record Ledger(Map<String, String> decisions, @Nullable LocalDate reviewed, List<String> lines) {
        public Ledger {
            decisions = Map.copyOf(decisions);
            lines = List.copyOf(lines);
        }
    }

    /** A pattern matching an {@code ssh ... <host> '<remote command>'} call, or null when no remote host is configured. */
    public static @Nullable Pattern remoteHost(@Nullable String host) {
        return host == null || host.isBlank() ? null
                : Pattern.compile("ssh\\b[^'\"]*" + Pattern.quote(host.strip()) + "\\s*(['\"])(.*)", Pattern.DOTALL);
    }

    /** The first day of the window: {@code since} when given (see {@link SessionLedger#windowStart}), else the last review, else a week back. */
    public static LocalDate windowStart(@Nullable String since, Ledger ledger, LocalDate today) {
        if (since == null) {
            LocalDate lastReview = ledger.reviewed();
            return lastReview != null ? lastReview : today.minusDays(REVIEW_DAYS);
        }
        return SessionLedger.windowStart(since, today);
    }

    /** True when {@code today} is a review day or later: no review recorded, or {@value #REVIEW_DAYS} days since it. */
    public static boolean due(Ledger ledger, LocalDate today) {
        LocalDate lastReview = ledger.reviewed();
        return lastReview == null || !today.isBefore(lastReview.plusDays(REVIEW_DAYS));
    }

    /** {@code ~/.claude/projects/<repo root with every non-alphanumeric character as '-'>}, as Claude Code names it. */
    public static Path defaultTranscripts(Path repoRoot) {
        String encoded = repoRoot.toAbsolutePath().toString().replaceAll("[^A-Za-z0-9]", "-");
        return Path.of(System.getProperty("user.home"), ".claude", "projects", encoded);
    }

    /** The candidates among the main sessions of {@code dir} since {@code from}, most sessions first. */
    public static List<Candidate> mine(Path dir, LocalDate from, Ledger ledger, int minSessions, boolean all, @Nullable Pattern remoteHost)
            throws IOException {
        Map<String, Set<String>> sessions = new HashMap<>();
        Map<String, Integer> calls = new HashMap<>();
        Map<String, String> examples = new HashMap<>();
        for (Path file : transcriptFiles(dir)) {
            String session = String.valueOf(file.getFileName());
            for (String command : bashCalls(file, from.toString())) {
                String shape = shape(command, remoteHost);
                if (shape == null) {
                    continue;
                }
                sessions.computeIfAbsent(shape, key -> new HashSet<>()).add(session);
                calls.merge(shape, 1, Integer::sum);
                examples.putIfAbsent(shape, abbreviate(command));
            }
        }
        List<Candidate> found = new ArrayList<>();
        sessions.forEach((shape, in) -> {
            String decided = ledger.decisions().getOrDefault(shape, "");
            if (in.size() >= minSessions && (all || decided.isEmpty())) {
                found.add(new Candidate(shape, in.size(), calls.getOrDefault(shape, 0), examples.getOrDefault(shape, ""), decided));
            }
        });
        found.sort((a, b) -> a.sessions() != b.sessions() ? Integer.compare(b.sessions(), a.sessions())
                : a.calls() != b.calls() ? Integer.compare(b.calls(), a.calls()) : a.shape().compareTo(b.shape()));
        return found;
    }

    public static List<Path> transcriptFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> listed = Files.list(dir)) {
            return listed.filter(file -> file.toString().endsWith(".jsonl")).sorted().toList();
        }
    }

    /** The main conversation's Bash commands in {@code file} on or after {@code fromDate} (YYYY-MM-DD). */
    public static List<String> bashCalls(Path file, String fromDate) throws IOException {
        List<String> found = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.contains("\"Bash\"")) {
                    continue;
                }
                JsonNode node;
                try {
                    node = MAPPER.readTree(line);
                } catch (JacksonException e) {
                    continue;
                }
                if (!"assistant".equals(node.path("type").asString("")) || node.path("isSidechain").asBoolean(false)
                        || node.path("timestamp").asString("").compareTo(fromDate) < 0) {
                    continue;
                }
                for (JsonNode part : node.path("message").path("content")) {
                    if ("tool_use".equals(part.path("type").asString("")) && "Bash".equals(part.path("name").asString(""))) {
                        found.add(part.path("input").path("command").asString(""));
                    }
                }
            }
        }
        return found;
    }

    /** The workflow a command is an instance of, or null when it is not one worth counting. */
    public static @Nullable String shape(String raw, @Nullable Pattern remoteHost) {
        String command = HEREDOC.matcher(raw).replaceAll("<<HEREDOC");
        Matcher host = remoteHost == null ? null : remoteHost.matcher(command);
        if (host != null && host.find()) {
            List<String> remote = programs(host.group(2));
            return remote.isEmpty() ? null : "ssh> " + String.join("|", remote.subList(0, Math.min(MAX_PROGRAMS, remote.size())));
        }
        if (command.contains("scripts/syn") || INLINE_PYTHON.matcher(command).find()) {
            return null;
        }
        List<String> programs = programs(command);
        if (programs.size() < 2 || READ_ONLY.containsAll(programs)) {
            return null;
        }
        return String.join("|", programs.subList(0, Math.min(MAX_PROGRAMS, programs.size())));
    }

    /** The distinct programs of a command line, in order: {@code git push}, not {@code git}, for the tools whose subcommand is the point. */
    public static List<String> programs(String command) {
        Set<String> found = new LinkedHashSet<>();
        for (String segment : SEGMENT.splitAsStream(QUOTED.matcher(command).replaceAll("Q")).toList()) {
            List<String> words = new ArrayList<>();
            for (String word : SPACE.splitAsStream(segment.strip()).toList()) {
                if (!word.isEmpty() && (!words.isEmpty() || !ASSIGNMENT.matcher(word).find())) {
                    words.add(word);
                }
            }
            if (words.isEmpty()) {
                continue;
            }
            String program = words.getFirst().replaceAll("^[('\"$]+|['\")]+$", "");
            program = program.substring(program.lastIndexOf('/') + 1);
            if (NOISE.contains(program) || !PROGRAM.matcher(program).matches()) {
                continue;
            }
            found.add(TWO_WORD.contains(program) ? program + subcommand(words) : program);
        }
        return List.copyOf(found);
    }

    /** " push" for {@code git -C kb push origin}: the first word after the program that is not a flag or a flag's value. */
    private static String subcommand(List<String> words) {
        boolean skipValue = false;
        for (String word : words.subList(1, words.size())) {
            if (skipValue) {
                skipValue = false;
            } else if (FLAG_WITH_VALUE.contains(word)) {
                skipValue = true;
            } else if (SUBCOMMAND.matcher(word).matches()) {
                return " " + word;
            } else if (!word.startsWith("-")) {
                return "";
            }
        }
        return "";
    }

    private static String abbreviate(String command) {
        String flat = SPACE.matcher(command.strip()).replaceAll(" ");
        return flat.length() > EXAMPLE ? flat.substring(0, EXAMPLE) + "…" : flat;
    }

    public static Ledger readLedger(Path file) throws IOException {
        Map<String, String> decisions = new HashMap<>();
        LocalDate reviewed = null;
        List<String> lines = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
        for (String line : lines) {
            String[] fields = TAB.split(line, -1);
            if (line.startsWith("#") || fields.length < 2) {
                continue;
            }
            if (REVIEWED.equals(fields[0])) {
                LocalDate parsed = date(fields[1]);
                if (parsed != null) {
                    reviewed = parsed;
                }
            } else {
                decisions.put(fields[0], fields[1]);
            }
        }
        return new Ledger(decisions, reviewed, lines);
    }

    /** {@code text} as a date, or null when it is not one: an unreadable review line falls back to an earlier one, or to never. */
    private static @Nullable LocalDate date(String text) {
        try {
            return LocalDate.parse(text.strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }


    /**
     * The ledger's lines after recording {@code record} with {@code decision} and {@code note} and/or today's review.
     *
     * @throws IllegalArgumentException when the decision is missing or malformed, or {@code ignore} has no note
     */
    public static List<String> rewrite(Ledger ledger, @Nullable String record, @Nullable String decision, String note,
            boolean markReviewed, LocalDate today, String commandName) {
        List<String> lines = new ArrayList<>();
        if (ledger.lines().isEmpty()) {
            lines.add("# " + commandName + " decisions: shape<TAB>built:<command>|covered:<command>|ignore<TAB>date<TAB>why");
        }
        for (String line : ledger.lines()) {
            String first = TAB.split(line, -1)[0];
            boolean replaced = (markReviewed && REVIEWED.equals(first)) || (first.equals(record) && !line.startsWith("#"));
            if (!replaced) {
                lines.add(line);
            }
        }
        if (record != null) {
            if (decision == null || !DECISION.matcher(decision).matches()) {
                throw new IllegalArgumentException("--record needs --decision built:<command>, covered:<command> or ignore");
            }
            if ("ignore".equals(decision) && note.isBlank()) {
                throw new IllegalArgumentException("--decision ignore needs --note saying why, so the next review does not reopen it");
            }
            lines.add(record + "\t" + decision + "\t" + today + "\t" + note.replace('\t', ' ').replace('\n', ' '));
        }
        if (markReviewed) {
            lines.add(REVIEWED + "\t" + today);
        }
        return lines;
    }

    /** Writes {@code lines} to the ledger file, creating its directory. */
    public static void write(Path file, List<String> lines) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    /** The review listing; {@code ledgerLabel} names the ledger file and {@code commandName} the command that records decisions. */
    public static String human(List<Candidate> candidates, LocalDate from, String ledgerLabel, String commandName) {
        StringBuilder text = new StringBuilder();
        if (candidates.isEmpty()) {
            text.append("No new repeated workflows since ").append(from).append(". Record the review: syn ").append(commandName)
                    .append(" --mark-reviewed");
            return text.toString();
        }
        text.append(String.format(Locale.ROOT, "Workflows repeated in several sessions since %s, not yet decided in %s:%n%n", from, ledgerLabel));
        for (Candidate candidate : candidates) {
            text.append(String.format(Locale.ROOT, "%3d sessions %4d calls  %s%s%n      e.g. %s%n", candidate.sessions(), candidate.calls(),
                    candidate.shape(), candidate.decided().isEmpty() ? "" : "   [" + candidate.decided() + "]", candidate.example()));
        }
        text.append(String.format(Locale.ROOT, "%nFor each, decide: build a command, covered by an existing one, or ignore. Record each with%n"
                + "  syn %s --record '<shape>' --decision built:<cmd>|covered:<cmd>|ignore --note '<why>'%n"
                + "then: syn %s --mark-reviewed", commandName, commandName));
        return text.toString();
    }
}
