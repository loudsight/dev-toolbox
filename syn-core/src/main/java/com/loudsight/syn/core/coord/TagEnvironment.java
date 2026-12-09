package com.loudsight.syn.core.coord;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** A {@link CoordPlanLint.Environment} that adds the date, objective registry and settings to a base environment. */
public final class TagEnvironment implements CoordPlanLint.Environment {

    private final CoordPlanLint.Environment base;
    private final LocalDate today;
    private final ObjectiveRegistry registry;
    private final CoordSettings settings;
    private final Set<String> landedIds;

    public TagEnvironment(CoordPlanLint.Environment base, LocalDate today, ObjectiveRegistry registry,
            CoordSettings settings) {
        this(base, today, registry, settings, Set.of());
    }

    public TagEnvironment(CoordPlanLint.Environment base, LocalDate today, ObjectiveRegistry registry,
            CoordSettings settings, Set<String> landedIds) {
        this.landedIds = Set.copyOf(landedIds);
        this.base = base;
        this.today = today;
        this.registry = registry;
        this.settings = settings;
    }

    @Override
    public LocalDate today() {
        return today;
    }

    @Override
    public ObjectiveRegistry registry() {
        return registry;
    }

    @Override
    public Set<String> landedIds() {
        return Set.copyOf(landedIds);
    }

    @Override
    public CoordSettings settings() {
        return settings;
    }

    /** Reads the two registry documents named by {@code settings} under {@code root}, with their HEAD versions. */
    public static ObjectiveRegistry readRegistry(Path root, CoordSettings settings) {
        return ObjectiveRegistry.read(List.of(
                source(root, ObjectiveRegistry.Role.OBJECTIVES, settings.objectives()),
                source(root, ObjectiveRegistry.Role.ROADMAP, settings.roadmap())));
    }

    private static ObjectiveRegistry.Source source(Path root, ObjectiveRegistry.Role role, String path) {
        Path file = root.resolve(path);
        if (!Files.isRegularFile(file)) {
            return new ObjectiveRegistry.Source(role, path, null, null);
        }
        try {
            return new ObjectiveRegistry.Source(role, path, Files.readString(file, StandardCharsets.UTF_8), atHead(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@code file} as last committed, in whichever repo holds it (symlinks resolved, so a {@code kb} symlink into a
     * separate clone reads that clone); null when it is not committed or there is no repo.
     */
    private static @Nullable String atHead(Path file) throws IOException {
        Path real = file.toRealPath();
        Path directory = real.getParent();
        Path name = real.getFileName();
        if (directory == null || name == null) {
            return null;
        }
        Cmd.Result result = Cmd.of("git", "-C", directory.toString(), "show", "HEAD:./" + name).discardErr().capture();
        return result.ok() ? result.stdout() : null;
    }

    @Override
    public boolean hasRepo() {
        return base.hasRepo();
    }

    @Override
    public boolean commitExists(String sha) {
        return base.commitExists(sha);
    }

    @Override
    public boolean hasOrigin() {
        return base.hasOrigin();
    }

    @Override
    public boolean onOrigin(String sha) {
        return base.onOrigin(sha);
    }

    @Override
    public boolean treeExists(String tree) {
        return base.treeExists(tree);
    }
}
