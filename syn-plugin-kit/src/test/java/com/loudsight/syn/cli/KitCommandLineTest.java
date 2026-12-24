package com.loudsight.syn.cli;

import com.loudsight.syn.spi.ExitCodes;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole command line as the head builds it, with every kit command on it. A command that redeclares one of syn's
 * global options stops every syn command, which a test parsing that command on its own cannot see. In the head's
 * package for its package-private entry point.
 */
class KitCommandLineTest {

    @Test
    void theHeadBuildsItsCommandLineWithEveryKitCommand(@TempDir Path root) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int exit = Syn.run(new String[] {"--list-plugins"}, root, root.resolve("no-plugins"),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8), false);

        assertEquals(ExitCodes.OK, exit, err.toString(StandardCharsets.UTF_8));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("coord-import-ledger"), out.toString(StandardCharsets.UTF_8));
    }
}
