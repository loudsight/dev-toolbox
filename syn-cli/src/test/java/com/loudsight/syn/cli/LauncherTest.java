package com.loudsight.syn.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code launcher/syn.tmpl}, run for real with a stub {@code mvn} that lays out jars named after the pom's text and a stub
 * {@code java} that lists what the class path and plugin directory hold.
 */
class LauncherTest {

    @TempDir
    Path dir;

    @BeforeEach
    void install() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"), "needs sh");
        Files.copy(Path.of("..", "launcher", "syn.tmpl"), dir.resolve("syn"), StandardCopyOption.REPLACE_EXISTING);
        Files.createDirectory(dir.resolve("bin"));
        stub("mvn", """
                for argument in "$@"; do case $argument in -Dsyn.home=*) home=${argument#-Dsyn.home=} ;; esac; done
                version=$(cat "$(dirname "$0")/../pom.xml")
                [ "$version" = broken ] && exit 1
                mkdir -p "$home/lib" "$home/plugins/kit/current/libs"
                : > "$home/lib/syn-$version.jar"
                : > "$home/plugins/kit/current/libs/kit-$version.jar"
                """);
        stub("java", """
                cd "$(dirname "$0")/../.syn-cache" && echo lib/* plugins/kit/current/libs/*
                """);
    }

    @Test
    void aPomNewerThanTheCacheReplacesItRatherThanAddingToIt() throws IOException {
        pom("0.0.5", secondsFromNow(-60));
        assertEquals("lib/syn-0.0.5.jar plugins/kit/current/libs/kit-0.0.5.jar", run().stdout().strip());

        pom("0.0.6", secondsFromNow(60));

        assertEquals("lib/syn-0.0.6.jar plugins/kit/current/libs/kit-0.0.6.jar", run().stdout().strip());
    }

    @Test
    void aFailedRebuildKeepsTheOldCacheAndIsTriedAgain() throws IOException {
        pom("0.0.5", secondsFromNow(-60));
        run();
        pom("broken", secondsFromNow(60));

        assertEquals(1, run().exitCode());
        assertEquals(1, run().exitCode());
        try (Stream<Path> left = Files.list(dir.resolve(".syn-cache"))) {
            assertEquals("lib, plugins", String.join(", ", left.map(path -> String.valueOf(path.getFileName())).sorted().toList()));
        }
        assertTrue(Files.exists(dir.resolve(".syn-cache/lib/syn-0.0.5.jar")));
    }

    private static Instant secondsFromNow(long seconds) {
        return ZonedDateTime.now(ZoneOffset.UTC).toInstant().plusSeconds(seconds);
    }

    private void pom(String version, Instant written) throws IOException {
        Path pom = Files.writeString(dir.resolve("pom.xml"), version, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(pom, FileTime.from(written));
    }

    private void stub(String name, String body) throws IOException {
        Path stub = Files.writeString(dir.resolve("bin").resolve(name), "#!/bin/sh\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwx------"));
    }

    private Cmd.Result run() {
        return Cmd.of("sh", "-c", "PATH=\"$PWD/bin:$PATH\" sh ./syn").dir(dir).capture();
    }
}
