package com.loudsight.syn.core.session;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The generalised shape of one raw search or shell read, and what should replace it: a syn lookup command,
 * {@value #NO_COMMAND} (a gap no command covers), or {@value #GREP} (the raw tool is the right one, plain reads
 * included). A shape is derived from what was done ({@link Op}), the kind of files it aimed at and the form of the
 * pattern; neither the pattern nor a path is ever part of it. The shapes and verdicts follow a study of which raw
 * searches the lookup commands answer better.
 */
enum SearchShape {

    JAVA_KEYWORD("java: keyword search across dirs", SearchShape.GREP),
    JAVA_IN_FILE("java: grep inside named file(s)", SearchShape.NO_COMMAND),
    JAVA_TYPE_NAME("java: type name search across dirs", SearchShape.CODEMAP_FIND),
    JAVA_DECLARATION("java: find a type declaration", SearchShape.CODEMAP_FIND),
    JAVA_LOCATE("java: locate files by name", SearchShape.CODEMAP_FIND),
    JAVA_LIST("java: list source files", SearchShape.SHOW_MODULE),
    JAVA_READ("java: source read via shell", SearchShape.GREP),
    KB_ACROSS("kb: keyword grep across docs", SearchShape.FACT_FIND),
    KB_IN_DOC("kb: keyword grep in named doc(s)", SearchShape.GREP),
    KB_LOCATE("kb: list or locate docs", SearchShape.FACT_FIND),
    KB_READ("kb: doc read via shell", SearchShape.GREP),
    KB_PLANS("kb: plans/reports (not indexed)", SearchShape.GREP),
    CONFIG_GREP("config/deploy: file grep", SearchShape.NO_COMMAND),
    CONFIG_READ("config/deploy: read or listing", SearchShape.GREP),
    POM("pom/package.json lookup", SearchShape.CODEMAP_FIND),
    SCRIPTS("scripts: discovery or source read", SearchShape.CATALOG),
    JAR("dependency jar/class inspection", SearchShape.NO_COMMAND),
    GIT_HISTORY("git history", SearchShape.GREP),
    WEB_FILES("web front-end: search or read", SearchShape.GREP),
    OTHER_SEARCH("other files: search", SearchShape.GREP),
    OTHER_READ("other files: read or listing", SearchShape.GREP);

    static final String GREP = "grep is right";
    static final String NO_COMMAND = "no command";
    static final String CODEMAP_FIND = "codemap-find";
    static final String SHOW_MODULE = "codemap-show-module";
    static final String FACT_FIND = "fact-find-docs";
    static final String CATALOG = "catalog";
    /** The syn commands that look something up. */
    static final List<String> LOOKUPS = List.of(CATALOG, CODEMAP_FIND, SHOW_MODULE, FACT_FIND);

    /** What a command does with the files it names. */
    enum Op {
        GREP, LOCATE, LIST, READ, HISTORY, JAR
    }

    /**
     * One raw lookup: {@code pattern} is what a grep searches for, or the file name a locate or listing asks for (empty
     * when none); {@code paths} are resolved against the working directory; {@code globs} are include or name filters.
     */
    record Query(Op op, String pattern, List<String> paths, List<String> globs) {
    }

    private enum Domain {
        JAVA, SOURCE, KB, KB_PLANS, CONFIG, POM, SCRIPTS, WEB, JAR, OTHER
    }

    /** Paths that belong to a domain. */
    private record Rule(Domain domain, Pattern path) {

        static Rule of(Domain domain, String path) {
            return new Rule(domain, Pattern.compile(path));
        }
    }

    /** The first rule a path matches gives its domain. */
    private static final List<Rule> RULES = List.of(
            Rule.of(Domain.JAR, "\\.(jar|class)$|\\.m2/repository"),
            Rule.of(Domain.POM, "(^|/)(pom\\.xml|package(-lock)?\\.json)$"),
            Rule.of(Domain.KB_PLANS, "(^|/)kb/(plans|reports)(/|$)"),
            Rule.of(Domain.KB, "(^|/)kb(/|$)"),
            Rule.of(Domain.SCRIPTS, "(^|/)scripts(/|$)"),
            Rule.of(Domain.JAVA, "\\.java$|(^|/)src/(main|test)/java(/|$)"),
            Rule.of(Domain.WEB, "\\.(ts|tsx|js|jsx|mjs|cjs|html?|css|scss|vue|svelte)$|(^|/)(node_modules|templates|static)(/|$)"),
            Rule.of(Domain.CONFIG,
                    "\\.(ya?ml|properties|conf|env|toml|ini|xml|json|service|tf)$|(^|/)(deployments?|platform|nginx|\\.syn|\\.claude)(/|$)"
                            + "|(^|/)(Dockerfile|docker-compose)[^/]*$"));
    private static final Pattern OWN_OUTPUT = Pattern.compile(
            "(^|/)(scratchpad|target|tool-results|\\.syn-cache|logs?)(/|$)|^(/private)?/tmp/|^(/private)?/var/folders/"
                    + "|\\.(log|output|out)$|^\\$\\{?[A-Za-z_]*(?i:log|scratch|tmp|out)[A-Za-z_0-9]*\\}?(/|$)");
    private static final Pattern FILE = Pattern.compile("(^|/)([^/*?\\[]*[^/.*?\\[]\\.[A-Za-z0-9_]{1,12}|Dockerfile|Makefile)$");
    private static final Pattern WILDCARD = Pattern.compile("[*?\\[]");
    private static final Pattern SPACES = Pattern.compile("\\\\s[+*]?|\\[\\[:space:\\]\\][+*]?");
    private static final Pattern ANCHORS = Pattern.compile("\\\\[bw<>][+*]?|[\\^$()+*?]");
    private static final Pattern ESCAPE = Pattern.compile("\\\\");
    private static final Pattern DECLARATION = Pattern.compile("(^|[ |])(class|interface|record|enum) +[A-Z]\\w*");
    private static final Pattern ALTERNATIVE = Pattern.compile("\\|");
    private static final Pattern TYPE_NAME = Pattern.compile("(new +)?[A-Z][a-z0-9]+[A-Z][A-Za-z0-9]*(\\.class)?");
    private static final Pattern NAME_FILLER = Pattern.compile("\\.[A-Za-z0-9]{1,8}\\$?$|[*?.^$|\\\\\\[\\]/()]");
    private static final Pattern JAVA_NAME = Pattern.compile("\\.java|[A-Z][a-z0-9]+[A-Z]");

    private final String label;
    private final String replacement;

    SearchShape(String label, String replacement) {
        this.label = label;
        this.replacement = replacement;
    }

    String label() {
        return label;
    }

    /** The syn command that should replace this shape, {@value #NO_COMMAND} or {@value #GREP}. */
    String replacement() {
        return replacement;
    }

    /** The syn lookups that count as "tried first" for this shape; empty when no command should replace it. */
    Set<String> answeredBy() {
        return switch (replacement) {
            case CODEMAP_FIND, SHOW_MODULE -> Set.of(CODEMAP_FIND, SHOW_MODULE);
            case FACT_FIND -> Set.of(FACT_FIND);
            case CATALOG -> Set.of(CATALOG);
            default -> Set.of();
        };
    }

    /** Whether a path is the agent's own output (a log, the scratchpad, a build directory, a task's output). */
    static boolean ownOutput(String path) {
        return OWN_OUTPUT.matcher(path).find();
    }

    static SearchShape of(Query query) {
        if (query.op() == Op.HISTORY) {
            return GIT_HISTORY;
        }
        Domain domain = query.op() == Op.JAR ? Domain.JAR : domain(query);
        return switch (domain) {
            case JAVA -> java(query);
            case SOURCE -> sources(query);
            case KB -> kb(query);
            default -> byDomain(domain, query.op() == Op.GREP);
        };
    }

    /** The shape of a domain whose paths alone, and whether it is a grep, decide it. */
    private static SearchShape byDomain(Domain domain, boolean grep) {
        return switch (domain) {
            case JAR -> JAR;
            case KB_PLANS -> KB_PLANS;
            case CONFIG -> grep ? CONFIG_GREP : CONFIG_READ;
            case POM -> POM;
            case SCRIPTS -> SCRIPTS;
            case WEB -> WEB_FILES;
            default -> grep ? OTHER_SEARCH : OTHER_READ;
        };
    }

    /** The most telling kind among the paths; a Java filter outranks a directory that says less. */
    private static Domain domain(Query query) {
        Domain found = pathDomain(query.paths());
        return found == Domain.KB || found == Domain.KB_PLANS || found == Domain.SCRIPTS ? found
                : globDomain(found, query.globs());
    }

    /** The first telling domain of {@code paths}, else source tree when one of them is a plain directory. */
    private static Domain pathDomain(List<String> paths) {
        Domain found = Domain.OTHER;
        for (String path : paths) {
            Domain domain = domainOf(path);
            if (domain != Domain.OTHER && domain != Domain.SOURCE) {
                return domain;
            }
            if (domain == Domain.SOURCE) {
                found = domain;
            }
        }
        return found;
    }

    private static Domain globDomain(Domain found, List<String> globs) {
        for (String glob : globs) {
            Domain domain = domainOf(glob);
            if (domain == Domain.JAVA || (found == Domain.SOURCE && domain != Domain.SOURCE && domain != Domain.OTHER)) {
                return domain;
            }
        }
        return found;
    }

    private static Domain domainOf(String path) {
        return RULES.stream().filter(rule -> rule.path().matcher(path).find()).map(Rule::domain).findFirst()
                .orElseGet(() -> FILE.matcher(path).find() ? Domain.OTHER : Domain.SOURCE);
    }

    private static SearchShape java(Query query) {
        return switch (query.op()) {
            case GREP -> {
                if (declaration(query.pattern())) {
                    yield JAVA_DECLARATION;
                }
                if (namedFiles(query)) {
                    yield JAVA_IN_FILE;
                }
                yield typeName(query.pattern()) ? JAVA_TYPE_NAME : JAVA_KEYWORD;
            }
            case READ -> JAVA_READ;
            default -> asksForAName(query) ? JAVA_LOCATE : JAVA_LIST;
        };
    }

    /** A directory that says nothing about its files: in this repo, source trees. */
    private static SearchShape sources(Query query) {
        if (query.op() == Op.GREP) {
            if (declaration(query.pattern())) {
                return JAVA_DECLARATION;
            }
            return typeName(query.pattern()) ? JAVA_TYPE_NAME : JAVA_KEYWORD;
        }
        boolean javaName = JAVA_NAME.matcher(query.pattern()).find()
                || query.globs().stream().anyMatch(glob -> JAVA_NAME.matcher(glob).find());
        return javaName && asksForAName(query) ? JAVA_LOCATE : OTHER_READ;
    }

    private static SearchShape kb(Query query) {
        return switch (query.op()) {
            case GREP -> namedFiles(query) ? KB_IN_DOC : KB_ACROSS;
            case READ -> KB_READ;
            default -> KB_LOCATE;
        };
    }

    private static boolean namedFiles(Query query) {
        return !query.paths().isEmpty()
                && query.paths().stream().allMatch(path -> FILE.matcher(path).find() && !WILDCARD.matcher(path).find());
    }

    /** A name beyond wildcards and an extension, in the filter, the pattern or a named file. */
    private static boolean asksForAName(Query query) {
        return !NAME_FILLER.matcher(query.pattern()).replaceAll("").isEmpty()
                || query.globs().stream().anyMatch(glob -> !NAME_FILLER.matcher(glob).replaceAll("").isEmpty())
                || namedFiles(query);
    }

    private static boolean declaration(String pattern) {
        return DECLARATION.matcher(plain(pattern)).find();
    }

    /** Every alternative of the pattern is a CamelCase word: a candidate type name, not checked against the code map. */
    private static boolean typeName(String pattern) {
        List<String> alternatives = ALTERNATIVE.splitAsStream(plain(pattern)).map(String::strip)
                .filter(text -> !text.isEmpty()).toList();
        return !alternatives.isEmpty() && alternatives.stream().allMatch(text -> TYPE_NAME.matcher(text).matches());
    }

    /** A regular expression reduced to its words and alternation bars. */
    private static String plain(String pattern) {
        String spaced = SPACES.matcher(pattern.replace("\\|", "|")).replaceAll(" ");
        return ESCAPE.matcher(ANCHORS.matcher(spaced).replaceAll("")).replaceAll("").strip();
    }
}
