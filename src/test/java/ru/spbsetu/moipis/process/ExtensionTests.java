package ru.spbsetu.moipis.process;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.spbsetu.moipis.config.ProcessConfiguration;
import ru.spbsetu.moipis.model.Catalog;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the mechanisms added over 3.1.2: inherited templates, strict composition with generated
 * reverse relations, writable measurements, declarative {@code set}, per-transition roles and
 * journal metadata. The fixture is synthetic: it contains no ТОиР domain names.
 */
class ExtensionTests {
    private String yaml;
    private Catalog catalog;
    private ProcessEngine engine;
    private ProcessService service;
    private final List<ProcessService.Result> log = new ArrayList<>();

    @BeforeEach
    void load() throws Exception {
        try (var input = getClass().getResourceAsStream("/extension-model.yaml")) {
            yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        configure(yaml);
    }

    private void configure(String source) {
        catalog = new Catalog(ProcessConfiguration.read(source));
        engine = new ProcessEngine(catalog);
        log.clear();
        service = new ProcessService(engine, log::add);
    }

    private ProcessService.Result send(Map<String, Object> command) {
        var result = service.send(command);
        assertTrue(log.contains(result));
        if (!result.result().equals("accepted")) {
            assertEquals(result.stateBefore(), result.stateAfter());
        }
        return result;
    }

    private ProcessService.Result start(String object) {
        return send(Map.of("type", "start", "user", creator(object), "object", object));
    }

    private String creator(String object) {
        return catalog.object(object).classId().equals("part") ? "tuner" : "author";
    }

    private ProcessService.Result act(String user, String object, String action) {
        return send(Map.of("type", "action", "user", user, "object", object, "action", action));
    }

    private ProcessService.Result act(String user, String object, String action, Map<String, Object> values) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "action");
        command.put("user", user);
        command.put("object", object);
        command.put("action", action);
        command.put("values", values);
        return send(command);
    }

    private void accepted(ProcessService.Result result, String state) {
        assertEquals("accepted", result.result(), result.reason());
        assertEquals(state, result.stateAfter());
    }

    // --- inherited templates and subclass tolerances -------------------------

    @Test
    void subclassInheritsTheBaseTemplateAndUsesItsOwnTolerance() {
        assertEquals("holder_flow", catalog.template("special_holder").process());
        assertEquals("holder_flow", catalog.template("holder").process());
        assertNull(new Catalog(ProcessConfiguration.read(yaml.replace("inherit: true", "inherit: false")))
                .template("special_holder"));

        // h2 is a special_holder: level 2 fits the subclass range 0..3.
        start("h2");
        accepted(act("checker", "h2", "submit"), "review");
        // h3 has level 5: inside the base range 0..10 but outside the subclass tolerance 0..3.
        start("h3");
        assertEquals("rejected", act("checker", "h3", "submit").result());
        assertEquals("draft", engine.instance("h3").state());
        // The same value is tolerable for a plain holder.
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        accepted(act("tuner", "p1", "tune"), "ready");
        accepted(act("author", "h1", "finish"), "review");
        accepted(act("checker", "h1", "approve"), "draft");
    }

    @Test
    void aTemplateWithTheSameClassStillWinsOverInheritance() {
        configure(yaml.replace("  - process: part_flow", "  - process: special_flow\n"
                + "    class: special_holder\n"
                + "    create_roles: [writer]\n"
                + "    actions: [{id: send}]\n"
                + "    states: [{id: draft, initial: true, roles: [writer]}]\n"
                + "    transitions: []\n"
                + "  - process: part_flow"));
        assertEquals("special_flow", catalog.template("special_holder").process());
        assertEquals("holder_flow", catalog.template("holder").process());
    }

    // --- strict composition and generated reverse relations -------------------

    @Test
    void uniqueCompositionRejectsAMemberOwnedTwice() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> configure(yaml.replace("values: {name: second, level: 2, parts: [p2]}",
                        "values: {name: second, level: 2, parts: [p1]}")));
        assertTrue(failure.getMessage().contains("already belongs to"));
    }

    @Test
    void reverseRelationLetsAMemberAddressItsOwner() {
        assertEquals(List.of("h1"), catalog.object("p1").linked("holder"));
        assertEquals(List.of("h2"), catalog.object("p2").linked("holder"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        assertEquals("busy", engine.instance("p1").state());
        // The part reports a fault and the owner is pulled out of draft/working automatically.
        accepted(act("tuner", "p1", "fail"), "broken");
        assertEquals("working", engine.instance("h1").state());
    }

    // --- writable measurements and their audit trail -------------------------

    @Test
    void commandCanRewriteAWritableMeasurementAndTheChangeIsAudited() {
        startAll("h1", "p1");
        var result = act("author", "h1", "send");
        accepted(result, "working");
        var changed = act("tuner", "h1", "tune", Map.of("level", 7.5));
        accepted(changed, "working");
        assertEquals(1, changed.changes().size());
        var change = changed.changes().getFirst();
        assertEquals("level", change.parameter());
        assertEquals(5, ((Number) change.before()).intValue());
        assertEquals(7.5, ((Number) change.after()).doubleValue());
        assertEquals(7.5, ((Number) catalog.object("h1").values().get("level")).doubleValue());
    }

    @Test
    void aRejectedStepWritesNothing() {
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        // Wrong type for a decimal measurement.
        var wrongType = act("tuner", "h1", "tune", Map.of("level", "high"));
        assertEquals("rejected", wrongType.result());
        assertTrue(wrongType.reason().contains("Expected number"));
        assertEquals(5, ((Number) catalog.object("h1").values().get("level")).intValue());
    }

    @Test
    void aRejectedStepRollsBackEveryFieldOfAnOrderedCommand() {
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        // The first field is valid, the second one is not: the whole command must be rolled back.
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("level", 7.5);
        values.put("name", "renamed");
        var result = act("tuner", "h1", "tune", values);
        assertEquals("rejected", result.result());
        assertTrue(result.reason().contains("not writable"), result.reason());
        assertTrue(result.changes().isEmpty());
        assertEquals(5, ((Number) catalog.object("h1").values().get("level")).intValue());
        assertEquals("first", catalog.object("h1").values().get("name"));
        assertEquals("working", engine.instance("h1").state());
    }

    @Test
    void aRejectedStepKeepsTheRecipientPositionWhenAnEmissionTargetIsMissing() {
        configure(yaml.replace("emit: [{event: start_work, to: parts}]",
                "emit: [{event: start_work, to: parts}, {event: extra, to: missing}]"));
        startAll("h1", "p1");
        var result = act("author", "h1", "send");
        assertEquals("rejected", result.result());
        assertEquals("draft", engine.instance("h1").state());
        assertTrue(result.changes().isEmpty());
    }

    @Test
    void conditionsSeeTheValuesWrittenByTheSameStep() {
        startAll("h2", "p2");
        accepted(act("author", "h2", "send"), "working");
        // size is 3.5 before the step; the step writes 9, which is outside 1..4 for a part.
        var outOfTolerance = act("tuner", "p2", "tune", Map.of("size", 9));
        assertEquals("rejected", outOfTolerance.result());
        assertEquals("Transition condition is false", outOfTolerance.reason());
        assertEquals("busy", engine.instance("p2").state());
        // Nothing was written by the rejected step, so the old value is still there.
        assertEquals(3.5, ((Number) catalog.object("p2").values().get("size")).doubleValue());
        // A value inside the tolerance is written and the same condition passes.
        var inTolerance = act("tuner", "p2", "tune", Map.of("size", 2));
        accepted(inTolerance, "ready");
        assertEquals(2, ((Number) inTolerance.changes().getFirst().after()).intValue());
    }

    @Test
    void aConfirmationStepCannotSucceedWithAnOutOfToleranceValueItWritesItself() {
        // The approving inspector also has the measurement role, so only the value can reject the step.
        configure(yaml.replace("- {id: checker, roles: [inspector]}",
                "- {id: checker, roles: [inspector, calibrator]}"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        // `tune` has no condition, so an out-of-range value can be recorded deliberately.
        accepted(act("tuner", "h1", "tune", Map.of("level", 42)), "working");
        assertEquals(42, ((Number) catalog.object("h1").values().get("level")).intValue());
        accepted(act("author", "h1", "finish"), "review");
        accepted(act("tuner", "p1", "check"), "ready");
        // The approving step rewrites the same value: the condition must judge the written value.
        var rejected = act("checker", "h1", "approve", Map.of("level", 42));
        assertEquals("rejected", rejected.result());
        assertEquals("Transition condition is false", rejected.reason());
        assertEquals("review", engine.instance("h1").state());
        // A value inside the tolerance makes the very same step pass.
        accepted(act("checker", "h1", "approve", Map.of("level", 4)), "draft");
        assertEquals(4, ((Number) catalog.object("h1").values().get("level")).intValue());
    }

    private void startAll(String... objects) {
        for (String object : objects) {
            assertEquals("accepted", start(object).result(), "start " + object);
        }
    }

    @Test
    void declarativeSetNormalisesAMeasurementWithoutACommandValue() {
        configure(yaml.replace("      - from: busy\n        action: check\n        to: ready\n",
                "      - {from: busy, action: check, to: ready, set: {size: 1}}\n"));
        startAll("h2", "p2");
        accepted(act("author", "h2", "send"), "working");
        assertEquals(3.5, ((Number) catalog.object("p2").values().get("size")).doubleValue());
        var result = act("tuner", "p2", "check");
        accepted(result, "ready");
        assertEquals(1, result.changes().size());
        var change = result.changes().getFirst();
        assertEquals("size", change.parameter());
        assertEquals(3.5, ((Number) change.before()).doubleValue());
        assertEquals(1, ((Number) change.after()).intValue());
        assertEquals(1, ((Number) catalog.object("p2").values().get("size")).intValue());
    }

    @Test
    void declarativeSetIsValidatedLikeWireValues() {
        configure(yaml.replace("      - from: busy\n        action: check\n        to: ready\n",
                "      - {from: busy, action: check, to: ready, set: {absent: 1}}\n"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        var result = act("tuner", "p1", "check");
        assertEquals("rejected", result.result());
        assertTrue(result.reason().contains("Unknown parameter"));
    }

    @Test
    void declarativeSetAlsoRequiresTheUpdateRoleFromTheUser() {
        // `finish` is allowed for writer, but it now writes a measurement: only calibrator may do it.
        configure(yaml.replace("      - from: working\n        action: finish\n        to: review\n        roles: [writer]",
                "      - from: working\n        action: finish\n        to: review\n"
                        + "        roles: [writer]\n        set: {level: 1}"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        var denied = act("author", "h1", "finish");
        assertEquals("rejected", denied.result());
        assertEquals("Required role to change measurements: [calibrator]", denied.reason());
        assertEquals("working", engine.instance("h1").state());
        // Nothing was written: the declarative value is not applied by the rejected step either.
        assertEquals(5, ((Number) catalog.object("h1").values().get("level")).intValue());
        // A user holding both roles may run the same step, and the value is recorded.
        configure(yaml.replace("- {id: author, roles: [writer]}",
                        "- {id: author, roles: [writer, calibrator]}")
                .replace("      - from: working\n        action: finish\n        to: review\n        roles: [writer]",
                        "      - from: working\n        action: finish\n        to: review\n"
                                + "        roles: [writer]\n        set: {level: 1}"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        var applied = act("author", "h1", "finish");
        accepted(applied, "review");
        assertEquals(1, applied.changes().size());
        assertEquals(5, ((Number) applied.changes().getFirst().before()).intValue());
        assertEquals(1, ((Number) applied.changes().getFirst().after()).intValue());
    }

    @Test
    void aSystemReactionAppliesSetWithoutAUserRole() {
        // Deliveries have no user: the declarative value is a reaction of the member, not a command.
        configure(yaml.replace("      - from: ready\n        on_event: start_work\n        sources: [holder]\n        to: busy",
                "      - from: ready\n        on_event: start_work\n        sources: [holder]\n"
                        + "        to: busy\n        set: {size: 1}"));
        startAll("h1", "p1");
        var result = act("author", "h1", "send");
        accepted(result, "working");
        assertEquals("busy", engine.instance("p1").state());
        assertEquals(1, ((Number) catalog.object("p1").values().get("size")).intValue());
        var delivery = log.getLast();
        assertEquals("event", delivery.kind());
        assertNull(delivery.user());
        assertEquals(1, delivery.changes().size());
        assertEquals(2, ((Number) delivery.changes().getFirst().before()).intValue());
        assertEquals(1, ((Number) delivery.changes().getFirst().after()).intValue());
    }

    @Test
    void measurementsRequireWritableDeclarationAndTheUpdateRole() {
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        // `name` is a scalar but not writable.
        var notWritable = act("tuner", "h1", "tune", Map.of("name", "renamed"));
        assertEquals("rejected", notWritable.result());
        assertTrue(notWritable.reason().contains("not writable"));
        var unknown = act("tuner", "h1", "tune", Map.of("absent", 1));
        assertEquals("rejected", unknown.result());
        assertTrue(unknown.reason().contains("Unknown parameter"));
        // `author` is not in update_roles.
        var unauthorized = act("author", "h1", "tune", Map.of("level", 4));
        assertEquals("rejected", unauthorized.result());
        assertTrue(unauthorized.reason().contains("Required role"));
        // Nothing was written by the rejected steps.
        assertEquals(5, ((Number) catalog.object("h1").values().get("level")).intValue());
        assertTrue(log.stream().filter(entry -> entry.kind().equals("command"))
                .allMatch(entry -> entry.changes().isEmpty()));
    }

    // --- per-transition roles in one state -----------------------------------

    @Test
    void oneStateCanExposeDifferentRolesThroughDifferentTransitions() {
        configure(yaml.replace("      - {id: writer}\n", "      - {id: writer}\n      - {id: manager}\n")
                .replace("users:\n  - {id: author, roles: [writer]}",
                        "users:\n  - {id: author, roles: [writer]}\n  - {id: boss, roles: [manager]}"));
        start("h1");
        // The state allows writer and calibrator only; `submit` is restricted to inspector,
        // so even a state-permitted role cannot use that particular transition.
        assertEquals("rejected", act("author", "h1", "submit").result());
        assertEquals("rejected", act("tuner", "h1", "submit").result());
        assertEquals("draft", engine.instance("h1").state());
    }

    @Test
    void transitionRolesOverrideStateRolesOnlyForThatTransitionAndFallBackOtherwise() {
        configure(yaml.replace("        action: tune\n        to: working\n        roles: [calibrator]",
                "        action: tune\n        to: working\n        roles: [inspector]"));
        startAll("h1", "p1");
        accepted(act("author", "h1", "send"), "working");
        // `tune` is now restricted to inspector, while the state still allows writer/calibrator.
        assertEquals("rejected", act("tuner", "h1", "tune").result());
        accepted(act("checker", "h1", "tune"), "working");
        // A transition without its own roles keeps the state roles.
        assertEquals("working", act("tuner", "h1", "tune").stateAfter());
    }

    // --- journal metadata ----------------------------------------------------

    @Test
    void metadataIsRecordedWithTheCommandAndNeverWithDeliveries() {
        startAll("h1", "p1");
        var command = new LinkedHashMap<String, Object>();
        command.put("type", "action");
        command.put("user", "author");
        command.put("object", "h1");
        command.put("action", "send");
        command.put("metadata", Map.of("date", "12.02.2026", "work", "periodic"));
        var result = send(command);
        accepted(result, "working");
        assertEquals(Map.of("date", "12.02.2026", "work", "periodic"), result.metadata());
        var delivery = log.getLast();
        assertEquals("event", delivery.kind());
        assertNull(delivery.metadata());
        assertEquals(result.id(), delivery.parentId());
    }

    @Test
    void rejectedCommandsStillCarryTheirMetadata() {
        startAll("h1", "p1");
        var command = new LinkedHashMap<String, Object>();
        command.put("type", "action");
        command.put("user", "author");
        command.put("object", "h1");
        command.put("action", "approve");
        command.put("metadata", Map.of("remark", "deviations found"));
        var result = send(command);
        assertEquals("rejected", result.result());
        assertEquals(Map.of("remark", "deviations found"), result.metadata());
        assertTrue(result.changes().isEmpty());
    }

    @Test
    void jsonLinesKeepsMetadataAndMeasurementChanges(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("extension.jsonl");
        try (var audit = new AuditLog.JsonLines(file)) {
            service = new ProcessService(engine, audit);
            service.send(Map.of("type", "start", "user", "author", "object", "h1"));
            service.send(Map.of("type", "start", "user", "tuner", "object", "p1"));
            service.send(Map.of("type", "action", "user", "author", "object", "h1", "action", "send"));
            var command = new LinkedHashMap<String, Object>();
            command.put("type", "action");
            command.put("user", "tuner");
            command.put("object", "h1");
            command.put("action", "tune");
            command.put("values", Map.of("level", 6));
            command.put("metadata", Map.of("note", "adjusted"));
            service.send(command);
        }
        var mapper = JsonMapper.builder().build();
        var entries = Files.readAllLines(file).stream().map(mapper::readTree).toList();
        var change = entries.getLast();
        assertEquals("adjusted", change.get("metadata").get("note").asString());
        var measurement = change.get("changes").get(0);
        assertEquals("level", measurement.get("parameter").asString());
        assertEquals(5, measurement.get("before").asInt());
        assertEquals(6, measurement.get("after").asInt());
        // Deliveries never repeat command metadata.
        String raw = Files.readString(file);
        for (String line : raw.lines().toList()) {
            var entry = mapper.readTree(line);
            if (entry.get("kind").asString().equals("event") && entry.has("metadata")) {
                assertTrue(entry.get("metadata").isNull(), line);
            }
        }
    }
}
