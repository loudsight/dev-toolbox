package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The pins of the {@link WorktreeLayout#REPOS} layout: a tracked file with one {@code name<TAB>remote url<TAB>commit} row per
 * library and {@code #} comment lines. {@code name} is the library's directory beside the main tree.
 */
public final class RepoManifest {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*");
    private static final int COLUMNS = 3;

    private RepoManifest() {
    }

    /** Name to pinned commit, in file order; throws for a malformed row. */
    public static Map<String, String> parse(String text) {
        Map<String, String> pins = new LinkedHashMap<>();
        for (String line : text.lines().toList()) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t", -1);
            if (columns.length < COLUMNS || !NAME.matcher(columns[0]).matches() || columns[2].isBlank()) {
                throw new IllegalStateException("malformed manifest row: " + line);
            }
            pins.put(columns[0], columns[2].strip());
        }
        return pins;
    }

    /** {@code text} with the commit of {@code name}'s row replaced by {@code commit}; every other byte of a line is kept. */
    public static String withPin(String text, String name, String commit) {
        return text.lines().map(line -> pinned(line, name, commit)).collect(Collectors.joining("\n", "", "\n"));
    }

    private static String pinned(String line, String name, String commit) {
        if (!line.startsWith(name + "\t")) {
            return line;
        }
        String[] columns = line.split("\t", -1);
        columns[2] = commit;
        return String.join("\t", columns);
    }

    /** The pins {@code repo} records at {@code ref}; empty when that commit has no manifest. */
    public static Map<String, String> at(Path repo, String ref, String manifest) {
        Cmd.Result shown = Cmd.of("git", "-C", repo.toString(), "show", ref + ":" + manifest).discardErr().capture();
        return shown.ok() ? parse(shown.stdout()) : Map.of();
    }

    /** The library names among {@code wanted} that {@code pins} does not have. */
    static List<String> unknown(Map<String, String> pins, List<String> wanted) {
        return wanted.stream().filter(name -> !pins.containsKey(name)).toList();
    }
}
