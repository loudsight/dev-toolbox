package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.coord.CoordPlanLint.Finding;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The tag rules through {@link CoordPlanLint#lint}, over fixtures in /coord-check-plan/tags/. */
class CoordTagLintTest {

    /** Five lines that keep the rest of the lint quiet; the table starts on line 6. */
    private static final String PREFIX = """
            State is in kb/plans/coordinator-handover.md.

            ## Open items
            - [ ] retry the gate later (owner; 2026-11-20)

            """;
    private static final LocalDate TODAY = LocalDate.parse("2026-11-20");
    private static final Map<String, String> BUFFER = Map.of(CoordSettings.FIXED_DATE_BUFFER_DAYS, "2");

    private record Stub(LocalDate today, ObjectiveRegistry registry, CoordSettings settings)
            implements CoordPlanLint.Environment {

        @Override
        public boolean hasRepo() {
            return false;
        }

        @Override
        public boolean commitExists(String sha) {
            return true;
        }
    }

    private static @Nullable String resource(@Nullable String name) {
        if (name == null) {
            return null;
        }
        try (InputStream in = Objects.requireNonNull(
                CoordTagLintTest.class.getResourceAsStream("/coord-check-plan/tags/" + name), name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ObjectiveRegistry registry(@Nullable String objectives, @Nullable String roadmap, @Nullable String previous) {
        return ObjectiveRegistry.read(List.of(
                new ObjectiveRegistry.Source(ObjectiveRegistry.Role.OBJECTIVES, "kb/PROJECT_OBJECTIVES.md",
                        resource(objectives), resource(previous)),
                new ObjectiveRegistry.Source(ObjectiveRegistry.Role.ROADMAP, "kb/PROJECT_ROADMAP.md",
                        resource(roadmap), null)));
    }

    private static List<Finding> lint(String plan, ObjectiveRegistry registry, Map<String, String> settings) {
        CoordSettings coord = CoordSettings.of(key -> Optional.ofNullable(settings.get(key)));
        // These fixtures carry landed rows to show they need no tags; that they are finished-row defects is
        // CoordCheckPlanTest's subject.
        return CoordPlanLint.lint(CoordPlan.parse(PREFIX + resource(plan)), new Stub(TODAY, registry, coord)).stream()
                .filter(finding -> !"finished-row".equals(finding.code()))
                .toList();
    }

    private static List<Finding> lint(String plan) {
        return lint(plan, registry("objectives.md", "roadmap.md", null), BUFFER);
    }

    private static List<String> codes(List<Finding> findings) {
        return findings.stream().map(Finding::code).toList();
    }

    @Test
    void aFullyTaggedPlanWithLegacyLandedRowsIsClean() {
        List<Finding> findings = lint("plan-clean.md");

        assertEquals(List.of(), findings);
    }

    @Test
    void aLiveRowWithoutServesIsUntaggedButALandedOneIsNot() {
        List<Finding> findings = lint("plan-untagged.md");

        assertEquals(List.of("untagged"), codes(findings), findings.toString());
        assertEquals(9, findings.get(0).line());
        assertTrue(findings.get(0).detail().startsWith("T-U "), findings.toString());
    }

    @Test
    void freeTextInServesIsServesBad() {
        List<Finding> findings = lint("plan-serves-bad.md");

        assertEquals(List.of("serves-bad"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().contains("T-B"), findings.toString());
    }

    @Test
    void anUndeclaredIdIsUnresolvedAndADeclaredOneIsNot() {
        List<Finding> findings = lint("plan-serves-unresolved.md");

        assertEquals(List.of("serves-unresolved"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().contains("T-N serves obj-nowhere"), findings.toString());
    }

    @Test
    void anOpenRowTaggedToAParkedObjectiveIsAWarning() {
        List<Finding> findings = lint("plan-serves-inactive.md");

        assertEquals(List.of("serves-inactive"), codes(findings), findings.toString());
        assertTrue(findings.get(0).warning());
        assertTrue(findings.get(0).detail().contains("T-P serves obj-old (parked"), findings.toString());
    }

    @Test
    void anUnknownClassAndAnImpossibleDueDateAreMalformed() {
        List<Finding> findings = lint("plan-class-malformed.md");

        assertEquals(List.of("class-malformed", "class-malformed"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("T-M "), findings.toString());
        assertTrue(findings.get(1).detail().startsWith("T-D "), findings.toString());
    }

    @Test
    void classesLaunchAndOutcomeAreMalformedAndTheMessageListsTheAllowedClasses() {
        List<Finding> findings = lint("plan-class-launch.md");

        assertEquals(List.of("class-malformed", "class-malformed"), codes(findings), findings.toString());
        String allowed = "; write one of: "
                + "enabler | expedite | fixed-date due YYYY-MM-DD est Nd | owner-utility | ops | tooling";
        assertEquals("T-OLD class 'launch'" + allowed, findings.get(0).detail());
        assertEquals("T-OUT class 'outcome'" + allowed, findings.get(1).detail());
        assertTrue(EntryClass.parse("outcome").isEmpty());
    }

    @Test
    void aLiveRowWithoutClassIsClassMissing() {
        List<Finding> findings = lint("plan-class-missing.md");

        assertEquals(List.of("class-missing"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("T-C "), findings.toString());
    }

    @Test
    void aWhyIsCheckableOnlyWhenItCitesSomething() {
        CoordPlan plan = CoordPlan.parse(PREFIX + resource("plan-clean.md"));
        CoordPlan.Table table = plan.table().orElseThrow();

        assertFalse(CoordTagLint.whyCheckable(plan, table, "T-NEW", "it would be nice"));
        assertFalse(CoordTagLint.whyCheckable(plan, table, "T-NEW", "T-NEW needs it"));
        assertTrue(CoordTagLint.whyCheckable(plan, table, "T-NEW", "see kb/issues/gate.md"));
        assertTrue(CoordTagLint.whyCheckable(plan, table, "T-NEW", "regressed in abc1234"));
        assertTrue(CoordTagLint.whyCheckable(plan, table, "T-NEW", "owner 2026-11-20"));
        assertTrue(CoordTagLint.whyCheckable(plan, table, "T-NEW", "blocks `retry the gate later`"));
    }

    @Test
    void twoExpediteRowsInFlightExceedTheDefaultCapOfOne() {
        List<Finding> findings = lint("plan-expedite-over-cap.md");

        assertEquals(List.of("expedite-over-cap"), codes(findings), findings.toString());
        assertEquals(9, findings.get(0).line());
        assertTrue(findings.get(0).detail().startsWith("2 expedite rows in flight (T-X1, T-X2)"), findings.toString());
    }

    @Test
    void aCapOfTwoAllowsTwoExpediteRowsInFlight() {
        List<Finding> findings = lint("plan-expedite-over-cap.md", registry("objectives.md", "roadmap.md", null),
                Map.of(CoordSettings.EXPEDITE_CAP, "2"));

        assertEquals(List.of(), findings);
    }

    @Test
    void aFixedDateRowPastItsLatestStartIsLate() {
        List<Finding> findings = lint("plan-fixed-date.md");

        assertEquals(List.of("fixed-date-late-start"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("T-LATE is ready but had to start by 2026-11-19"),
                findings.toString());
    }

    @Test
    void aFixedDateRowWithoutABufferSettingReportsTheMissingKeyOnce() {
        List<Finding> findings = lint("plan-fixed-date.md", registry("objectives.md", "roadmap.md", null), Map.of());

        assertEquals(List.of("setting-missing"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith(CoordSettings.FIXED_DATE_BUFFER_DAYS), findings.toString());
    }

    @Test
    void rowsShorterOrLongerThanTheHeaderAreRowColumns() {
        List<Finding> findings = lint("plan-too-many-cells.md");

        assertEquals(List.of("row-columns", "row-columns"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("T-SHORTER has 6 cells"), findings.toString());
        assertTrue(findings.get(1).detail().startsWith("T-LONG has 8 cells"), findings.toString());
    }

    @Test
    void documentsWithNoIdsGiveOneRegistryEmptyWarningInsteadOfUnresolvedOrUntaggedObjectives() {
        List<Finding> findings = lint("plan-serves-unresolved.md",
                registry("objectives-empty.md", "roadmap-empty.md", null), BUFFER);

        assertEquals(List.of("registry-empty"), codes(findings), findings.toString());
        assertTrue(findings.get(0).warning());
    }

    @Test
    void untaggedRowsAreStillReportedWhenTheRegistryIsEmpty() {
        List<Finding> findings = lint("plan-untagged.md", registry("objectives-empty.md", "roadmap-empty.md", null),
                BUFFER);

        assertEquals(List.of("registry-empty", "untagged"), codes(findings), findings.toString());
    }

    @Test
    void missingDocumentsAreWarningsAndSkipTheTagChecks() {
        List<Finding> findings = lint("plan-untagged.md", registry(null, null, null), BUFFER);

        assertEquals(List.of("objectives-missing", "roadmap-missing"), codes(findings), findings.toString());
        assertTrue(findings.stream().allMatch(Finding::warning));
    }

    @Test
    void oneMissingDocumentWarnsButTheOtherStillDrivesTheChecks() {
        List<Finding> findings = lint("plan-untagged.md", registry("objectives.md", null, null), BUFFER);

        assertEquals(List.of("roadmap-missing", "untagged"), codes(findings), findings.toString());
    }

    @Test
    void anObjectiveHeadingWithoutAnIdLineIsUntagged() {
        List<Finding> findings = registry("objectives-untagged.md", "roadmap.md", null).findings();

        assertEquals(List.of("objective-untagged"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("kb/PROJECT_OBJECTIVES.md:11 '### 3. A new objective"),
                findings.toString());
    }

    @Test
    void aRoadmapNextStepWithoutAnIdLineIsUntagged() {
        List<Finding> findings = registry("objectives.md", "roadmap-untagged.md", null).findings();

        assertEquals(List.of("objective-untagged"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().startsWith("kb/PROJECT_ROADMAP.md:9 '3. A new step"), findings.toString());
    }

    @Test
    void aStepWhoseParentIsNotAnObjIdIsUnresolved() {
        List<Finding> findings = registry("objectives.md", "roadmap-bad-parent.md", null).findings();

        assertEquals(List.of("parent-unresolved"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().contains("step-infra parent=step-gate"), findings.toString());
    }

    @Test
    void anIdDeclaredInBothDocumentsIsADuplicate() {
        List<Finding> findings = registry("objectives.md", "roadmap-dup.md", null).findings();

        assertEquals(List.of("objective-id-dup"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().contains("obj-infra is already declared at kb/PROJECT_OBJECTIVES.md:14"),
                findings.toString());
    }

    @Test
    void anIdPresentAtHeadAndGoneNowIsRemoved() {
        List<Finding> findings = registry("objectives-removed.md", "roadmap.md", "objectives.md").findings();

        assertEquals(List.of("objective-id-removed"), codes(findings), findings.toString());
        assertTrue(findings.get(0).detail().contains("obj-old"), findings.toString());
    }

    @Test
    void idsFromBothDocumentsResolveWithKindStatusParentAndTitle() {
        ObjectiveRegistry registry = registry("objectives.md", "roadmap.md", null);

        assertEquals(List.of(), registry.findings());
        ObjectiveRegistry.Objective step = registry.get("step-gate").orElseThrow();
        assertEquals("obj-revenue", step.parent());
        assertEquals("Confirm store approval.", step.title());
        assertEquals("kb/PROJECT_ROADMAP.md:8", step.where());
        assertEquals("1. Customer Acquisition & Revenue", registry.get("obj-revenue").orElseThrow().title());
        assertEquals("2. Deployment Automation", registry.get("obj-infra").orElseThrow().title());
        assertTrue(registry.isOutcome("obj-revenue"));
        assertTrue(registry.isOutcome("step-gate"), "a step with no kind under a revenue objective");
        assertFalse(registry.isOutcome("step-infra"), "a step with no kind under an infra objective");
        assertFalse(registry.isOutcome("obj-infra"));
        assertFalse(registry.isOutcome("obj-nowhere"));
    }

    @Test
    void kindLaunchAnUnknownKindAndAnObjectiveWithoutKindAreBadAndAStatedStepKindWins() {
        ObjectiveRegistry registry = registry("objectives.md", "roadmap-kinds.md", null);
        List<Finding> findings = registry.findings();

        assertEquals(List.of("objective-id-bad", "objective-id-bad", "objective-id-bad"), codes(findings),
                findings.toString());
        assertTrue(findings.get(0).detail().startsWith("kb/PROJECT_ROADMAP.md:6 '<!-- objective: step-old kind=launch"),
                findings.toString());
        assertTrue(findings.get(1).detail().contains("step-odd kind=bogus"), findings.toString());
        assertTrue(findings.get(2).detail().contains("obj-nokind status=active"), findings.toString());
        assertTrue(findings.stream().allMatch(f -> f.detail().contains(
                "kind=<audience|career|infra|owner-utility|product|revenue>")), findings.toString());
        assertTrue(registry.get("step-old").isEmpty());
        assertEquals("infra", registry.get("step-stated").orElseThrow().kind());
        assertFalse(registry.isOutcome("step-stated"), "a stated infra kind under a revenue objective");
    }

    @Test
    void aStepWithoutKindHasItsParentsKind() {
        ObjectiveRegistry registry = registry("objectives.md", "roadmap.md", null);

        assertEquals("revenue", registry.get("step-gate").orElseThrow().kind());
        assertEquals("infra", registry.get("step-infra").orElseThrow().kind());
    }

    @Test
    void entryClassParsesEveryForm() {
        assertEquals(EntryClass.Kind.OWNER_UTILITY, EntryClass.parse("owner-utility").orElseThrow().kind());
        EntryClass fixed = EntryClass.parse("`fixed-date due 2026-12-10 est 4d`").orElseThrow();
        assertEquals(LocalDate.parse("2026-12-03"), fixed.latestStart(3).orElseThrow());
        assertTrue(EntryClass.parse("enabler").orElseThrow().needsWhy());
        assertFalse(EntryClass.parse("ops").orElseThrow().needsWhy());
        assertTrue(EntryClass.parse("fixed-date").isEmpty());
    }

    @Test
    void settingsReadTypedValuesAndNameTheKeyOfAMalformedOne() {
        CoordSettings settings = CoordSettings.of(key -> Optional.ofNullable(Map.of(
                CoordSettings.OPS_SHARE, "0.25", CoordSettings.FLOOR_PERCENT, "25", CoordSettings.DISPATCH_MAX, "3")
                .get(key)));
        assertEquals(0.25, settings.opsShare().orElseThrow());
        assertEquals(3, settings.dispatchMax().orElseThrow());
        assertEquals(1, settings.expediteCap());
        assertTrue(settings.toolingCap().isEmpty());
        assertEquals("kb/PROJECT_ROADMAP.md", settings.roadmap());

        CoordSettings.Malformed malformed = assertThrows(CoordSettings.Malformed.class,
                () -> CoordSettings.of(key -> CoordSettings.OPS_SHARE.equals(key) ? Optional.of("1.5") : Optional.empty()));
        assertTrue(String.valueOf(malformed.getMessage()).startsWith(CoordSettings.OPS_SHARE), malformed.getMessage());
    }
}
