package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShellSegmentsTest {

    private static List<String> code(String command) {
        return ShellSegments.of(command).stream().map(ShellSegments.Segment::code).toList();
    }

    @Test
    void splitsOnSeparatorsButNotInsideQuotes() {
        assertEquals(List.of("cd x", "git add -A", "echo \"\""), code("cd x && git add -A; echo \"a && b ; c\""));
        assertEquals(List.of("a", "b", "c"), code("a | b || c"));
        assertEquals(List.of("git add x", "echo y"), code("(git add x)\necho y"));
    }

    @Test
    void keepsRedirectionAmpersandsInTheCommand() {
        assertEquals(List.of("ls 2>&1", "head", "run &>/dev/null"), code("ls 2>&1 | head; run &>/dev/null"));
    }

    @Test
    void dropsHeredocBodiesAndLeadingAssignmentsAndWrappers() {
        assertEquals(List.of("git commit -F - <<''"), code("git commit -F - <<'EOF'\ngit add -A\nEOF"));
        assertEquals(List.of("git add x"), code("A=1 B=\"two words\" sudo git add x"));
    }

    @Test
    void rawKeepsWhatCodeBlanks() {
        ShellSegments.Segment segment = ShellSegments.of("ssh host 'docker ps'").get(0);

        assertEquals("ssh host 'docker ps'", segment.raw());
        assertEquals("ssh host ''", segment.code());
    }

    @Test
    void anEscapedQuoteDoesNotEndTheString() {
        assertEquals(List.of("echo \"\""), code("echo \"say \\\"hi; there\\\"\""));
        assertEquals(List.of("echo ''"), code("echo 'a\\'"));
    }
}
