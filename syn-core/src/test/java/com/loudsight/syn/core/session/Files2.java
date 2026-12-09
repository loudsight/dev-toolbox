package com.loudsight.syn.core.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Writes fixture files for the session tests. */
final class Files2 {

    private Files2() {
    }

    static Path write(Path file, String content) throws IOException {
        Files.createDirectories(Objects.requireNonNull(file.toAbsolutePath().getParent()));
        return Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
