package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShellLookupsTest {

    private static final String ROOT = "/home/u/code/repo";

    /** Each pipeline of {@code command} as its shape, {@code syn:<command>}, or its kind. */
    private static List<String> steps(String command) {
        return ShellLookups.of(command, ROOT).stream().map(step -> switch (step.kind()) {
            case SEARCH -> String.valueOf(step.shape());
            case SYN -> "syn:" + step.syn();
            default -> step.kind().name();
        }).toList();
    }

    private static void shape(SearchShape expected, String command) {
        assertEquals(List.of(expected.name()), steps(command), command);
    }

    private static void notALookup(String command) {
        assertEquals(List.of("OTHER"), steps(command), command);
    }

    @Test
    void javaSearchesAreToldApartByTargetAndPattern() {
        shape(SearchShape.JAVA_KEYWORD, "grep -rn \"timed out\" modules/ --include=*.java");
        shape(SearchShape.JAVA_TYPE_NAME, "grep -rln 'OrderService' modules webapps | head -20");
        shape(SearchShape.JAVA_TYPE_NAME, "rg -tjava '\\bOrderService\\b|OrderRepository'");
        shape(SearchShape.JAVA_DECLARATION, "grep -rn -E '(class|record)\\s+OrderService' .");
        shape(SearchShape.JAVA_IN_FILE, "grep -n -A3 \"public .*(\" modules/a/src/main/java/x/Order.java");
        shape(SearchShape.JAVA_IN_FILE, "cat modules/a/Order.java | grep -n total");
        shape(SearchShape.JAVA_TYPE_NAME, "git grep -n OrderService -- modules");
        shape(SearchShape.JAVA_KEYWORD, "find modules -name '*.java' | xargs grep -l retry");
        shape(SearchShape.JAVA_KEYWORD, "find modules -name '*.java' -exec grep -l retry {} +");
        shape(SearchShape.JAVA_LOCATE, "find . -name 'OrderService*.java'");
        shape(SearchShape.JAVA_LOCATE, "git ls-files | grep OrderService.java");
        shape(SearchShape.JAVA_LIST, "find modules/a -name '*.java' | wc -l");
        shape(SearchShape.JAVA_LIST, "ls modules/a/src/main/java/com/x");
        shape(SearchShape.JAVA_READ, "sed -n 1,80p modules/a/src/main/java/x/Order.java");
        shape(SearchShape.JAVA_READ, "head -n 40 Order.java");
    }

    @Test
    void otherTargetsHaveTheirOwnShapes() {
        shape(SearchShape.KB_ACROSS, "grep -rni restart kb/recipes");
        shape(SearchShape.KB_IN_DOC, "grep -n restart kb/recipes/deploy-host.md");
        shape(SearchShape.KB_READ, "cat kb/recipes/deploy-host.md");
        shape(SearchShape.KB_LOCATE, "ls kb/recipes");
        shape(SearchShape.KB_PLANS, "grep -rn restart kb/plans");
        shape(SearchShape.CONFIG_GREP, "grep -rn APP_ENV deployments/ platform/");
        shape(SearchShape.CONFIG_READ, "cat modules/a/src/main/resources/application.yml");
        shape(SearchShape.POM, "grep -n artifactId modules/a/pom.xml");
        shape(SearchShape.SCRIPTS, "ls scripts | grep deploy");
        shape(SearchShape.WEB_FILES, "grep -rn onClick webapps/app/ui --include='*.tsx'");
        shape(SearchShape.JAR, "unzip -l /home/u/.m2/repository/a/b/1/b-1.jar | grep Foo");
        shape(SearchShape.JAR, "javap -p -cp lib/x.jar com.x.Foo");
        shape(SearchShape.GIT_HISTORY, "git -C kb log --oneline -5 -- recipes/deploy-host.md");
        shape(SearchShape.GIT_HISTORY, "git log -S 'total' --oneline");
        shape(SearchShape.GIT_HISTORY, "git show HEAD~1:modules/a/Order.java");
        shape(SearchShape.OTHER_SEARCH, "grep -n total notes.txt");
    }

    @Test
    void directoryChangesAndVariablesDecideWhereAPathPoints() {
        shape(SearchShape.KB_ACROSS, "cd kb && grep -rn restart .");
        shape(SearchShape.KB_ACROSS, "D=kb/recipes\ngrep -rn restart \"$D\"");
        assertEquals(List.of("OWN_OUTPUT"), steps("cd /private/tmp/claude-1/scratchpad && grep -n ERROR build.txt"));
        assertEquals(List.of("OWN_OUTPUT"), steps("SP=/private/tmp/x/scratchpad; grep -c BUILD $SP/verify.txt"));
    }

    @Test
    void ownOutputWritesFiltersAndRemoteReadsAreNotLookups() {
        assertEquals(List.of("OWN_OUTPUT"), steps("grep -E 'BUILD|ERROR' $LOG"));
        assertEquals(List.of("OWN_OUTPUT"), steps("tail -40 modules/a/target/surefire-reports/x.txt"));
        assertEquals(List.of("OWN_OUTPUT"), steps("cat /home/u/work/verify.log"));
        notALookup("mvn -o verify 2>&1 | grep BUILD");
        notALookup("sed -i '' 's/a/b/' Order.java");
        notALookup("cat > A.java <<'EOF'\nclass A { }\nEOF");
        notALookup("cat a.txt b.txt > c.txt");
        notALookup("grep -c x <<< \"$value\"");
        notALookup("git status --short");
        notALookup("git diff modules/a/Order.java");
        notALookup("git log --oneline -5");
        notALookup("git show abc123 --stat");
        notALookup("git log origin/master..HEAD");
        notALookup("ssh host 'grep x /var/log/y'");
        notALookup("gh pr view 3");
        notALookup("scripts/syn deploy-run --env dev | tail -3");
    }

    @Test
    void synLookupsAndSearchesOfOneCallAreEachSeenOnceInOrder() {
        assertEquals(List.of("syn:codemap-find", "JAVA_KEYWORD", "OTHER"), steps(
                "cd /home/u/code/repo && scripts/syn codemap-find Order | head; echo ===\n# look further\ngrep -rn 'a|b;c' modules; mvn -v"));
        assertEquals(List.of("syn:catalog"), steps("scripts/syn --json catalog deploy"));
        assertEquals(List.of("JAVA_KEYWORD", "KB_READ"), steps("for f in a b; do grep -rn \"$f\" modules |\n head; done || cat kb/x.md"));
    }

    @Test
    void pipelinesKeepPipedCommandsTogether() {
        List<List<ShellSegments.Segment>> pipelines = ShellSegments.pipelines("a 'x|y' | b |\n c || d && (e) | f; g");

        assertEquals(List.of("a 'x|y' b c", "d", "e f", "g"), pipelines.stream()
                .map(pipeline -> String.join(" ", pipeline.stream().map(ShellSegments.Segment::raw).toList())).toList());
    }
}
