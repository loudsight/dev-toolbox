package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synthetic plans and objective documents only; the real kb/plans/coordinator-plan.md is never read here. */
class CoordGetEntryTest {

    private static String fixture(String name) throws IOException {
        try (InputStream in = Objects.requireNonNull(CoordGetEntryTest.class.getResourceAsStream("/coord-check-plan/" + name), name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The get-entry plan at {@code root}/plan.md with the objectives and roadmap fixtures at their default paths. */
    private static Path setUp(Path root, String config) throws IOException {
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/objectives.md"));
        Fixtures.write(root.resolve("kb/PROJECT_ROADMAP.md"), fixture("tags/roadmap.md"));
        Fixtures.write(root.resolve(".syn/config.properties"), config);
        return Fixtures.write(root.resolve("plan.md"), fixture("tags/plan-get-entry.md"));
    }

    private static Result get(Path root, Path plan, String id) throws Exception {
        return Fixtures.run(new CoordGetEntry(), root, id, "--plan", plan.toString(), "--today", "2026-11-20");
    }

    /** Runs with syn's global --json flag; the command must exit 0 and print one JSON document. */
    private static JsonNode json(Path root, String... args) throws Exception {
        Result result = Fixtures.runJson(new CoordGetEntry(), root, args);
        assertEquals(0, result.exit(), result.stderr());
        return JsonMapper.builder().build().readTree(result.stdout());
    }

    private static List<String> lines(Result result) {
        return result.stdout().lines().toList();
    }

    @Test
    void anUnknownRowIdExitsOne(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result result = get(root, plan, "T-NOPE");

        assertEquals(1, result.exit());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().contains("no row T-NOPE"), result.stderr());
    }

    @Test
    void aMissingPlanFileExitsTwo(@TempDir Path root) throws Exception {
        Result result = get(root, root.resolve("absent.md"), "T-L");

        assertEquals(2, result.exit());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().contains("absent.md"), result.stderr());
    }

    @Test
    void aMalformedSettingExitsTwo(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.fixed-date.buffer-days=soon\n");

        Result result = get(root, plan, "T-F");

        assertEquals(2, result.exit());
        assertTrue(result.stderr().contains("coord.fixed-date.buffer-days='soon'"), result.stderr());
    }

    @Test
    void aShortLegacyRowPrintsUntaggedAndExitsZero(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result result = get(root, plan, "T-OLD");

        assertEquals(0, result.exit(), result.stderr());
        List<String> found = lines(result);
        assertTrue(found.contains("id: T-OLD"), result.stdout());
        assertTrue(found.contains("line: 13"), result.stdout());
        assertTrue(found.contains("goal: legacy row, no tags"), result.stdout());
        assertTrue(found.contains("class: untagged"), result.stdout());
        assertTrue(found.contains("serves: untagged"), result.stdout());
        assertTrue(found.contains("blocked-by: -"), result.stdout());
    }

    @Test
    void anEnablerRowPrintsEachServedTitleAndWhetherItIsAnOutcome(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result result = get(root, plan, "T-L");

        assertEquals(0, result.exit(), result.stderr());
        List<String> found = lines(result);
        assertTrue(found.contains("class: enabler"), result.stdout());
        assertTrue(found.contains("  obj-revenue: revenue, active, outcome - 1. Customer Acquisition & Revenue"),
                result.stdout());
        assertTrue(found.contains("  step-gate: revenue, active, outcome - Confirm store approval."), result.stdout());
        assertTrue(found.contains("  obj-infra: infra, active, not an outcome - 2. Deployment Automation"),
                result.stdout());
        assertTrue(found.contains("why: owner 2026-11-20"), result.stdout());
        assertTrue(found.contains("modules: syn-plugin-repo, backend-server"), result.stdout());
        assertTrue(found.contains("verify: `mvn -o verify`"), result.stdout());
    }

    @Test
    void withNoObjectiveDocumentsServedIdsAreUnresolvedAndTheRegistryEmpty(@TempDir Path root) throws Exception {
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture("tags/plan-get-entry.md"));

        Result result = get(root, plan, "T-L");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(lines(result).contains("serves: (registry empty: the documents declare no ids)"), result.stdout());
        assertTrue(lines(result).contains("  obj-revenue: unresolved"), result.stdout());
    }

    @Test
    void aFixedDateRowWithTheBufferSetPrintsItsLatestStart(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.fixed-date.buffer-days=2\n");

        Result result = get(root, plan, "T-F");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(lines(result).contains("class: fixed-date due 2026-12-31 est 3d, latest start 2026-12-26"),
                result.stdout());
    }

    @Test
    void aFixedDateRowWithoutTheBufferSaysWhyItsStartIsUnknown(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result result = get(root, plan, "T-F");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(lines(result).contains(
                "class: fixed-date due 2026-12-31 est 3d, start unknown: coord.fixed-date.buffer-days unset"),
                result.stdout());
    }

    @Test
    void blockedByListsEachRowsStatusAnUnknownIdTheOwnerActionAndTheTrigger(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result result = get(root, plan, "T-F");

        assertEquals(0, result.exit(), result.stderr());
        List<String> found = lines(result);
        int start = found.indexOf("blocked-by:");
        assertTrue(start > 0, result.stdout());
        assertEquals(List.of("  T-L: ready", "  T-GONE: unknown row id", "  owner: approve the spend",
                "  until: store approval"), found.subList(start + 1, start + 5), result.stdout());
    }

    @Test
    void findingsAreOnlyThoseConcerningTheRow(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");

        Result missing = get(root, plan, "T-W");
        Result legacy = get(root, plan, "T-OLD");

        assertTrue(lines(missing).contains("findings:"), missing.stdout());
        assertTrue(missing.stdout().contains("  line 16: why-missing: T-W is enabler"), missing.stdout());
        assertFalse(missing.stdout().contains("T-OLD"), missing.stdout());
        assertTrue(legacy.stdout().contains("  line 13: untagged: T-OLD"), legacy.stdout());
        assertTrue(legacy.stdout().contains("  line 13: class-missing: T-OLD"), legacy.stdout());
        assertFalse(legacy.stdout().contains("why-missing"), legacy.stdout());
        assertTrue(lines(get(root, plan, "T-L")).contains("findings: none"));
    }

    @Test
    void thePlanFileIsNotChanged(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.fixed-date.buffer-days=2\n");
        byte[] before = Files.readAllBytes(plan);

        for (String id : List.of("T-OLD", "T-L", "T-F", "T-W")) {
            assertTrue(lines(get(root, plan, id)).contains("id: " + id), id);
        }
        assertEquals(1, get(root, plan, "T-NOPE").exit());

        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void jsonCarriesTheResolvedFields(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.fixed-date.buffer-days=2\n");
        JsonNode json = json(root, "T-F", "--plan", plan.toString(), "--today", "2026-11-20");

        assertEquals("T-F", json.path("id").asString(""));
        assertEquals(15, json.path("line").asInt(0));
        assertEquals("blocked", json.path("status").asString(""));
        assertEquals("wait", json.path("nextAction").asString(""));
        assertEquals("fixed-date", json.path("class").path("kind").asString(""));
        assertEquals("2026-12-31", json.path("class").path("dueDate").asString(""));
        assertEquals(3, json.path("class").path("estimateDays").asInt(0));
        assertEquals("2026-12-26", json.path("class").path("latestStart").asString(""));
        assertTrue(json.path("class").path("startUnknownReason").isNull(), json.toString());
        assertEquals("obj-infra", json.path("serves").path(0).path("id").asString(""));
        assertEquals("infra", json.path("serves").path(0).path("kind").asString(""));
        assertFalse(json.path("serves").path(0).path("outcome").asBoolean(true));
        assertTrue(json.path("serves").path(0).path("resolved").asBoolean(false));
        assertFalse(json.path("servesNone").asBoolean(true));
        assertTrue(json.path("modules").isArray());
        JsonNode blocked = json.path("blockedBy");
        assertEquals("T-L", blocked.path("rows").path(0).path("id").asString(""));
        assertEquals("ready", blocked.path("rows").path(0).path("status").asString(""));
        assertFalse(blocked.path("rows").path(1).path("known").asBoolean(true));
        assertEquals("approve the spend", blocked.path("owner").asString(""));
        assertEquals("store approval", blocked.path("until").asString(""));
        assertTrue(json.path("findings").isArray(), json.toString());
    }

    private static Path pointerPlan(Path root) throws IOException {
        Fixtures.write(root.resolve("plans/entries/T-P.md"), "## Goal\n\nDo the pointer thing.\n\n## Verify\n\nmvn -o verify\n");
        return Fixtures.write(root.resolve("plans/plan.md"), """
                # Plan

                ## Open items

                | id | status | class | serves | modules | blocked-by | sha | title | entry |
                |---|---|---|---|---|---|---|---|---|
                | T-P | ready | enabler | none | syn-plugin-repo | - | - | pointer title | entries/T-P.md |
                | T-Q | ready | enabler | none | - | - | - | no file | entries/T-Q.md |
                | T-X | ready | enabler | none | - | - | - | escapes | ../outside.md |
                """);
    }

    @Test
    void aPointerRowShowsItsTitleAsGoalAndTheEntryFileBody(@TempDir Path root) throws Exception {
        Path plan = pointerPlan(root);

        Result result = get(root, plan, "T-P");

        assertEquals(0, result.exit(), result.stderr());
        List<String> found = lines(result);
        assertTrue(found.contains("goal: pointer title"), result.stdout());
        assertTrue(found.contains("modules: syn-plugin-repo"), result.stdout());
        assertTrue(found.contains("entry: entries/T-P.md"), result.stdout());
        assertTrue(found.contains("entry body:"), result.stdout());
        assertTrue(found.contains("Do the pointer thing."), result.stdout());
        assertTrue(found.contains("mvn -o verify"), result.stdout());
    }

    @Test
    void aPointerRowWhoseEntryFileIsMissingOrOutsideThePlanDirSaysSoAndExitsZero(@TempDir Path root) throws Exception {
        Path plan = pointerPlan(root);
        Fixtures.write(root.resolve("outside.md"), "secret\n");

        Result missing = get(root, plan, "T-Q");
        Result escaping = get(root, plan, "T-X");

        assertEquals(0, missing.exit(), missing.stderr());
        assertTrue(missing.stdout().contains("entry: entries/T-Q.md (missing: "), missing.stdout());
        assertFalse(missing.stdout().contains("entry body:"), missing.stdout());
        assertTrue(escaping.stdout().contains("entry: ../outside.md (missing: "), escaping.stdout());
        assertFalse(escaping.stdout().contains("secret"), escaping.stdout());
    }

    @Test
    void jsonCarriesThePointerEntryAndALegacyRowHasNone(@TempDir Path root) throws Exception {
        Path plan = pointerPlan(root);
        JsonNode pointer = json(root, "T-P", "--plan", plan.toString());
        Path legacyPlan = setUp(root, "");
        JsonNode legacy = json(root, "T-OLD", "--plan", legacyPlan.toString());

        assertEquals("entries/T-P.md", pointer.path("entry").path("cell").asString(""));
        assertTrue(pointer.path("entry").path("exists").asBoolean(false), pointer.toString());
        assertTrue(pointer.path("entry").path("body").asString("").contains("Do the pointer thing."));
        assertTrue(legacy.path("entry").isMissingNode(), legacy.toString());
    }

    @Test
    void jsonClassIsNullForAnUntaggedRow(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "");
        JsonNode json = json(root, "T-OLD", "--plan", plan.toString());

        assertTrue(json.path("class").isNull(), json.toString());
        assertEquals("untagged", json.path("findings").path(0).path("code").asString(""));
    }
}
