package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ModuleConflictsTest {

    @Test
    void equalAndNestedPathsConflictButSiblingPrefixesDoNot() {
        assertTrue(ModuleConflicts.conflict("build/syn", "build/syn"));
        assertTrue(ModuleConflicts.conflict("build/syn", "build/syn/syn-plugin-repo"));
        assertTrue(ModuleConflicts.conflict("build/syn/syn-plugin-repo", "build/syn"));
        assertFalse(ModuleConflicts.conflict("build/syn", "build/synergy"));
    }

    @Test
    void pseudoModulesConflictOnlyWhenEqual() {
        assertTrue(ModuleConflicts.conflict("kb", "kb"));
        assertFalse(ModuleConflicts.conflict("kb", "kb/plans"));
        assertTrue(ModuleConflicts.conflict("host:dev", "host:dev"));
        assertFalse(ModuleConflicts.conflict("host:dev", "host:staging"));
    }

    @Test
    void parseNormalisesAndTreatsDashAsNoModules() {
        assertEquals(List.of("build/syn", "kb"), ModuleConflicts.parse("`./build/syn/`, kb"));
        assertEquals(List.of(), ModuleConflicts.parse("-"));
        assertEquals(List.of(), ModuleConflicts.parse(" "));
        assertEquals(Optional.of("a/b ~ a"), ModuleConflicts.shared(List.of("x", "a/b"), List.of("a")));
    }
}
